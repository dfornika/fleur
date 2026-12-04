(ns fleur.task
  "Tasks: a fully resolved CommandLineTool invocation as plain data, built
   separately from running it.

   `build` turns a prepared tool (defaults + job values applied, input paths
   resolved; see `fleur.command-line-tool/prepare`) into a task, prepares its
   work directory (`fleur.workdir`) and writes `.command.sh`, `.command.run` and
   `.task.edn`. `run` builds a task, submits it to the run's executor
   (`fleur.executor`), waits, checks the exit code and binds the outputs from the
   task's `out/`.

   Task shape (also what `.task.edn` holds):

     {:id         \"<hash>\"              ; = :hash, the executor's task id
      :hash       \"<32 hex>\"            ; work dir hash (see below)
      :input-key  \"<64 hex>\"            ; tool doc + input identities + image
      :cache-key  \"<64 hex>\"            ; full resolved key (see below; --resume)
      :label      \"step/scatter-index\"  ; human label (task path or baseCommand)
      :path       [\"step\" 0]             ; position in the workflow (task path)
      :dir        \"/abs/work/ab/cdef…\"  ; the task work directory
      :argv       [\"tool\" \"arg\" …]     ; command line (container paths if containerized)
      :env        {\"VAR\" \"value\"}      ; EnvVarRequirement
      :stdin      \"/host/path\"|nil       ; stdin redirection (host path)
      :stdout     \"name\"|nil  :stderr \"name\"|nil   ; files in out/
      :container  nil|{…}                 ; container spec, see fleur.container
      :kill-argv  nil|[\"docker\" \"rm\" \"-f\" …] ; force-stops the container on cancel
      :resources  {:cores 1 :ram 256 :outdir-min nil :tmpdir-min nil :time-limit nil}
      :success-codes [0]
      :runtime    {:outdir … :tmpdir … :cores … :ram …}   ; host runtime object
      :inputs     {input-id value}        ; resolved input values
      :staged     [\"names\" …]}           ; entries staged into out/ before running

   Hashing: `:input-key` (`cache-key`) is a deterministic SHA-256 over the
   canonical task inputs before building — the tool document (minus input
   values), the input values with File identity (path + size + mtime, or content
   with `--cache=deep`), and the container image. The work-dir `:hash` mixes it
   with the run's session id and the task path (step path + scatter index), so
   concurrent runs and identical scatter jobs never share a directory.

   `:cache-key` (`resolved-key`) is the key `--resume` looks tasks up by
   (`fleur.cache`): the input key plus everything resolved while building — the
   argv, env, stdin identity/stdout/stderr, the container spec, the content
   staged into `out/` (InitialWorkDir), the success codes, the cache mode and
   the cache format version — with the task's own work-dir path normalized away,
   so the same task in a new run gets the same key."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.cache :as cache]
            [fleur.command-line-tool :as clt]
            [fleur.container :as container]
            [fleur.docker :as docker]
            [fleur.engine :as engine]
            [fleur.executor :as ex]
            [fleur.expression :as expr]
            [fleur.log :as log]
            [fleur.runtime :as rt]
            [fleur.staging :as stg]
            [fleur.validate :as validate]
            [fleur.workdir :as wd])
  (:import [java.security MessageDigest]))

;;; ---------------------------------------------------------------------------
;;; Hashing
;;; ---------------------------------------------------------------------------

(defn- key-str [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn canonical
  "A canonical, order-independent data form of `v` for hashing: maps become
   `[\"{\" [k v] ...]` sorted by key name (keyword and string keys are treated
   alike), sequences become vectors, keywords become strings."
  [v]
  (cond
    (map? v)        (into ["{"] (sort-by first (map (fn [[k x]] [(key-str k) (canonical x)]) v)))
    (set? v)        (into ["#{"] (sort (map (comp pr-str canonical) v)))
    (sequential? v) (mapv canonical v)
    (keyword? v)    (key-str v)
    :else           v))

(defn- strip-file-uri [p]
  (str/replace-first (str p) #"^file://" ""))

(defn file-identity
  "Replace each File/Directory in `v` by its identity for hashing.

   `:standard` mode (default): path, basename, size and modification time (a
   Directory on disk also contributes its tree: relative path, size and mtime
   of every descendant). `:deep` mode: basename and content — the SHA-256 of a
   File, the content-hashed tree of a Directory — but not the path, so moved or
   re-created files with identical contents still match. Either way literal
   `contents` and the identities of secondaryFiles/listing are included."
  ([v] (file-identity v :standard))
  ([v mode]
   (cond
     (stg/file-object? v)
     (let [p (or (:path v) (:location v))
           f (when p (io/file (strip-file-uri p)))
           deep? (= mode :deep)]
       (cond-> {:class (:class v) :basename (:basename v)}
         (not deep?)             (assoc :path p)
         (and f (.isFile f) deep?)       (assoc :sha256 (cache/content-hash f))
         (and f (.exists f) (not deep?)) (assoc :size (.length f) :mtime (.lastModified f))
         (and f (.isDirectory f)) (assoc :tree (cache/tree-identity f mode))
         (contains? v :contents) (assoc :contents (:contents v))
         (:secondaryFiles v)     (assoc :secondaryFiles (mapv #(file-identity % mode) (:secondaryFiles v)))
         (:listing v)            (assoc :listing (mapv #(file-identity % mode) (:listing v)))))
     (map? v)        (into {} (map (fn [[k x]] [k (file-identity x mode)]) v))
     (sequential? v) (mapv #(file-identity % mode) v)
     :else           v)))

(defn sha256-hex [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- input-values [tool]
  (into {} (map (fn [[k input]] [k (:value input)]) (:inputs tool))))

(def ^:private blank-node-id
  ;; schema-salad (cwljava) names anonymous objects, e.g. an inline step `run`,
  ;; `_:<random uuid>`: different on every load.
  #"_:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

(defn strip-blank-node-ids
  "Replace the random UUIDs of schema-salad blank-node identifiers (`_:<uuid>`)
   anywhere in `v` by `_:`, so the same document hashes the same on every load."
  [v]
  (cond
    (string? v)     (str/replace v blank-node-id "_:")
    (map? v)        (into (empty v) (map (fn [[k x]] [(strip-blank-node-ids k) (strip-blank-node-ids x)]) v))
    (set? v)        (set (map strip-blank-node-ids v))
    (sequential? v) (mapv strip-blank-node-ids v)
    :else           v))

(defn cache-key
  "Deterministic content hash of a prepared `tool` invocation *before* it is
   built: the tool document without input values, the input values with File
   identity (see `file-identity`; `mode` :standard or :deep), and `image`. This
   is the task's `:input-key`, which seeds the work-dir hash; the cache lookup
   uses the fuller `resolved-key`."
  ([tool image] (cache-key tool image :standard))
  ([tool image mode]
   (let [doc (-> tool
                 (update :inputs
                         (fn [inputs] (into {} (map (fn [[k i]] [k (dissoc i :value)]) inputs))))
                 strip-blank-node-ids)]
     (sha256-hex (pr-str (canonical {:tool doc
                                     :inputs (file-identity (input-values tool) mode)
                                     :image image}))))))

(def ^:private small-file-bytes
  "Staged regular files up to this size are hashed by (normalized) content."
  (* 8 1024 1024))

(defn- path-token
  "Deep-mode stand-in for an input path: its content identity."
  [p]
  (let [f (io/file p)]
    (str "<in:" (subs (sha256-hex (pr-str (cond
                                            (.isFile f) (cache/content-hash f)
                                            (.isDirectory f) (canonical (cache/tree-identity f :deep))
                                            :else p)))
                      0 16) ">")))

(defn- normalizer
  "A fn rewriting every string inside a value so the key does not depend on
   where this particular attempt runs: the task dir becomes `<task>` and, in
   deep mode, each input File/Directory path becomes a token of its content."
  [task-dir tool mode]
  (let [paths (when (= mode :deep) (cache/output-paths (input-values tool)))
        subst (->> (cons [task-dir "<task>"] (map (fn [p] [p (path-token p)]) paths))
                   (filter (comp seq first))
                   (sort-by (comp - count first)))
        fix (fn [^String s] (reduce (fn [^String s [^String a ^String b]] (str/replace s a b)) s subst))]
    (fn norm [v]
      (cond
        (string? v)     (fix v)
        (map? v)        (into {} (map (fn [[k x]] [(norm k) (norm x)]) v))
        (set? v)        (set (map norm v))
        (sequential? v) (mapv norm v)
        :else           v))))

(defn- staged-identity
  "Identity of what is staged in the task's `out/` before it runs
   (InitialWorkDir entries, staged inputs): small regular files by their
   normalized content, large ones by size (`:standard`) or content (`:deep`),
   symlinks by target."
  [host-out mode norm]
  (norm (cache/tree-identity
         host-out mode
         (fn [^java.io.File f _]
           (cond
             (<= (.length f) small-file-bytes)
             (sha256-hex (norm (String. (java.nio.file.Files/readAllBytes (.toPath f)) "ISO-8859-1")))
             (= mode :deep) (cache/content-hash f)
             :else          [(.length f)])))))

(defn resolved-key
  "The cache key of a built `task` (64 hex chars): everything that determines
   its results — the cache format version and mode, the `input-key` (tool
   document, input identities, image), the resolved argv, env, stdin (with
   identity)/stdout/stderr, the container spec (image, mounts, user, network,
   env, paths), the content staged into `out/` and the success codes. Paths of
   the task's own work dir are normalized away so a new attempt in a new dir
   gets the same key."
  [task tool input-key mode]
  (let [norm (normalizer (:dir task) tool mode)
        host-out (wd/path (:dir task) :outdir)
        stdin (:stdin task)]
    (sha256-hex
     (pr-str
      (canonical
       (strip-blank-node-ids
       (norm {:format cache/format-version
              :mode mode
              :input-key input-key
              :argv (:argv task)
              :env (:env task)
              :stdin (when stdin (file-identity {:class "File" :path stdin} mode))
              :stdout (:stdout task)
              :stderr (:stderr task)
              :container (some-> (:container task)
                                 (select-keys [:engine :image :outdir :tmpdir :workdir
                                               :mounts :user :network? :env]))
              :staged (staged-identity host-out mode norm)
              :success-codes (:success-codes task)})))))))

(defn task-hash
  "The work-dir hash (32 hex chars): `cache-key` mixed with the run's
   `session-id` and the task's `task-path`."
  [cache-key session-id task-path]
  (subs (sha256-hex (pr-str [cache-key session-id (canonical (vec task-path))])) 0 32))

;;; ---------------------------------------------------------------------------
;;; Building
;;; ---------------------------------------------------------------------------

(defn- as-path [v] (if (map? v) (:path v) v))

(defn- eval-num
  "A numeric requirement field, evaluating an expression against `context`."
  [v context js?]
  (let [v (if (and (string? v) context) (expr/evaluate v context {:js? js?}) v)]
    (when (number? v) v)))

(defn resources
  "The task's resource request: `ResourceRequirement` `coresMin`/`ramMin`
   (falling back to the max; default 1 core, 256 MiB), `outdirMin`/`tmpdirMin`
   (MiB), and `ToolTimeLimit` `timelimit` (seconds; nil/0 = unlimited)."
  [tool context js?]
  (let [rr (rt/find-requirement tool "ResourceRequirement")
        ttl (rt/find-requirement tool "ToolTimeLimit")
        n #(eval-num % context js?)]
    {:cores (or (n (:coresMin rr)) (n (:coresMax rr)) 1)
     :ram (or (n (:ramMin rr)) (n (:ramMax rr)) 256)
     :outdir-min (n (:outdirMin rr))
     :tmpdir-min (n (:tmpdirMin rr))
     :time-limit (let [t (n (:timelimit ttl))] (when (and t (pos? t)) t))}))

(defn- task-label [tool path]
  (if (seq path) (str/join "/" (map str path)) (clt/tool-label tool)))

(defn- container-required?
  "True when DockerRequirement is under `requirements` (not just a hint)."
  [tool]
  (let [r (:requirements tool)]
    (boolean (if (map? r)
               (contains? r :DockerRequirement)
               (some #(= "DockerRequirement" (some-> (:class %) name)) r)))))

(defn- iwd-mounts
  "Extra container mounts for InitialWorkDir entries (`staged`, the result of
   `fleur.staging/initial-work-dir!`): an entry with an absolute entryname is
   mounted at that path, and an in-place-updated (symlinked) entry's original
   is mounted read-write at its own path, so the link in the outdir resolves
   inside the container too."
  [staged]
  (concat
   (for [{:keys [host container writable]} (:fleur/absolute-entries (meta staged))]
     {:host host :container container :mode (if writable "rw" "ro")})
   (for [[src dest] staged
         :when (java.nio.file.Files/isSymbolicLink (.toPath (io/file dest)))]
     {:host src :container src :mode "rw"})))

(defn build
  "Build the task for a prepared `tool` within the run context in `opts`: hash
   it, prepare its work directory, stage InitialWorkDir entries (and inputs, with
   `:stage-inputs?`) into `out/`, evaluate the command line and redirections,
   plan the container (pulling its image) and write the work-dir scripts.

   Returns `{:task task :tool built-tool :context ctx :container-argv argv|nil}`
   where `built-tool` carries `:commandLine` and `ctx` is the host-side
   evaluation context used to bind outputs."
  [tool opts]
  (let [run (engine/run-context opts)
        js? (clt/inline-javascript? tool)
        req (container/requirement tool)
        image (when req (docker/docker-image req))
        path (vec (:task-path opts))
        mode (or (:cache-mode run) :standard)
        ikey (cache-key tool image mode)
        hash (task-hash ikey (:session-id run) path)
        dir (wd/prepare-dir! (wd/task-dir (:workdir run) hash))
        host-out (wd/path dir :outdir)
        host-tmp (wd/path dir :tmpdir)
        runtime (rt/make-runtime tool (merge (select-keys opts [:cores :ram])
                                             {:outdir host-out :tmpdir host-tmp}))
        ;; input secondaryFiles (discovered for top-level runs only) and
        ;; Directory listings per loadListing
        tool (-> tool
                 (clt/add-input-secondary-files (clt/evaluation-context tool runtime)
                                                (not (:fleur/nested? opts)))
                 clt/load-input-listings)
        label (task-label tool path)
        ev (fn [v ctx] (when v (expr/evaluate v ctx {:js? js?})))
        keyed #(assoc % :cache-key (resolved-key % tool ikey mode))
        base {:id hash :hash hash :input-key ikey :label label :path path :dir dir
              :success-codes (vec (or (seq (:successCodes tool)) [0]))
              :runtime runtime}]
    (if req
      (let [spec (container/plan tool req host-out host-tmp opts)
            c-runtime (assoc runtime :outdir (:outdir spec) :tmpdir (:tmpdir spec))
            host-ctx (clt/evaluation-context tool runtime)
            c-tool (docker/remap-tool-paths tool (:path-map spec))
            c-ctx (clt/evaluation-context c-tool c-runtime)
            ;; InitialWorkDirRequirement stages onto the HOST outdir, so File
            ;; sources resolve to host paths; runtime.* references are consumed
            ;; inside the container, so use the container runtime there.
            ;; absolute entrynames only when the container is required (CWL)
            staged (stg/initial-work-dir! tool host-out (assoc host-ctx :runtime c-runtime) js?
                                          (when (container-required? tool) (wd/path dir :iwd)))
            spec (update spec :mounts into (iwd-mounts staged))
            built (clt/build-command-line c-tool c-ctx)
            ;; CWL: HOME = runtime.outdir, TMPDIR = runtime.tmpdir (container
            ;; side); EnvVarRequirement may override them
            env (merge (clt/cwl-env c-runtime) (clt/env-vars tool c-ctx js?))
            spec (assoc spec
                        :network? (container/network-enabled? tool c-ctx js?)
                        :env env
                        :name (str "fleur-" hash))
            _ (container/prepare! spec)
            argv (vec (:commandLine built))
            task (keyed
                  (assoc base
                        :argv argv
                        :env env
                        ;; stdin is redirected into `docker run` from the host
                        :stdin (some-> (ev (:stdin tool) host-ctx) as-path)
                        :stdout (ev (:stdout tool) c-ctx)
                        :stderr (ev (:stderr tool) c-ctx)
                        :container spec
                        :kill-argv (container/kill-argv spec)
                        :resources (resources tool c-ctx js?)
                        :inputs (input-values tool)
                        :staged (vec (sort (.list (io/file host-out))))))
            cargv (container/wrap-argv spec argv)]
        (wd/write! task cargv)
        ;; cwl.output.json may name container paths: map them back to out/
        {:task task :tool built :context (assoc host-ctx :container-outdir (:outdir spec))
         :container-argv cargv})
      (let [tool (cond-> (stg/stage-renamed-inputs! tool (wd/path dir :inputs))
                   (:stage-inputs? opts) (stg/stage-inputs! host-out))
            ;; InitialWorkDir entries staged from inputs: the inputs then refer
            ;; to the staged copies (as in cwltool)
            staged (stg/initial-work-dir! tool host-out (clt/evaluation-context tool runtime) js?)
            tool (update tool :inputs stg/remap-paths staged)
            ctx (clt/evaluation-context tool runtime)
            built (clt/build-command-line tool ctx)
            env (merge (clt/cwl-env runtime) (clt/env-vars tool ctx js?))
            task (keyed
                  (assoc base
                        :argv (vec (:commandLine built))
                        :env env
                        :stdin (some-> (ev (:stdin tool) ctx) as-path)
                        :stdout (ev (:stdout tool) ctx)
                        :stderr (ev (:stderr tool) ctx)
                        :container nil
                        :resources (resources tool ctx js?)
                        :inputs (input-values tool)
                        :staged (vec (sort (.list (io/file host-out))))))]
        (wd/write! task nil)
        {:task task :tool built :context ctx :container-argv nil}))))

;;; ---------------------------------------------------------------------------
;;; Running
;;; ---------------------------------------------------------------------------

(defn success?
  "Whether `result` (an executor result) counts as success for `task`."
  [task result]
  (and (not (:timed-out? result))
       (contains? (set (:success-codes task)) (:exit result))))

(defn- stream-file
  "Host path of the task's stdout/stderr (`k` = :stdout/:stderr): the named file
   in out/ when redirected, else `.command.out`/`.command.err`."
  [task k]
  (if-let [n (get task k)]
    (.getPath (io/file (wd/path (:dir task) :outdir) n))
    (wd/path (:dir task) k)))

(defn failure-message
  "A readable failure report: step label, exit code (or time-out), work dir and
   the tail of the tool's stderr (plus the wrapper log, if non-empty)."
  [task result]
  (let [err (wd/read-tail (stream-file task :stderr))
        wlog (wd/read-tail (wd/path (:dir task) :log) 5)
        indent #(str/join "\n" (map (fn [l] (str "    " l)) (str/split-lines %)))]
    (str (:label task)
         (if (:timed-out? result)
           (str " timed out after " (get-in task [:resources :time-limit]) "s")
           (str " failed (exit " (:exit result) ")"))
         "\n  work dir: " (:dir task)
         (when (seq err) (str "\n  stderr (last lines):\n" (indent err)))
         (when (seq wlog) (str "\n  wrapper log:\n" (indent wlog))))))

(defn execute!
  "Submit a built `task` to the run's executor and wait for its result,
   tracking it as in-flight (so a failure elsewhere cancels it). Returns the
   executor result map."
  [run task]
  (let [{:keys [executor inflight cancelled?]} run
        id (:id task)]
    (engine/check-cancelled! run)
    (swap! inflight conj id)
    (try
      (let [fut (ex/submit! executor task)]
        ;; a failure may have cancelled the run between the check and the submit
        (when @cancelled? (ex/cancel! executor id))
        (ex/await-result fut))
      (finally (swap! inflight disj id)))))

(defn- reuse
  "The result of a cache hit: the freshly built (never executed) work dir is
   removed and the tool is returned with the recorded outputs of the earlier
   task in `(:dir rec)`."
  [run tool task cmd rec]
  (let [dir (:dir rec)
        label (:label task)]
    (wd/delete-dir! (:dir task))
    (cache/index! (:workdir run) (:session-id run) (:cache-key task) dir)
    (engine/count-task! run :cached)
    (log/task-cached! {:step label :path (:path task) :cache-key (:cache-key task)
                       :workdir dir :resumed-from (get-in run [:resume-from :name])})
    (assoc tool
           :commandLine cmd
           :task (assoc task :dir dir :cached? true)
           :executionResult {:exit (:exit rec)
                             :out (or (wd/read-head (wd/path dir :stdout)) "")
                             :err (or (wd/read-head (wd/path dir :stderr)) "")
                             :workdir dir
                             :run-msecs 0
                             :cached? true}
           :boundOutputs (:outputs rec))))

(defn- record!
  "Record a successful task's outputs for later `--resume` (never fails the
   run: a recording error is only logged)."
  [run task outputs exit]
  (try
    (cache/record! (:workdir run) (:session-id run) task outputs exit)
    (catch Exception e
      (log/cache-warning! {:step (:label task) :workdir (:dir task)
                           :message (str "could not record task outputs: " (.getMessage e))}))))

(defn run
  "Build and run a prepared CommandLineTool `tool` (see
   `fleur.command-line-tool/prepare`) as a task: submit it to the executor, wait,
   check the exit code against `successCodes`, and bind outputs from its `out/`.
   Throws (after logging `tool-failed!`) on a non-success exit or time-out, with
   the step, exit code, work dir and stderr tail in the message.

   When the run resumes an earlier one (`:resume`, see `fleur.engine/with-run`)
   and that run recorded a successful task with the same `:cache-key` whose
   outputs are still intact, the task is not executed: its recorded outputs are
   reused (`fleur.cache`). Every successful task is recorded for later resumes.

   Returns the tool with `:commandLine` (the full invocation, including any
   container prefix), `:task`, `:executionResult` (`{:exit :out :err :workdir
   :run-msecs}`, where :out/:err are the first MiB of the captured
   `.command.out`/`.command.err`; `:cached? true` on a cache hit) and
   `:boundOutputs`."
  [tool opts]
  (engine/with-run
    opts
    (fn [opts]
      (let [run (engine/run-context opts)
            _ (engine/check-cancelled! run)
            {:keys [task tool context container-argv]} (build tool opts)
            label (:label task)
            cmd (or container-argv (:argv task))]
        (if-let [rec (some-> (:resume-from run)
                             :run-id
                             (as-> rid (cache/lookup (:workdir run) rid (:cache-key task))))]
          (reuse run tool task cmd rec)
          (let [_ (log/command! {:step label :argv cmd})
                _ (log/task-start! {:step label :path (:path task) :hash (:hash task)
                                    :cache-key (:cache-key task)
                                    :workdir (:dir task) :resources (:resources task)})
                result (execute! run task)
                _ (log/task-done! {:step label :path (:path task) :exit (:exit result)
                                   :workdir (:dir task) :run-msecs (:run-msecs result)})
                err (wd/read-head (wd/path (:dir task) :stderr))]
            (when-not (success? task result)
              (log/tool-failed! {:step label :exit (:exit result) :workdir (:dir task)
                                 :timed-out? (:timed-out? result)
                                 :stderr (wd/read-tail (stream-file task :stderr))})
              (throw (ex-info (failure-message task result)
                              {:exit (:exit result) :tool label :workdir (:dir task)
                               :timed-out? (:timed-out? result)
                               :stderr (wd/read-tail (stream-file task :stderr))})))
            (when (seq err) (log/tool-stderr! {:step label :stderr err}))
            (let [bound (-> tool
                            (assoc :commandLine cmd
                                   :task task
                                   :executionResult {:exit (:exit result)
                                                     :out (or (wd/read-head (wd/path (:dir task) :stdout)) "")
                                                     :err (or err "")
                                                     :workdir (:dir task)
                                                     :run-msecs (:run-msecs result)})
                            (clt/bind-outputs context))]
              (validate/validate-outputs! bound (:boundOutputs bound))
              (engine/count-task! run :executed)
              (record! run task (:boundOutputs bound) (:exit result))
              bound)))))))
