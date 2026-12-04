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
      :cache-key  \"<64 hex>\"            ; content hash: tool doc + inputs + image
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

   Hashing: `:cache-key` is a deterministic SHA-256 over the canonical task
   inputs — the tool document (minus input values), the input values with File
   identity (path + size + mtime), and the container image. The work-dir
   `:hash` additionally mixes in the run's session id and the task path (step
   path + scatter index), so concurrent runs and identical scatter jobs never
   share a directory. `--resume` (Phase 1c) can reuse a directory by replaying
   the previous session id, or look tasks up by `:cache-key`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.command-line-tool :as clt]
            [fleur.container :as container]
            [fleur.docker :as docker]
            [fleur.engine :as engine]
            [fleur.executor :as ex]
            [fleur.expression :as expr]
            [fleur.log :as log]
            [fleur.runtime :as rt]
            [fleur.staging :as stg]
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

(defn file-identity
  "Replace each File/Directory in `v` by its identity for hashing: path,
   basename, size and modification time (plus literal `contents`, and the
   identity of its secondaryFiles/listing). Contents are not hashed."
  [v]
  (cond
    (stg/file-object? v)
    (let [p (or (:path v) (:location v))
          f (when p (io/file (str/replace-first (str p) #"^file://" "")))]
      (cond-> {:class (:class v) :path p :basename (:basename v)}
        (and f (.exists f))   (assoc :size (.length f) :mtime (.lastModified f))
        (contains? v :contents) (assoc :contents (:contents v))
        (:secondaryFiles v)   (assoc :secondaryFiles (mapv file-identity (:secondaryFiles v)))
        (:listing v)          (assoc :listing (mapv file-identity (:listing v)))))
    (map? v)        (into {} (map (fn [[k x]] [k (file-identity x)]) v))
    (sequential? v) (mapv file-identity v)
    :else           v))

(defn sha256-hex [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- input-values [tool]
  (into {} (map (fn [[k input]] [k (:value input)]) (:inputs tool))))

(defn cache-key
  "Deterministic content hash of a prepared `tool` invocation: the tool document
   without input values, the input values with File identity, and `image`."
  [tool image]
  (let [doc (update tool :inputs
                    (fn [inputs] (into {} (map (fn [[k i]] [k (dissoc i :value)]) inputs))))]
    (sha256-hex (pr-str (canonical {:tool doc
                                    :inputs (file-identity (input-values tool))
                                    :image image})))))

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
        ckey (cache-key tool image)
        hash (task-hash ckey (:session-id run) path)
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
        base {:id hash :hash hash :cache-key ckey :label label :path path :dir dir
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
            _ (stg/initial-work-dir! tool host-out (assoc host-ctx :runtime c-runtime) js?)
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
            task (assoc base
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
                        :staged (vec (sort (.list (io/file host-out)))))
            cargv (container/wrap-argv spec argv)]
        (wd/write! task cargv)
        ;; cwl.output.json may name container paths: map them back to out/
        {:task task :tool built :context (assoc host-ctx :container-outdir (:outdir spec))
         :container-argv cargv})
      (let [tool (cond-> tool
                   (:stage-inputs? opts) (stg/stage-inputs! host-out))
            ;; InitialWorkDir entries staged from inputs: the inputs then refer
            ;; to the staged copies (as in cwltool)
            staged (stg/initial-work-dir! tool host-out (clt/evaluation-context tool runtime) js?)
            tool (update tool :inputs stg/remap-paths staged)
            ctx (clt/evaluation-context tool runtime)
            built (clt/build-command-line tool ctx)
            env (merge (clt/cwl-env runtime) (clt/env-vars tool ctx js?))
            task (assoc base
                        :argv (vec (:commandLine built))
                        :env env
                        :stdin (some-> (ev (:stdin tool) ctx) as-path)
                        :stdout (ev (:stdout tool) ctx)
                        :stderr (ev (:stderr tool) ctx)
                        :container nil
                        :resources (resources tool ctx js?)
                        :inputs (input-values tool)
                        :staged (vec (sort (.list (io/file host-out)))))]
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

(defn run
  "Build and run a prepared CommandLineTool `tool` (see
   `fleur.command-line-tool/prepare`) as a task: submit it to the executor, wait,
   check the exit code against `successCodes`, and bind outputs from its `out/`.
   Throws (after logging `tool-failed!`) on a non-success exit or time-out, with
   the step, exit code, work dir and stderr tail in the message.

   Returns the tool with `:commandLine` (the full invocation, including any
   container prefix), `:task`, `:executionResult` (`{:exit :out :err :workdir
   :run-msecs}`, where :out/:err are the first MiB of the captured
   `.command.out`/`.command.err`) and `:boundOutputs`."
  [tool opts]
  (engine/with-run
    opts
    (fn [opts]
      (let [run (engine/run-context opts)
            _ (engine/check-cancelled! run)
            {:keys [task tool context container-argv]} (build tool opts)
            label (:label task)
            cmd (or container-argv (:argv task))
            _ (log/command! {:step label :argv cmd})
            _ (log/task-start! {:step label :path (:path task) :hash (:hash task)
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
        (-> tool
            (assoc :commandLine cmd
                   :task task
                   :executionResult {:exit (:exit result)
                                     :out (or (wd/read-head (wd/path (:dir task) :stdout)) "")
                                     :err (or err "")
                                     :workdir (:dir task)
                                     :run-msecs (:run-msecs result)})
            (clt/bind-outputs context))))))
