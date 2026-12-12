(ns fleur.api
  "Run and explore CWL runs from the REPL.

   `run!` starts a run in the background and returns a **handle** at once:

     (def h (api/run! \"workflows/read-qc/read-qc.cwl\" {:samples [...]}))
     @h                 ; the run's live state (fleur.events), navigable
     (api/status h)     ; :running, :succeeded, :failed or :cancelled
     (api/result h)     ; block for the output object (throws if the run failed)
     (api/cancel! h)    ; cancel it: in-flight tasks are killed
     (tap> (api/live h)) ; a live, navigable view in Portal

   Past runs come back from the history in the work dir, rebuilt from their
   `events.jsonl` (`fleur.events/replay`), and behave the same way:

     (api/runs)                 ; every run in ./work (or $FLEUR_WORKDIR)
     (def old (api/load-run \"brave_curie\"))

   Run states are plain data, with `clojure.datafy` navigation attached
   (Portal, REBL, or `clojure.datafy/nav` by hand): from the run into
   `:steps` (each step shows its sub-steps and tasks) and `:tasks` (each
   task shows its work-dir files: `.command.sh`, `.command.run`, stdout,
   stderr, `out/`), from a file into its contents, and from a task input to
   the task that produced it.

   The timeline: `events` (the recorded events), `state-at` (the state after
   an event or at a time) and `states` (every intermediate state, lazily) let
   a finished or failed run be scrubbed through."
  (:refer-clojure :exclude [run!])
  (:require [clj-yaml.core :as yaml]
            [clojure.core.protocols :as p]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.config :as config]
            [fleur.engine :as engine]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.inputs :as in]
            [fleur.log :as log]
            [fleur.process :as process]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.util UUID]))

;;; ---------------------------------------------------------------------------
;;; Files
;;; ---------------------------------------------------------------------------

(def max-file-chars
  "Navigating into a file shows at most this many characters."
  (* 256 1024))

(declare file-view)

(defn- dir-view
  "A directory as a sorted map of entry name -> path, navigable into each
   entry."
  [^File d]
  (with-meta
    (into (sorted-map)
          (map (fn [^File f] [(str (.getName f) (when (.isDirectory f) "/")) (.getPath f)]))
          (.listFiles d))
    {`p/nav (fn [_ _ v] (file-view v))}))

(defn file-view
  "The contents of the file at `path` (text, at most `max-file-chars`), a
   navigable listing of a directory, or nil when it does not exist."
  [path]
  (let [f (io/file (str/replace-first (str path) #"^file://" ""))]
    (cond
      (.isDirectory f) (dir-view f)
      (.isFile f)
      (with-open [r (io/reader f)]
        (let [buf (char-array max-file-chars)
              n (.read r buf 0 max-file-chars)
              s (if (pos? n) (String. buf 0 n) "")]
          (if (and (= n max-file-chars) (>= (.read r) 0))
            (str s "\n… (truncated at " max-file-chars " characters)")
            s)))
      :else nil)))

(def ^:private task-files
  [[:command.sh :command-sh] [:command.run :command-run] [:command.out :stdout]
   [:command.err :stderr] [:command.log :log] [:task.edn :task] [:outputs.edn :outputs]])

(defn- work-dir-files
  "The files of a task work dir that exist, name -> path."
  [dir]
  (let [m (into (array-map)
                (keep (fn [[k f]]
                        (let [p (str (wd/path dir f))]
                          (when (.exists (io/file p)) [k p]))))
                task-files)
        out (io/file dir "out")]
    (cond-> m (.isDirectory out) (assoc :out (.getPath out)))))

;;; ---------------------------------------------------------------------------
;;; Navigable views
;;; ---------------------------------------------------------------------------

(declare state-view task-view step-view)

(defn- producers
  "Output path -> task work dir, over every task of `state`."
  [state]
  (into {}
        (for [[dir t] (:tasks state)
              o (:outputs t)
              :when (:path o)]
          [(:path o) dir])))

(defn- file-list-view
  "A task's `:inputs`/`:outputs` manifest; navigating into an entry gives the
   task that produced the file (inputs) or else the file's contents."
  [state entries inputs?]
  (with-meta (vec entries)
    {`p/nav (fn [_ _ e]
              (or (when inputs?
                    (when-let [dir (get (producers state) (:path e))]
                      (task-view state dir)))
                  (file-view (:path e))))}))

(defn task-view
  "Task `dir` of `state`: its state entry plus `:files` (the work dir's files
   that exist), navigable into files and into the producers of its inputs."
  [state dir]
  (when-let [t (get-in state [:tasks dir])]
    (let [files (work-dir-files dir)]
      (with-meta
        (cond-> (assoc t :files (with-meta files {`p/nav (fn [_ _ v] (file-view v))}))
          (:inputs t)  (update :inputs #(file-list-view state % true))
          (:outputs t) (update :outputs #(file-list-view state % false)))
        {`p/nav (fn [_ k v]
                  (case k
                    :workdir (file-view v)
                    v))
         ;; which run it belongs to, for `retry!`
         ::run (select-keys (:run state) [:run-id :workdir])}))))

(defn- prefix? [pre path]
  (and (< (count pre) (count path)) (= pre (subvec (vec path) 0 (count pre)))))

(defn- keyed-view
  "A map of key -> entry, navigable into each entry with `f`."
  [m f]
  (with-meta m {`p/nav (fn [_ k _] (f k))}))

(defn step-view
  "Step `k` (its path key) of `state`: its state entry plus `:tasks` (the
   tasks run under it, scatter jobs and sub-workflow steps included) and
   `:steps` (the steps of a sub-workflow it ran)."
  [state k]
  (when-let [s (get-in state [:steps k])]
    (let [path (:path s)
          under? #(or (= path (vec %)) (prefix? path %))
          tasks (into (array-map)
                      (keep (fn [dir] (let [t (get-in state [:tasks dir])]
                                        (when (under? (:path t)) [dir t]))))
                      (:task-order state))
          steps (into (array-map)
                      (keep (fn [sk] (let [c (get-in state [:steps sk])]
                                       (when (prefix? path (:path c)) [sk c]))))
                      (:step-order state))]
      (cond-> (assoc s :tasks (keyed-view tasks #(task-view state %)))
        (seq steps) (assoc :steps (keyed-view steps #(step-view state %)))))))

(defn- run-dir-files [state]
  (let [{:keys [workdir run-id]} (:run state)]
    (when (and workdir run-id)
      (into (array-map)
            (keep (fn [[k f]] (when (.exists ^File f) [k (.getPath ^File f)])))
            [[:run.edn (io/file (hist/run-dir workdir run-id) "run.edn")]
             [:inputs.json (hist/inputs-file workdir run-id)]
             [:events.jsonl (hist/events-file workdir run-id)]]))))

(defn state-view
  "A run `state` (`fleur.events`) with navigation attached: into `:steps`,
   `:tasks`, and the run's own files (`:files`: run.edn, inputs.json,
   events.jsonl)."
  [state]
  (when state
    (with-meta
      (cond-> (-> state
                  (update :steps keyed-view #(step-view state %))
                  (update :tasks keyed-view #(task-view state %)))
        (run-dir-files state)
        (assoc :files (with-meta (run-dir-files state) {`p/nav (fn [_ _ v] (file-view v))})))
      {`p/nav (fn [_ _ v] v)})))

;;; ---------------------------------------------------------------------------
;;; Handles
;;; ---------------------------------------------------------------------------

(defn- status-of [state] (get-in state [:run :status]))

(deftype RunHandle [run-id workdir state result engine-run cancel-requested spec]
  clojure.lang.IDeref
  (deref [_] (state-view @state))

  clojure.lang.IPending
  (isRealized [_] (realized? result))

  ;; fields are read through ILookup (`(:state h)`), not type-hinted field
  ;; access, so handles survive a REPL reload of this namespace
  clojure.lang.ILookup
  (valAt [this k] (.valAt this k nil))
  (valAt [_ k not-found]
    (case k
      :run-id run-id :workdir workdir :state state :result result
      :engine-run engine-run :cancel-requested cancel-requested
      ;; how it was started: {:doc :inputs :opts}, for `rerun!`
      :spec spec
      not-found))

  p/Datafiable
  (datafy [_] (state-view @state)))

(defmethod print-method RunHandle [h ^java.io.Writer w]
  (let [st @(:state h)
        c (:counts st)]
    (.write w (str "#fleur/run[" (or (get-in st [:run :name]) (:run-id h)) " "
                   (name (or (status-of st) :starting))
                   " " (:tasks-executed c 0) " executed, " (:tasks-cached c 0) " cached"
                   (when (pos? (:tasks-failed c 0)) (str ", " (:tasks-failed c) " failed"))
                   "]"))))

(defn handle?
  [x]
  (= "fleur.api.RunHandle" (some-> x class .getName)))

(defn run-id
  "The run (session) id of a handle."
  [h]
  (:run-id h))

(defn state
  "The raw live state of a handle (no navigation metadata)."
  [h]
  @(:state h))

(defn status
  "`:starting`, `:running`, `:succeeded`, `:failed` or `:cancelled`."
  [h]
  (or (status-of @(:state h)) :starting))

(defn done?
  "Has the run finished (whatever the outcome)?"
  [h]
  (realized? (:result h)))

(defn result
  "Wait for the run and return its output object; throws the run's error if
   it failed or was cancelled. With `timeout-ms`, returns `timeout-val` (nil)
   if the run has not finished by then."
  ([h]
   (let [r @(:result h)]
     (if (:error r) (throw (:error r)) (:value r))))
  ([h timeout-ms] (result h timeout-ms nil))
  ([h timeout-ms timeout-val]
   (let [r (deref (:result h) timeout-ms ::timeout)]
     (cond (= r ::timeout) timeout-val
           (:error r) (throw (:error r))
           :else (:value r)))))

(defn error
  "The exception a finished run failed with, or nil."
  [h]
  (when (realized? (:result h)) (:error @(:result h))))

(defn cancel!
  "Cancel a running run: start nothing new, kill its in-flight tasks; it ends
   with status `:cancelled`. A run that has not started yet is cancelled as
   soon as it does. Returns the handle."
  [h]
  (reset! (:cancel-requested h) true)
  (when-let [run (deref (:engine-run h) 0 nil)]
    (engine/cancel-run! run))
  h)

(defn live
  "An atom holding the handle's navigable state view, kept in sync with the
   run (Portal watches atoms: `(tap> (api/live h))` shows the run as it goes).
   A finished run's view is simply its final state."
  [h]
  (let [src (:state h)
        a (atom (state-view @src))]
    (when-not (realized? (:result h))
      (let [k (keyword "fleur.api" (str "live-" (UUID/randomUUID)))]
        (add-watch src k (fn [_ _ _ new]
                           (reset! a (state-view new))
                           (when (#{:succeeded :failed :cancelled} (status-of new))
                             (remove-watch src k))))))
    a))

;;; ---------------------------------------------------------------------------
;;; Starting runs
;;; ---------------------------------------------------------------------------

(defn default-workdir
  "`$FLEUR_WORKDIR`, else `./work` (as the CLI), so runs land in a history
   that `runs` and `load-run` find."
  []
  (.getAbsolutePath (io/file (or (not-empty (System/getenv "FLEUR_WORKDIR"))
                                 wd/default-cli-workdir))))

(defn- load-inputs
  "The input object for the loaded `doc` and its job basedir: `inputs` given
   as a map, a JSON/YAML job file path (its paths relative to the file), or a
   vector of CLI input flags (`[\"--samples\" \"sheet.csv\"]`, see
   `fleur.inputs`; paths relative to the cwd)."
  [doc inputs]
  (cond
    (nil? inputs) [{} nil]
    (map? inputs) [inputs nil]
    (sequential? inputs)
    (let [{:keys [job fleur-args]} (in/build-job doc {} {:args (mapv str inputs)})]
      (when (seq fleur-args)
        (throw (ex-info (str "not input flags: " (str/join " " fleur-args)) {:args fleur-args})))
      [job (System/getProperty "user.dir")])
    :else
    (let [f (io/file (str inputs))
          job (yaml/parse-string (slurp f))]
      (when-not (or (nil? job) (map? job))
        (throw (ex-info (str inputs " is not a job file (a JSON/YAML object); for a samplesheet pass input flags, e.g. [\"--samples\" \"" inputs "\"]")
                        {:inputs inputs})))
      [(or job {}) (.getAbsolutePath (.getParentFile (.getAbsoluteFile f)))])))

(defn- run-config
  "The run config: `:config` as given, else loaded like the CLI (implicit
   files unless `:no-config`, then `:config-files` and `:profiles`)."
  [opts]
  (or (:config opts)
      (config/load-config {:files (:config-files opts)
                           :profiles (:profiles opts)
                           :implicit? (not (:no-config opts))})))

(defonce ^:private handles
  ;; run id -> handle of the runs started in this JVM, so `retry!` on a task
  ;; view finds the live handle (with its in-memory doc and options)
  (atom {}))

(defn run!
  "Start running `doc` against `inputs` in the background; returns a handle
   (see the namespace doc) at once.

   `doc` is a CWL file path (preprocessed with `fleur.process/load-document`)
   or an already-loaded process map. `inputs` is an input object (a map with
   keyword keys) or a JSON/YAML job file path.

   `opts` are the run options of `fleur.process/run` (`:outdir`, `:resume`,
   `:cache`, `:container-engine`, `:executor-kind`, ...) plus:
   - `:workdir`       default `$FLEUR_WORKDIR`, else `./work`;
   - `:config`        a normalized run config; otherwise one is loaded as the
                      CLI does, from the implicit files (unless `:no-config`),
                      `:config-files` and `:profiles`;
   - `:backend`       the preprocessing backend for a file `doc`."
  ([doc] (run! doc {} {}))
  ([doc inputs] (run! doc inputs {}))
  ([doc inputs opts]
   (let [workdir (.getAbsolutePath (io/file (or (:workdir opts) (default-workdir))))
         id (str (UUID/randomUUID))
         st (atom (events/initial-state))
         result (promise)
         engine-run (promise)
         cancel-requested (atom false)
         h (RunHandle. id workdir st result engine-run cancel-requested
                       {:doc doc :inputs inputs :opts (assoc opts :workdir workdir)})
         _ (swap! handles assoc id h)
         on-start (fn [run]
                    (deliver engine-run run)
                    (when @cancel-requested (engine/cancel-run! run)))]
     (future
       (try
         (let [file? (not (map? doc))
               doc-base (when file? (.getAbsolutePath (.getParentFile (.getAbsoluteFile (io/file (str doc))))))
               cfg (run-config opts)
               ropts (cond-> (merge {::engine/control-socket? true}
                                    (dissoc opts :config-files :profiles :no-config)
                                    {:workdir workdir :session-id id :config cfg
                                     :fleur.events/state st
                                     ::engine/on-start on-start})
                       file? (assoc :document (.getAbsolutePath (io/file (str doc))))
                       (and doc-base (not (:basedir opts))) (assoc :basedir doc-base))
               loaded (if file? (process/load-document (str doc) ropts) doc)
               [job job-base] (load-inputs loaded inputs)
               ropts (cond-> ropts
                       (and job-base (not (:job-basedir opts))) (assoc :job-basedir job-base))
               out (process/run-loaded loaded job ropts)]
           (deliver result {:value (if (and (map? out) (contains? out :boundOutputs))
                                     (:boundOutputs out)
                                     out)}))
         (catch Throwable e
           ;; a failure before the run started (loading the document) has no
           ;; run-summary event: record it in the state so `status` says so
           (when-not (status-of @st)
             (swap! st events/apply-event {:t (System/currentTimeMillis) :event "run-summary"
                                           :data {:status :failed :error (str (.getMessage e))}}))
           (deliver engine-run nil)
           (deliver result {:error e}))))
     h)))

;;; ---------------------------------------------------------------------------
;;; Past runs
;;; ---------------------------------------------------------------------------

(defn- finished-handle [workdir run-id state spec]
  (let [result (promise)]
    (deliver result (if (#{:failed :cancelled} (status-of state))
                      {:error (ex-info (str "run " (get-in state [:run :name]) " "
                                            (name (status-of state))
                                            (some->> (get-in state [:run :error]) (str ": ")))
                                       {:fleur/error :run :state (status-of state)})}
                      {:value (get-in state [:run :outputs])}))
    (let [ep (promise)] (deliver ep nil)
         (RunHandle. run-id workdir (atom state) result ep (atom false) spec))))

(defn load-run
  "A handle on a past run in `workdir` (default `default-workdir`), its state
   rebuilt from `events.jsonl`. `ref`: a run name, run id, unique id prefix,
   or nil for the most recent run. A run that is still going (in another
   process) shows the state as of now; load it again to refresh."
  ([] (load-run nil))
  ([ref] (load-run (default-workdir) ref))
  ([workdir ref]
   (let [workdir (.getAbsolutePath (io/file workdir))
         rec (or (hist/find-run workdir ref)
                 (throw (ex-info (str "no run " (if ref (pr-str ref) "") " in " workdir)
                                 {:workdir workdir :ref ref})))
         f (hist/events-file workdir (:run-id rec))
         st (if (.exists f)
              (events/replay f)
              ;; a run from before events were recorded: what run.edn says
              (assoc (events/initial-state) :run (select-keys rec [:run-id :name :status :start :end :error])))]
     (finished-handle workdir (:run-id rec) (update st :run #(merge {:workdir workdir} %))
                      ;; enough to `rerun!` it: the document and the recorded inputs
                      {:doc (when-let [d (:document rec)]
                              (if (.isAbsolute (io/file d)) d (.getPath (io/file (:cwd rec) d))))
                       :inputs (let [f (hist/inputs-file workdir (:run-id rec))]
                                 (when (.exists f) (json/read-str (slurp f) :key-fn keyword)))
                       :opts (cond-> {:workdir workdir}
                               (:cache-mode rec) (assoc :cache (:cache-mode rec)))}))))

(defn runs
  "The runs recorded in `workdir` (default `default-workdir`), newest first:
   one summary per run, navigable into a `load-run` state view."
  ([] (runs (default-workdir)))
  ([workdir]
   (let [workdir (.getAbsolutePath (io/file workdir))]
     (with-meta
       (vec (for [r (reverse (hist/list-runs workdir))]
              (cond-> (select-keys r [:name :run-id :status :start :end :document :resumed-from :tasks :error])
                (:start r) (assoc :start-inst (java.util.Date. (long (:start r)))))))
       {`p/nav (fn [_ _ r] (when (map? r) @(load-run workdir (:run-id r))))}))))

;;; ---------------------------------------------------------------------------
;;; Timeline
;;; ---------------------------------------------------------------------------

(defn events
  "The events recorded so far for a handle (from its `events.jsonl`), in
   order."
  [h]
  (let [f (hist/events-file (:workdir h) (:run-id h))]
    (if (.exists f) (events/read-events f) [])))

(defn states
  "Every intermediate state of a run, one per event (lazy), as plain data."
  [h]
  (rest (reductions events/apply-event (events/initial-state) (events h))))

(defn state-at
  "The run's navigable state after event number `n` (an integer `:seq`), or
   as of a time (a `java.util.Date`/`Instant`): what a live view would have
   shown then."
  [h at]
  (let [evs (events h)
        keep? (cond
                (integer? at) #(<= (:seq %) at)
                (instance? java.util.Date at) #(<= (:t %) (.getTime ^java.util.Date at))
                (instance? java.time.Instant at) #(<= (:t %) (.toEpochMilli ^java.time.Instant at))
                :else (throw (ex-info "state-at: expected an event number or a time" {:at at})))]
    (state-view (events/reduce-events (take-while keep? evs)))))

(defn inputs
  "The input object a run was started with (its recorded `inputs.json`)."
  [h]
  (let [f (hist/inputs-file (:workdir h) (:run-id h))]
    (when (.exists f) (json/read-str (slurp f) :key-fn keyword))))

;;; ---------------------------------------------------------------------------
;;; REPL-driven development: find tasks, rerun, retry
;;; ---------------------------------------------------------------------------

(defn- step-of
  "The step path of a task path, without scatter indices: `\"sample/align\"`."
  [path]
  (str/join "/" (filter string? path)))

(defn tasks
  "The task views of a run (navigable, see `task-view`), in start order; with
   `ref`, those matching it: a step glob as in the config's `steps` (the step
   path `outer/inner`, the innermost step name, the task label such as
   `stats/2`, the task's tag such as `sampleA`, or `step:tag` such as
   `stats:sampleA`; `*` and `?` work)."
  ([h] (tasks h nil))
  ([h ref]
   (let [st (state h)]
     (vec (for [dir (:task-order st)
                :let [t (get-in st [:tasks dir])]
                :when (or (nil? ref) (config/step-matches? [(str ref)] (:label t) (:path t) (:tag t)))]
            (task-view st dir))))))

(defn failed
  "The failed tasks of a run (task views)."
  [h]
  (filterv #(= :failed (:status %)) (tasks h)))

(defn task
  "The one task of a run matching `ref` (see `tasks`); of several attempts at
   the same job, the last. Throws, listing the candidates, when `ref` matches
   several jobs (e.g. a scattered step: use its label, `stats/2`) or none."
  [h ref]
  (let [ts (tasks h ref)
        by-path (vals (reduce (fn [m t] (assoc m (:path t) t)) (array-map) ts))]
    (case (count by-path)
      1 (first by-path)
      0 (throw (ex-info (str "no task matches " (pr-str ref) "; tasks: "
                             (str/join ", " (distinct (map #(log/task-name (:label %) (:tag %)) (tasks h)))))
                        {:ref ref}))
      (throw (ex-info (str (count by-path) " tasks match " (pr-str ref) ": "
                           (str/join ", " (map #(log/task-name (:label %) (:tag %)) by-path)))
                      {:ref ref :labels (mapv :label by-path)})))))

(defn shell-cmd
  "A command that reruns `task` (a task view) by hand, in its work dir:
   `bash <dir>/.command.run` (it cds into `out/`, sets the environment and
   redirections, and writes `.exitcode`). Its outputs in `out/` are
   overwritten; the run's records are not touched."
  [task]
  (str "bash " (wd/shell-quote (wd/path (:workdir task) :command-run))))

(defn- step-overrides
  "`{glob {setting value}}` (keyword or string keys, values as in a config
   file: `{:mem \"32G\" :cpus 8}`) as a normalized config."
  [steps]
  (when (seq steps)
    (config/validate {"steps" (into {} (for [[g m] steps]
                                         [(name g) (into {} (for [[k v] m] [(name k) v]))]))}
                     "step overrides")))

(defn rerun!
  "Run `h`'s run again, resuming from it: the document is read again from
   disk (so edits take effect), the inputs and options are the same, and
   every task whose tool, inputs and settings are unchanged is reused from
   the cache. A failed run continues where it failed. Returns a new handle.

   `overrides`:
   - `:from`    a step glob (or several): run these steps again even if
                unchanged (their downstream steps follow, since their inputs
                change);
   - `:steps`   step settings for this run, `{glob {:mem \"32G\" :cpus 8 ...}}`
                (as the config's `steps`; they win over the config);
   - `:inputs`  a map merged over the recorded inputs (or a job file path /
                input flags vector, used instead);
   - `:doc`     another document (path or loaded map);
   - any other `run!` option."
  ([h] (rerun! h {}))
  ([h {:keys [from steps doc] :as overrides}]
   (let [{base-doc :doc base-inputs :inputs base-opts :opts} (:spec h)
         doc (or doc base-doc
                 (throw (ex-info "rerun!: this run's document is unknown; pass :doc" {:run-id (run-id h)})))
         inputs (let [i (:inputs overrides)]
                  (if (and (map? i) (or (nil? base-inputs) (map? base-inputs)))
                    (merge base-inputs i)
                    (if (contains? overrides :inputs) i base-inputs)))
         opts (merge base-opts
                     (dissoc overrides :from :steps :inputs :doc)
                     {:resume (run-id h)})
         cfg (config/merge-configs (run-config opts) (step-overrides steps))
         from (cond (nil? from) nil (string? from) [from] :else (mapv str from))]
     (run! doc inputs (cond-> (assoc (dissoc opts :config-files :profiles :no-config) :config cfg)
                        from (assoc ::engine/force from))))))

(defn retry!
  "Run `task` (a task view, from `task`/`tasks`/`failed` or navigation) again
   with changed step `settings` (`{:mem \"32G\" :cpus 8 :time \"2h\"}`, as the
   config's `steps`), as part of a `rerun!` of its run: upstream tasks are
   reused, the task's step (every scatter job of it) runs again with the new
   settings, and the rest of the workflow continues. `h` (optional) is the
   task's run; by default the handle it came from in this JVM, else the run
   loaded from the work dir. Returns the new run's handle."
  ([task settings] (retry! nil task settings))
  ([h task settings]
   (let [{:keys [run-id workdir]} (::run (meta task))
         h (or h (get @handles run-id)
               (when (and run-id workdir) (load-run workdir run-id))
               (throw (ex-info "retry!: cannot tell which run this task belongs to; pass the handle"
                               {:task (:label task)})))
         step (step-of (:path task))]
     (rerun! h {:from step :steps {step settings}}))))
