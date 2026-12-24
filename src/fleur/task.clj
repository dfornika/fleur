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
            [fleur.config :as config]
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

(def max-manifest-files
  "At most this many files are listed per task in a provenance manifest."
  1000)

(defn file-manifest
  "The files in a value map `values` ({param value}) as a flat provenance
   manifest: one `{:param :class :path :size :mtime :checksum}` per
   File/Directory (secondaryFiles included, listings not), with what is known
   or cheap — size/mtime from disk, `checksum` when the object carries one,
   or a `sha256$...` content hash in `:deep` cache mode. At most
   `max-manifest-files` entries."
  ([values] (file-manifest values :standard))
  ([values mode]
   (letfn [(entry [param v]
             (let [p (some-> (or (:path v) (:location v)) strip-file-uri)
                   f (when (and p (not (str/starts-with? p "_:"))) (io/file p))]
               (cond-> {:param (name param) :class (:class v)}
                 p                     (assoc :path p)
                 (and f (.isFile f))   (assoc :size (.length f) :mtime (.lastModified f))
                 (:checksum v)         (assoc :checksum (:checksum v))
                 (and f (.isFile f) (= mode :deep) (not (:checksum v)))
                 (assoc :checksum (str "sha256$" (cache/content-hash f))))))
           (walk [param v]
             (cond
               (stg/file-object? v) (cons (entry param v)
                                          (mapcat #(walk param %) (:secondaryFiles v)))
               (map? v)             (mapcat (fn [[_ x]] (walk param x)) v)
               (sequential? v)      (mapcat #(walk param %) v)
               :else                nil))]
     (->> values
          (mapcat (fn [[k v]] (walk k v)))
          (take max-manifest-files)
          vec))))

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
                 (dissoc :fleur/tag)              ; display only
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

(defn- cuda-requirement
  "cwltool's `CUDARequirement` extension (requirements or hints, any namespace
   prefix), or nil."
  [tool]
  (let [cuda? #(str/ends-with? (str (some-> (:class %) name)) "CUDARequirement")
        find (fn [reqs] (cond
                          (map? reqs) (some (fn [[k v]] (when (str/ends-with? (name k) "CUDARequirement") v)) reqs)
                          (sequential? reqs) (first (filter cuda? reqs))))]
    (or (find (:requirements tool)) (find (:hints tool)))))

(defn resources
  "The task's resource request: `ResourceRequirement` `coresMin`/`ramMin`
   (falling back to the max; default 1 core, 256 MiB), `outdirMin`/`tmpdirMin`
   (MiB), `ToolTimeLimit` `timelimit` (seconds; nil/0 = unlimited) and GPUs
   (cwltool's `CUDARequirement` `cudaDeviceCountMin`, default 1 when present)."
  [tool context js?]
  (let [rr (rt/find-requirement tool "ResourceRequirement")
        ttl (rt/find-requirement tool "ToolTimeLimit")
        cuda (cuda-requirement tool)
        n #(eval-num % context js?)]
    (cond->
     {:cores (or (n (:coresMin rr)) (n (:coresMax rr)) 1)
      :ram (or (n (:ramMin rr)) (n (:ramMax rr)) 256)
      :outdir-min (n (:outdirMin rr))
      :tmpdir-min (n (:tmpdirMin rr))
      :time-limit (let [t (n (:timelimit ttl))] (when (and t (pos? t)) t))}
      cuda (assoc :gpus (long (or (n (:cudaDeviceCountMin cuda)) 1))))))

(defn- adjustments
  "Resource adjustments for a task from the run config and its retry state:
   the step settings (`fleur.config/step-settings`: cpus, mem, time, gpus,
   partition, ...) and the escalation factors of earlier failed attempts
   (`:fleur/escalation` `{:memory f :time f}`), capped by the retry policy's
   `maxMemory`/`maxTime`."
  [cfg label path tag opts]
  (let [step (config/step-settings cfg label path tag)
        esc (:fleur/escalation opts)
        policy (config/retry-policy cfg step)]
    {:step step
     :cores (:cpus step)
     :mem (:mem step)
     :time (:time step)
     :gpus (:gpus step)
     :memory-factor (:memory esc 1.0)
     :time-factor (:time esc 1.0)
     :max-memory (:maxMemory policy)
     :max-time (:maxTime policy)}))

(defn- scale [x f cap]
  (when x
    (let [v (long (Math/ceil (* (double x) (double f))))]
      (if cap (min v (long cap)) v))))

(defn- adjusted-runtime
  "The runtime object with `cores`/`ram` from the step settings and memory
   escalation (so `runtime.cores`/`runtime.ram` match what the task gets)."
  [runtime adj]
  (cond-> runtime
    (:cores adj) (assoc :cores (:cores adj))
    (or (:mem adj) (not= 1.0 (:memory-factor adj)))
    (assoc :ram (scale (or (:mem adj) (:ram runtime)) (:memory-factor adj) (:max-memory adj)))))

(defn- adjusted-resources
  "The task's `resources` with the config's step settings and the retry
   escalation applied."
  [res runtime adj]
  (let [t (or (:time adj) (:time-limit res))]
    (cond-> (assoc res :cores (:cores runtime) :ram (:ram runtime))
      (not (:cores adj)) (assoc :cores (:cores res))
      (not (or (:mem adj) (not= 1.0 (:memory-factor adj)))) (assoc :ram (:ram res))
      t (assoc :time-limit (scale t (:time-factor adj) (:max-time adj)))
      (:gpus adj) (assoc :gpus (:gpus adj)))))

(defn- executor-opts
  "Per-task scheduler options from the step settings (SLURM partition,
   account, qos, extra sbatch options)."
  [step]
  (not-empty (select-keys step [:partition :account :qos :clusterOptions])))

(defn- task-label [tool path]
  (if (seq path) (str/join "/" (map str path)) (clt/tool-label tool)))

(defn- task-tag
  "The task's tag (Nextflow's `tag`): a short per-task name such as a sample
   id, shown next to its label in logs, events and the TUI. The first of the
   config step setting `tag`, the enclosing workflow step's `fleur:tag`
   (already evaluated, `:fleur/tag` in `opts`) and the tool's own `fleur:tag`,
   expressions evaluated against the task's inputs. A tag that fails to
   evaluate or is null/blank is dropped with a warning; it never fails a task."
  [tool opts step-settings ctx js? label]
  (let [ev (fn [src]
             (try (let [v (expr/evaluate src ctx {:js? js?})]
                    (when-not (or (nil? v) (and (string? v) (str/blank? v)))
                      (if (string? v) v (expr/py-json-dumps v))))
                  (catch Exception e
                    (log/config-warning! {:step label
                                          :message (str label ": tag " (pr-str src)
                                                        " failed: " (ex-message e))})
                    nil)))]
    (or (some-> (:tag step-settings) ev)
        (:fleur/tag opts)
        (some-> (:fleur/tag tool) ev))))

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

(defn- staged-container-paths
  "For InitialWorkDir entries staged from inputs (`staged`: source path ->
   staged host path): source path -> the staged copy's path in the container
   (under the container outdir, or an absolute entryname's mount point)."
  [staged host-out c-out]
  (let [abs (into {} (map (juxt :host :container)) (:fleur/absolute-entries (meta staged)))
        prefix (str host-out "/")]
    (into {}
          (keep (fn [[src dest]]
                  (cond
                    (contains? abs dest)           [src (abs dest)]
                    (= dest host-out)              [src c-out]
                    (str/starts-with? dest prefix) [src (str c-out "/" (subs dest (count prefix)))])))
          staged)))

(defn build
  "Build the task for a prepared `tool` within the run context in `opts`: hash
   it, prepare its work directory, stage InitialWorkDir entries (and inputs, with
   `:stage-inputs?`) into `out/`, evaluate the command line and redirections,
   plan the container (pulling its image) and write the work-dir scripts.

   Run config (`fleur.config`, in the run context): the task's step settings
   override its cores/RAM/time/GPUs (and runtime.cores/ram) and add scheduler
   options (`:executor-opts`); a retry (`:fleur/attempt` > 1) runs in a fresh
   directory with the escalation in `:fleur/escalation` applied.

   Returns `{:task task :tool built-tool :context ctx :container-argv argv|nil}`
   where `built-tool` carries `:commandLine` and `ctx` is the host-side
   evaluation context used to bind outputs."
  [tool opts]
  (let [run (engine/run-context opts)
        js? (clt/inline-javascript? tool)
        req (when-not (= :none (:container-engine opts)) (container/requirement tool))
        image (when req (docker/docker-image req))
        path (vec (:task-path opts))
        attempt (or (:fleur/attempt opts) 1)
        label (task-label tool path)
        ;; the tag first: step settings may match it (`align:sampleA`); it
        ;; sees the inputs, not runtime.*
        tag (task-tag tool opts (config/step-settings (:config run) label path)
                      (clt/evaluation-context tool nil) js? label)
        adj (adjustments (:config run) label path tag opts)
        mode (or (:cache-mode run) :standard)
        ikey (cache-key tool image mode)
        ;; a retry runs in a fresh directory: the failed attempt's stays for
        ;; inspection
        hash (task-hash ikey (:session-id run) (cond-> path (> attempt 1) (conj {:attempt attempt})))
        dir (wd/prepare-dir! (wd/task-dir (:workdir run) hash))
        host-out (wd/path dir :outdir)
        host-tmp (wd/path dir :tmpdir)
        runtime (-> (rt/make-runtime tool (merge (select-keys opts [:cores :ram])
                                                 {:outdir host-out :tmpdir host-tmp}))
                    (adjusted-runtime adj))
        ;; input secondaryFiles (discovered for top-level runs only) and
        ;; Directory listings per loadListing
        tool (-> tool
                 (clt/add-input-secondary-files (clt/evaluation-context tool runtime)
                                                (not (:fleur/nested? opts)))
                 clt/load-input-listings)
        ev (fn [v ctx] (when v (expr/evaluate v ctx {:js? js?})))
        keyed #(assoc % :cache-key (resolved-key % tool ikey mode))
        base (cond-> {:id hash :hash hash :input-key ikey :label label :path path :dir dir
                      :attempt attempt
                      :tag tag
                      :success-codes (vec (or (seq (:successCodes tool)) [0]))
                      :runtime runtime}
               (executor-opts (:step adj)) (assoc :executor-opts (executor-opts (:step adj))))
        res #(adjusted-resources (resources tool % js?) runtime adj)
        ;; non-local executors: the wrapper enforces the time limit itself
        ;; (the local executor kills the task at the limit from the JVM)
        guard-time (fn [t]
                     (let [limit (get-in t [:resources :time-limit])]
                       (cond-> t
                         (and limit (pos? limit) (not= :local (or (:executor-kind run) :local)))
                         (assoc :wrapper-time-limit (long (Math/ceil (double limit)))))))]
    (if req
      (let [spec (cond-> (container/plan tool req host-out host-tmp opts)
                   (= :apptainer (:container-engine opts))
                   (assoc :engine-opts (merge {:cacheDir (str (:workdir run) "/sif")}
                                              (:container-opts opts))))
            c-runtime (assoc runtime :outdir (:outdir spec) :tmpdir (:tmpdir spec))
            host-ctx (clt/evaluation-context tool runtime)
            ;; InitialWorkDirRequirement stages onto the HOST outdir, so File
            ;; sources resolve to host paths; runtime.* references are consumed
            ;; inside the container, so use the container runtime there.
            ;; absolute entrynames only when the container is required (CWL)
            staged (stg/initial-work-dir! tool host-out (assoc host-ctx :runtime c-runtime) js?
                                          (when (container-required? tool) (wd/path dir :iwd)))
            spec (update spec :mounts into (iwd-mounts staged))
            ;; inputs staged by InitialWorkDir refer to the staged copies (as in
            ;; cwltool), at their in-container paths; the rest to their mounts
            c-tool (docker/remap-tool-paths
                    tool (merge (:path-map spec)
                                (staged-container-paths staged host-out (:outdir spec))))
            c-ctx (clt/evaluation-context c-tool c-runtime)
            built (clt/build-command-line c-tool c-ctx)
            ;; CWL: HOME = runtime.outdir, TMPDIR = runtime.tmpdir (container
            ;; side); EnvVarRequirement may override them
            env (merge (clt/cwl-env c-runtime) (clt/env-vars tool c-ctx js?))
            spec (assoc spec
                        :network? (container/network-enabled? tool c-ctx js?)
                        :env env
                        :name (str "fleur-" hash))
            spec (cond-> (container/prepare! spec)
                   ;; GPUs requested: the engine exposes them (apptainer --nv)
                   (:gpus (res c-ctx)) (assoc :gpus (:gpus (res c-ctx))))
            argv (vec (:commandLine built))
            task (guard-time (keyed
                  (assoc base
                        :argv argv
                        :env env
                        ;; stdin is redirected into `docker run` from the host
                        :stdin (some-> (ev (:stdin tool) host-ctx) as-path)
                        :stdout (ev (:stdout tool) c-ctx)
                        :stderr (ev (:stderr tool) c-ctx)
                        :container spec
                        :kill-argv (container/kill-argv spec)
                        :resources (res c-ctx)
                        :inputs (input-values tool)
                        :staged (vec (sort (.list (io/file host-out)))))))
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
            task (guard-time (keyed
                  (assoc base
                        :argv (vec (:commandLine built))
                        :env env
                        :stdin (some-> (ev (:stdin tool) ctx) as-path)
                        :stdout (ev (:stdout tool) ctx)
                        :stderr (ev (:stderr tool) ctx)
                        :container nil
                        :resources (res ctx)
                        :inputs (input-values tool)
                        :staged (vec (sort (.list (io/file host-out)))))))]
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
    (str (log/task-name (:label task) (:tag task))
         (if (:timed-out? result)
           (str " timed out after " (get-in task [:resources :time-limit]) "s")
           (str " failed (exit " (:exit result)
                (cond
                  (:reason result) (str ", " (name (:reason result)))
                  (= 137 (:exit result)) ": killed by SIGKILL, often out of memory")
                ")"))
         (when (> (:attempt task 1) 1) (str " on attempt " (:attempt task)))
         (when-let [j (:job-id result)]
           (str "\n  job: " j (when-let [st (:state result)] (str " (" st ")"))))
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
    (log/task-cached! {:step label :tag (:tag task) :path (:path task) :cache-key (:cache-key task)
                       :workdir dir :resumed-from (get-in run [:resume-from :name])
                       :inputs (file-manifest (input-values tool) (:cache-mode run :standard))})
    (log/task-outputs! {:step label :tag (:tag task) :workdir dir :outputs (file-manifest (:outputs rec))})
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

(defn failure-reason
  "Why a task failed, for retry decisions: the executor's `:reason` (e.g.
   SLURM `:oom`, `:node-fail`, `:preempted`), `:timeout` when it was killed for
   its time limit, `:oom` for exit 137 (SIGKILL, typically the OOM killer),
   else nil (an ordinary non-zero exit)."
  [result]
  (or (:reason result)
      (when (:timed-out? result) :timeout)
      (when (= 137 (:exit result)) :oom)))

(defn escalated-resources
  "The resources (`:ram`, `:time-limit`) that change when the escalation goes
   from `esc` to `esc'`, scaled from the failed task's `resources`; nil when
   nothing changes (so a retry message only mentions real escalations)."
  [resources esc esc']
  (let [f (merge {:memory 1.0 :time 1.0} esc)
        f' (merge {:memory 1.0 :time 1.0} esc')
        scale (fn [v k] (long (Math/ceil (* v (/ (get f' k) (get f k))))))]
    (not-empty
     (cond-> {}
       (and (:ram resources) (not= (:memory f) (:memory f')))
       (assoc :ram (scale (:ram resources) :memory))
       (and (:time-limit resources) (not= (:time f) (:time f')))
       (assoc :time-limit (scale (:time-limit resources) :time))))))

(defn escalate
  "The escalation after a failure with `reason`, on top of `esc` (`{:memory f
   :time f}`): memory times `memoryFactor` after an OOM kill, time times
   `timeFactor` after a time-out."
  [esc reason policy]
  (let [esc (merge {:memory 1.0 :time 1.0} esc)]
    (case reason
      :oom     (update esc :memory * (double (:memoryFactor policy 1.0)))
      :timeout (update esc :time * (double (:timeFactor policy 1.0)))
      esc)))

(defn- run-attempt
  "Build `tool` for one attempt and run it (or reuse a cached result on the
   first attempt). Returns `{:bound tool}` on success, or `{:failed result
   :task task :step step-settings}`."
  [tool opts run]
  (let [{:keys [task tool context container-argv]} (build tool opts)
        label (:label task)
        cmd (or container-argv (:argv task))]
    (if-let [rec (when (and (= 1 (:attempt task))
                            (not (some-> (:force run) (config/step-matches? label (:path task) (:tag task)))))
                   (some-> (:resume-from run)
                           :run-id
                           (as-> rid (cache/lookup (:workdir run) rid (:cache-key task)))))]
      {:bound (reuse run tool task cmd rec)}
      (let [_ (log/command! {:step label :argv cmd})
            _ (log/task-start! {:step label :tag (:tag task) :path (:path task) :hash (:hash task)
                                :cache-key (:cache-key task) :attempt (:attempt task)
                                :workdir (:dir task) :resources (:resources task)
                                :inputs (file-manifest (input-values tool) (:cache-mode run :standard))})
            result (execute! run task)
            usage (wd/read-usage (:dir task))
            _ (log/task-done! (cond-> {:step label :tag (:tag task) :path (:path task) :exit (:exit result)
                                       :success? (boolean (success? task result))
                                       :workdir (:dir task) :run-msecs (:run-msecs result)}
                                (:job-id result) (assoc :job-id (:job-id result))
                                (:reason result) (assoc :reason (:reason result))
                                usage (assoc :usage usage)))
            err (wd/read-head (wd/path (:dir task) :stderr))]
        (if-not (success? task result)
          {:failed result :task task}
          (do
            (when (seq err) (log/tool-stderr! {:step label :tag (:tag task) :stderr err}))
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
              (log/task-outputs! {:step label :tag (:tag task) :workdir (:dir task)
                                  :outputs (file-manifest (:boundOutputs bound))})
              (engine/count-task! run :executed)
              (record! run task (:boundOutputs bound) (:exit result))
              {:bound bound})))))))

(defn run
  "Build and run a prepared CommandLineTool `tool` (see
   `fleur.command-line-tool/prepare`) as a task: submit it to the executor, wait,
   check the exit code against `successCodes`, and bind outputs from its `out/`.
   Throws (after logging `tool-failed!`) on a non-success exit or time-out, with
   the step, exit code, work dir and stderr tail in the message.

   Retries: with a retry policy in the run config (`fleur.config/retry-policy`:
   `maxRetries` > 0, globally or for the step), a failure matching `retryOn`
   (exit codes, or oom/timeout/node_fail/preempted/killed/any; see
   `failure-reason`) is retried in a fresh work directory, with memory scaled
   by `memoryFactor` after an OOM kill and time by `timeFactor` after a
   time-out (cumulative, capped by `maxMemory`/`maxTime`). This works the same
   for every executor.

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
      (let [run (engine/run-context opts)]
        (loop [attempt 1 esc nil]
          (engine/check-cancelled! run)
          (let [aopts (cond-> opts
                        (> attempt 1) (assoc :fleur/attempt attempt :fleur/escalation esc))
                {:keys [bound failed task]} (run-attempt tool aopts run)]
            (if bound
              bound
              (let [label (:label task)
                    result failed
                    reason (failure-reason result)
                    policy (config/retry-policy (:config run)
                                                (config/step-settings (:config run) label (:path task) (:tag task)))
                    max-attempts (inc (:maxRetries policy 0))]
                (if (and (< attempt max-attempts)
                         (not @(:cancelled? run))
                         (config/retryable? policy {:exit (:exit result) :reason reason}))
                  (let [esc' (escalate esc reason policy)]
                    (log/task-retry! {:step label :tag (:tag task) :path (:path task) :attempt (inc attempt)
                                      :max-attempts max-attempts :reason reason
                                      :exit (:exit result) :workdir (:dir task)
                                      :job-id (:job-id result)
                                      :escalation esc'
                                      :resources (escalated-resources (:resources task) esc esc')})
                    (recur (inc attempt) esc'))
                  (let [stderr (wd/read-tail (stream-file task :stderr))]
                    (log/tool-failed! {:step label :tag (:tag task) :exit (:exit result) :workdir (:dir task)
                                       :timed-out? (:timed-out? result) :reason reason
                                       :job-id (:job-id result) :attempt attempt
                                       :stderr stderr})
                    (throw (ex-info (failure-message task result)
                                    {:exit (:exit result) :tool label :workdir (:dir task)
                                     :timed-out? (:timed-out? result) :reason reason
                                     :attempts attempt
                                     :stderr stderr}))))))))))))
