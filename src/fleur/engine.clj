(ns fleur.engine
  "Run-level engine plumbing shared by the process runners.

   A *run* is one top-level `fleur.process/run` (or a direct
   `command-line-tool/run` / `workflow/run` call). `with-run` sets up its
   context once and passes it down to every nested process in `opts` under
   `::run`:

     {:executor   <fleur.executor/Executor>  ; local by default, shut down at the end
      :executor-kind :local|:slurm           ; which executor (config `executor`)
      :config     {…}                        ; the normalized run config (fleur.config)
      :workdir    \"/abs/work\"                ; task work directories live here
      :session-id \"uuid\"                     ; part of every task hash; = run id
      :run-name   \"brave_curie\"              ; generated name (fleur.history)
      :cache-mode :standard|:deep              ; input file identity for cache keys
      :resume-from nil|{:run-id :name}         ; the run whose tasks may be reused
      :stats      (atom {:executed n :cached m})
      :inflight   (atom #{task-id ...})        ; tasks submitted and not finished
      :failure    (atom nil|Throwable)         ; the run's first (root) failure
      :cancelled? (atom false)                 ; set on failure: start nothing new
      :events     <fleur.events sink>          ; live state atom + events.jsonl
      :force      nil|[\"glob\" ...]}          ; steps never taken from the cache

   It also provides the concurrency helpers the dataflow scheduler uses
   (`async`, `after`, `await-all`) with fail-fast semantics: the first real
   failure is recorded, every in-flight task is cancelled through the executor,
   and the root failure (not the resulting cancellations) is what surfaces.

   At the end of a top-level run with an `:outdir`, `publish-outputs` copies (or
   hard-links, for files in the work dir) every output File/Directory into the
   outdir and rewrites the output object to refer to the copies, so the work
   directory can be cleaned without breaking the results."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.cache :as cache]
            [fleur.events :as events]
            [fleur.executor :as ex]
            [fleur.executor.local :as local]
            [fleur.history :as hist]
            [fleur.log :as log]
            [fleur.staging :as stg]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.nio.file Files LinkOption]
           [java.util UUID]
           [java.util.concurrent CompletableFuture CompletionException
            ExecutionException Executors]
           [java.util.function BiConsumer Function Supplier]))

;;; ---------------------------------------------------------------------------
;;; Run context
;;; ---------------------------------------------------------------------------

(defn run-context
  "The run context carried in `opts`, or nil outside `with-run`."
  [opts]
  (::run opts))

(defn resolve-workdir
  "The library's work directory: `:workdir` from `opts`, else `$FLEUR_WORKDIR`,
   else a fresh temporary directory. (The CLI defaults to `./work` instead.)"
  [opts]
  (let [d (or (:workdir opts)
              (not-empty (System/getenv "FLEUR_WORKDIR"))
              (wd/create-temp-workdir))
        f (.getAbsoluteFile (io/file d))]
    (.mkdirs f)
    (.getPath f)))

(defn- unwrap
  "Strip CompletionException/ExecutionException wrappers."
  [^Throwable e]
  (if (and (or (instance? CompletionException e) (instance? ExecutionException e))
           (.getCause e))
    (recur (.getCause e))
    e))

(defn fail!
  "Record `e` as the run's failure (the first non-cancellation failure wins),
   stop starting new work, and cancel every in-flight task."
  [run e]
  (let [e (unwrap e)]
    (when (and run (not (ex/cancellation? e)))
      (compare-and-set! (:failure run) nil e)
      (when (compare-and-set! (:cancelled? run) false true)
        (doseq [id @(:inflight run)]
          (ex/cancel! (:executor run) id))))))

(defn cancel-run!
  "Cancel a running run (its context, see `run-context`): record a
   user-cancellation as its failure, start nothing new and cancel every
   in-flight task. The run then ends with status `:cancelled`."
  ([run] (cancel-run! run "run cancelled"))
  ([run message]
   (fail! run (ex-info message {:fleur/error :cancelled}))))

(defn- cancelled-by-user? [run e]
  (= :cancelled (:fleur/error (ex-data (or (some-> run :failure deref) (unwrap e))))))

(defn check-cancelled!
  "Throw a CancellationException if the run has been cancelled (fail-fast)."
  [run]
  (when (and run @(:cancelled? run))
    (throw (java.util.concurrent.CancellationException. "run cancelled after a failure"))))

;;; ---------------------------------------------------------------------------
;;; Concurrency helpers (virtual threads)
;;; ---------------------------------------------------------------------------

(defonce ^:private vthreads (Executors/newVirtualThreadPerTaskExecutor))

(defn async
  "Run `f` (no args) on a fresh virtual thread, conveying dynamic bindings.
   Returns a CompletableFuture of its value."
  ^CompletableFuture [f]
  (let [f (bound-fn* f)]
    (CompletableFuture/supplyAsync (reify Supplier (get [_] (f))) vthreads)))

(defn after
  "A future that runs `f` (no args) on a virtual thread once every future in
   `deps` has completed successfully; it fails without running `f` if any of
   them fails."
  ^CompletableFuture [deps f]
  (let [f (bound-fn* f)]
    (.thenApplyAsync (CompletableFuture/allOf (into-array CompletableFuture deps))
                     (reify Function (apply [_ _] (f)))
                     vthreads)))

(defn await-all
  "Wait for `futs`; return their values (a vector, in order). Fail fast: as soon
   as any future fails, record it with `fail!` (cancelling the run's in-flight
   tasks) and throw the run's root failure."
  [run futs]
  (let [futs (vec futs)
        failed (CompletableFuture.)]
    (doseq [^CompletableFuture f futs]
      (.whenComplete f (reify BiConsumer
                         (accept [_ _ e]
                           (when e
                             (fail! run e)
                             (.complete failed (unwrap e)))))))
    (try
      (.join (CompletableFuture/anyOf
              (into-array CompletableFuture
                          [(CompletableFuture/allOf (into-array CompletableFuture futs)) failed])))
      (catch Throwable _ nil))
    (let [e (or (when (.isDone failed) (.join failed))
                (some (fn [^CompletableFuture f]
                        (when (.isCompletedExceptionally f)
                          (try (.join f) nil (catch Throwable t (unwrap t)))))
                      futs))]
      (when e
        (throw (or (some-> run :failure deref) e)))
      (mapv #(.join ^CompletableFuture %) futs))))

;;; ---------------------------------------------------------------------------
;;; Publishing outputs into the outdir
;;; ---------------------------------------------------------------------------

(defn- strip-file-uri [s]
  (if (and (string? s) (str/starts-with? s "file://")) (subs s (count "file://")) s))

(defn- source-path [obj]
  (or (:path obj) (strip-file-uri (:location obj))))

(defn- under? [^String path ^String dir]
  (and path dir (str/starts-with? path (str dir "/"))))

(defn- delete-tree! [^File f]
  (when (and (.isDirectory f) (not (Files/isSymbolicLink (.toPath f))))
    (doseq [c (.listFiles f)] (delete-tree! c)))
  (.delete f))

(defn- copy-or-link!
  "Copy `src` to `dest` (recursively for a directory). Regular files under
   `workdir` are hard-linked when possible (falling back to a copy); anything
   else is copied. Never symlinks: the work dir may be cleaned later."
  [^File src ^File dest workdir]
  (when (or (.exists dest) (Files/isSymbolicLink (.toPath dest)))
    (delete-tree! dest))
  (io/make-parents dest)
  (if (.isDirectory src)
    (do (.mkdirs dest)
        (doseq [^File c (.listFiles src)]
          (copy-or-link! c (io/file dest (.getName c)) workdir)))
    (when-not (and (under? (.getPath src) workdir)
                   (not (Files/isSymbolicLink (.toPath src)))
                   (try (Files/createLink (.toPath dest) (.toPath src)) true
                        (catch Exception _ false)))
      (Files/copy (.toPath src) (.toPath dest)
                  ^"[Ljava.nio.file.CopyOption;" (make-array java.nio.file.CopyOption 0)))))

(defn- relocate
  "Rewrite a File/Directory object (and its Directory listing) from `src` to
   `dest` paths."
  [obj ^String src ^String dest]
  (let [move (fn [p] (if (= p src) dest (if (under? p src) (str dest (subs p (count src))) p)))
        fix (fn fix [o]
              (let [p (source-path o)]
                (if-not p
                  o
                  (let [np (move p)]
                    (cond-> (assoc o :path np)
                      (:dirname o)  (assoc :dirname (.getParent (io/file np)))
                      (:location o) (assoc :location (if (str/starts-with? (str (:location o)) "file://")
                                                       (str "file://" np) np))
                      (:listing o) (update :listing #(mapv fix %)))))))]
    (fix obj)))

(defn publish-outputs
  "Copy every File/Directory in the `outputs` value into `outdir` and return the
   value rewritten to refer to the copies. A File's secondaryFiles are placed
   next to it. Name clashes (e.g. the same basename from several scatter jobs)
   go into numbered subdirectories `<outdir>/2/`, `<outdir>/3/`, ...; the same
   source referenced twice is published once. Literal Files (no path) and
   non-File values pass through."
  [outputs outdir workdir]
  (let [outdir (.getPath (.getAbsoluteFile (io/file outdir)))
        used (atom {})                     ; dest path -> src path
        published (atom {})                ; src path -> dest path
        publish1 (fn [obj target-dir]
                   (let [src (source-path obj)
                         dest (or (get @published src)
                                  (let [d (.getPath (io/file target-dir (or (:basename obj) (.getName (io/file src)))))]
                                    (copy-or-link! (io/file src) (io/file d) workdir)
                                    (swap! used assoc d src)
                                    (swap! published assoc src d)
                                    d))]
                     (relocate obj src dest)))
        publishable? (fn [obj] (when-let [p (source-path obj)] (.exists (io/file p))))
        group-dir (fn [members]
                    (first (for [dir (cons outdir (map #(str outdir "/" %) (iterate inc 2)))
                                 :when (every? (fn [m]
                                                 (let [src (source-path m)
                                                       d (.getPath (io/file dir (or (:basename m) (.getName (io/file src)))))]
                                                   (or (not (contains? @used d))
                                                       (= src (get @used d)))))
                                               members)]
                             dir)))
        walk (fn walk [v]
               (cond
                 (and (stg/file-object? v) (publishable? v))
                 (let [secs (filter publishable? (:secondaryFiles v))
                       dir (group-dir (cons v secs))]
                   (cond-> (publish1 v dir)
                     (:secondaryFiles v)
                     (assoc :secondaryFiles
                            (mapv #(if (publishable? %) (publish1 % dir) %) (:secondaryFiles v)))))

                 (stg/file-object? v) v
                 (map? v)        (into (empty v) (map (fn [[k x]] [k (walk x)]) v))
                 (sequential? v) (mapv walk v)
                 :else           v))]
    (.mkdirs (io/file outdir))
    (walk outputs)))

;;; ---------------------------------------------------------------------------
;;; Run history, resume, task counts
;;; ---------------------------------------------------------------------------

(defn count-task!
  "Count a finished task of kind `k` (`:executed` or `:cached`) for the run
   summary."
  [run k]
  (when-let [stats (:stats run)]
    (swap! stats update k (fnil inc 0))))

(defn cache-mode
  "The run's cache mode from `opts` `:cache`: `:standard` (default; input files
   identified by path + size + mtime) or `:deep` (by content)."
  [opts]
  (let [m (some-> (:cache opts) name keyword)]
    (cond
      (nil? m) :standard
      (cache/cache-modes m) m
      :else (throw (ex-info (str "unknown cache mode " (pr-str (:cache opts))
                                 " (expected standard or deep)")
                            {:cache (:cache opts)})))))

(defn- resolve-resume
  "The run record to resume from for `opts` `:resume` (true = the last run in
   `workdir`; a string = a run name or session id), or nil."
  [workdir opts session-id]
  (let [r (:resume opts)]
    (when (and r (not= r false))
      (let [ref (if (and (string? r) (str/blank? r)) true r)]
        (or (hist/find-run workdir ref session-id)
            (if (true? ref)
              (do (log/cache-warning! {:message (str "--resume: no previous run in " workdir
                                                     "; running everything")})
                  nil)
              (throw (ex-info (str "--resume: no run named or with session id " (pr-str ref)
                                   " in " workdir)
                              {:resume ref :workdir workdir}))))))))

;;; ---------------------------------------------------------------------------
;;; Executor / container engine selection
;;; ---------------------------------------------------------------------------

(defn executor-kind
  "The executor to use: `:executor-kind` in opts, else the config's
   `executor`, else `:local`."
  [opts]
  (or (some-> (:executor-kind opts) name keyword)
      (get-in opts [:config :executor])
      :local))

(defn container-engine
  "The container engine for tools with a DockerRequirement: `:container-engine`
   in opts, else the config's `container.engine` (`singularity` is the
   apptainer engine under its old binary name), else nil (= docker)."
  [opts]
  (some-> (or (:container-engine opts) (get-in opts [:config :container :engine]))
          name keyword
          (#(if (= % :singularity) :apptainer %))))

(defn make-executor
  "Create the executor of `kind` for a run named `run-name`:
   - `:local`: budget from `:max-cores`/`:max-ram` in opts, else the config's
     `local.maxCores`/`local.maxRam`, else the machine;
   - `:slurm`: `fleur.executor.slurm`, configured by the config's `slurm`
     section."
  [kind cfg opts run-name]
  (case kind
    :local (local/make-executor
            (cond-> {}
              (or (:max-cores opts) (get-in cfg [:local :maxCores]))
              (assoc :max-cores (or (:max-cores opts) (get-in cfg [:local :maxCores])))
              (or (:max-ram opts) (get-in cfg [:local :maxRam]))
              (assoc :max-ram (or (:max-ram opts) (get-in cfg [:local :maxRam])))))
    :slurm (do
             ;; fail before anything runs if the config names a partition the
             ;; cluster doesn't have (sbatch would reject every such job)
             ((requiring-resolve 'fleur.executor.slurm/preflight!)
              (:slurm cfg)
              (concat (when-let [p (get-in cfg [:slurm :partition])] [[p "slurm.partition"]])
                      (for [[glob settings] (:steps cfg)
                            :let [p (:partition settings)] :when p]
                        [p (str "steps.\"" glob "\"")])))
             ((requiring-resolve 'fleur.executor.slurm/make-executor)
              (assoc (:slurm cfg) :run-name run-name)))
    (throw (ex-info (str "unknown executor " (pr-str kind) " (expected local or slurm)")
                    {:executor kind}))))

;;; ---------------------------------------------------------------------------
;;; with-run
;;; ---------------------------------------------------------------------------

(declare run-top-level)

(defn with-run
  "Call `(f opts)` inside a run context. Nested calls (opts already carrying
   one) just call `f`. A top-level call:

   - uses `(:executor opts)` or creates one (see `make-executor`: local, or
     SLURM per `:executor-kind`/the `:config`'s `executor`) that it shuts down
     at the end;
   - carries the run config (`:config`, see `fleur.config`: per-step resource
     overrides, retry policy) and the container engine (`:container-engine`,
     `:container-opts`) down to every task;
   - uses the work directory from `resolve-workdir` (`:workdir`, else
     `$FLEUR_WORKDIR`, else a temp dir) and a fresh `:session-id` (unless
     given), which is also the run id;
   - records the run in the work dir's history (`fleur.history`: a generated
     name, start/end, status, `:document`/`:command-line` from opts, task
     counts) and logs a summary at the end;
   - with `:resume` (true = the last run in the work dir, or a run name /
     session id) reuses that run's successful tasks whose cache keys match
     (see `fleur.task/run`, `fleur.cache`); `:cache` `:deep` hashes input file
     contents instead of path + size + mtime;
   - when `:outdir` is set, publishes the result's `:boundOutputs` into it (see
     `publish-outputs`);
   - records every lifecycle event in the run's `fleur.events` sink (state
     atom `:fleur.events/state` if given, and `events.jsonl`);
   - calls `(::on-start run)` with the run context once it exists (the
     `fleur.api` handle uses it to cancel the run with `cancel-run!`)."
  [opts f]
  (if (run-context opts)
    (f (dissoc opts ::inputs))
    ;; The run's event sink (fleur.events): bound for everything the run does
    ;; (virtual threads convey it), so every lifecycle event lands in the run's
    ;; state atom and in .fleur/runs/<id>/events.jsonl.
    (let [workdir (resolve-workdir opts)
          session-id (str (or (:session-id opts) (UUID/randomUUID)))
          snk (events/sink {:run-id session-id
                            :file (hist/events-file workdir session-id)
                            :state (:fleur.events/state opts)})]
      (try
        (binding [events/*sink* snk]
          (run-top-level (assoc opts :workdir workdir :session-id session-id) f snk))
        (finally (events/close! snk))))))

(defn- run-top-level
  "The body of a top-level `with-run` (see there), with the event sink `snk`
   bound."
  [opts f snk]
  (let [;; Load the lazily-resolved process namespaces before anything runs
          ;; concurrently: `requiring-resolve` from several threads at once can
          ;; return a var that another thread is still loading (interned but
          ;; unbound) -> "Attempting to call unbound fn".
        _ (require 'fleur.task 'fleur.workflow)
        mode (cache-mode opts)
        owned? (nil? (:executor opts))
        workdir (:workdir opts)
        session-id (:session-id opts)
        resume-from (resolve-resume workdir opts session-id)
        _ (when (and resume-from (:cache-mode resume-from) (not= mode (:cache-mode resume-from)))
            (log/cache-warning! {:message (str "resuming " (:name resume-from) " which used --cache="
                                               (name (:cache-mode resume-from)) ", now --cache="
                                               (name mode) ": no task will match")}))
        rec (hist/start-run! workdir (cond-> {:run-id session-id :cache-mode mode}
                                       (:document opts)     (assoc :document (str (:document opts)))
                                       (:command-line opts) (assoc :command-line (vec (:command-line opts)))
                                       resume-from (assoc :resumed-from (select-keys resume-from [:run-id :name]))))
        _ (when (contains? opts ::inputs)
            (try (hist/write-inputs! workdir session-id (::inputs opts)
                                     (or (:job-basedir opts) (:basedir opts) (System/getProperty "user.dir")))
                 (catch Exception _ nil)))
        opts (dissoc opts ::inputs)
        cfg (or (:config opts) {})
        kind (executor-kind opts)
        engine (container-engine opts)
        executor (or (:executor opts)
                     (make-executor kind cfg opts (:name rec)))
        run {:executor executor
             :executor-kind kind
             :config cfg
             :workdir workdir
             :session-id session-id
             :run-name (:name rec)
             :cache-mode mode
             :resume-from (when resume-from (select-keys resume-from [:run-id :name]))
             :stats (atom {:executed 0 :cached 0})
             :inflight (atom #{})
             :failure (atom nil)
             :cancelled? (atom false)
             :events snk
             :force (seq (::force opts))}
        _ (when-let [on-start (::on-start opts)] (on-start run))
        ;; the run control socket (fleur.server): clients attach to the run
        srv (when (::control-socket? opts)
              (try ((requiring-resolve 'fleur.server/start!) run snk)
                   (catch Exception e
                     (log/config-warning! {:message (str "no control socket for this run: " (.getMessage e))})
                     nil)))
        t0 (System/nanoTime)
        finish! (fn [status err]
                  (let [tasks @(:stats run)]
                    (try (hist/finish-run! workdir rec status
                                           (cond-> {:tasks tasks}
                                             err (assoc :error (str (.getMessage ^Throwable err)))))
                         (catch Exception _ nil))
                    (log/run-summary! (cond-> {:name (:name rec) :run-id session-id :status status
                                               :executed (:executed tasks) :cached (:cached tasks)
                                               :run-msecs (quot (- (System/nanoTime) t0) 1000000)}
                                        err (assoc :error (str (.getMessage ^Throwable err)))))))]
    (log/run-start! {:name (:name rec) :run-id session-id :workdir workdir
                     :resumed-from (:resume-from run) :cache-mode mode
                     :executor (if (:executor opts) :custom kind)
                     :container-engine engine
                     :profiles (:profiles-applied cfg)
                     ;; where it started and whether `cwl-runner --rerun` can
                     ;; repeat it (it has a recorded command line): for the TUI
                     :cwd (:cwd rec) :rerunnable (boolean (seq (:command-line rec)))})
    (when (and (= kind :slurm) (str/starts-with? workdir "/tmp/"))
      (log/config-warning! {:message (str "the work directory " workdir " is under /tmp: SLURM jobs "
                                          "on other nodes may not see it (use a shared filesystem, --workdir)")}))
    (try
      (let [result (f (cond-> (assoc opts ::run run)
                        (and engine (not (:container-engine opts))) (assoc :container-engine engine)
                        (not (:container-opts opts))
                        (assoc :container-opts
                               (cond-> (get-in cfg [:container :apptainer])
                                   ;; `singularity` = the apptainer engine with that binary
                                 (and (= :singularity (some-> (or (:container-engine opts)
                                                                  (get-in cfg [:container :engine]))
                                                              name keyword))
                                      (not (get-in cfg [:container :apptainer :binary])))
                                 (assoc :binary "singularity")))))
            result (if (and (:outdir opts) (map? result) (contains? result :boundOutputs))
                     (update result :boundOutputs publish-outputs (:outdir opts) workdir)
                     result)]
        (when (map? result)
          (log/run-outputs! {:outputs (if (contains? result :boundOutputs) (:boundOutputs result) result)}))
        (finish! :succeeded nil)
        result)
      (catch Throwable e
        (finish! (if (cancelled-by-user? run e) :cancelled :failed) e)
        (throw e))
      (finally
        (when srv ((requiring-resolve 'fleur.server/stop!) srv))
        (when owned? (ex/shutdown! executor))))))
