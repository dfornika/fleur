(ns fleur.events
  "A run's lifecycle as an event stream, and its live state as a value.

   Every lifecycle event Fleur emits (the `fleur.log` vocabulary:
   `step-start!`, `task-done!`, ...) is also *recorded* into the current
   run's **sink**, bound by `fleur.engine/with-run` in `*sink*` (the engine's
   virtual threads convey it). Recording an event:

   1. stamps it as `{:seq n :t <epoch ms> :event \"step-start\" :data {...}}`;
   2. folds it into the run's **state** atom with the pure `apply-event`;
   3. appends it as one JSON line to `<workdir>/.fleur/runs/<run-id>/events.jsonl`.

   All three happen under one lock, so the file order, the `:seq` numbers and
   the state agree. `apply-event` uses only the event (its `:t`, never the
   clock), so replaying `events.jsonl` (`replay`) rebuilds exactly the state
   the live run had: a finished run can be inspected the same way as a live
   one.

   The state (version `state-version`):

     {:version 1
      :seq     n                       ; last event applied
      :updated <ms>
      :run     {:run-id :name :status (:running|:succeeded|:failed|:cancelled)
                :start :end :msecs :workdir :executor :container-engine
                :cache-mode :resumed-from :profiles :error
                :outputs}                ; the output object, on success
      :counts  {:steps-total :steps-done :tasks-executed :tasks-cached
                :tasks-failed :retries}
      :workflows {\"<path>\" {:path [..] :name :n-steps :steps :start :end :msecs}}
      :steps   {\"<path>\" {:path [..] :name :class :start :end :msecs :n-tasks
                          :status (:running|:done|:skipped|:cancelled)
                          :scatter {:n :done :method}}}
      :step-order [\"<path>\" ...]       ; in start order
      :tasks   {\"<workdir>\" {:workdir :path [..] :label :attempt :hash
                             :cache-key :resources :start :end :msecs :exit
                             :status (:submitted|:queued|:running|:succeeded|
                                      :failed|:retried|:cached|:cancelled)
                             :job-id :queue (:pending|:running) :reason
                             :usage {:wall-secs :user-secs :sys-secs :max-rss-kib}
                             :inputs  [{:param :class :path :size :mtime :checksum}]
                             :outputs [{:param :class :path :size :checksum}]}}
      :task-order [\"<workdir>\" ...]
      :images  {\"<image>\" {:status (:pulling|:ready) :path}}
      :warnings [{:t :kind :message} ...]}  ; the last `max-warnings`

   Paths are task paths: a top-level step `[\"align\"]`, a scatter job's
   process `[\"align\" 2]`, a step of a scattered sub-workflow
   `[\"align\" 2 \"sort\"]`; map keys join them with `/`. A task's `:path`
   is the path of the step (and scatter index) that ran it."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File Writer]))

(def state-version 1)

(def max-warnings 200)

;;; ---------------------------------------------------------------------------
;;; Reducer
;;; ---------------------------------------------------------------------------

(defn initial-state []
  {:version state-version
   :seq 0
   :run {}
   :counts {:steps-total 0 :steps-done 0 :tasks-executed 0 :tasks-cached 0
            :tasks-failed 0 :retries 0}
   :workflows {}
   :steps {}
   :step-order []
   :tasks {}
   :task-order []
   :images {}
   :warnings []})

(defn path-key
  "The map key for a task path: its elements joined with `/` (`\"\"` for the
   top level)."
  [path]
  (cond
    (nil? path) ""
    (string? path) path
    :else (str/join "/" path)))

(defn- kw [x] (when (some? x) (keyword (name x))))

(defn- path-vec [p]
  (cond (nil? p) []
        (string? p) (if (str/blank? p) [] (mapv #(if (re-matches #"\d+" %) (parse-long %) %) (str/split p #"/")))
        :else (vec p)))

(defn- warn [state t kind message]
  (update state :warnings
          (fn [ws] (let [ws (conj (or ws []) {:t t :kind kind :message message})]
                     (if (> (count ws) max-warnings) (vec (take-last max-warnings ws)) ws)))))

(defn- upsert-task [state wd m]
  (if (nil? wd)
    state
    (cond-> (update-in state [:tasks wd] merge m)
      (not (contains? (:tasks state) wd)) (update :task-order conj wd))))

(defn- end-open
  "At the end of a failed run, mark what was still running as cancelled."
  [state]
  (-> state
      (update :steps (fn [steps]
                       (into {} (map (fn [[k s]] [k (cond-> s (= :running (:status s)) (assoc :status :cancelled))]))
                             steps)))
      (update :tasks (fn [tasks]
                       (into {} (map (fn [[k t]] [k (cond-> t (#{:submitted :queued :running} (:status t))
                                                            (assoc :status :cancelled))]))
                             tasks)))))

(defn apply-event
  "Fold one recorded event `{:seq :t :event :data}` into `state`. Pure, and
   accepts events read back from JSON (string values for keywords, string
   event names)."
  [state {n :seq :keys [t event data]}]
  (let [d data
        state (assoc state :seq (or n (inc (:seq state 0))) :updated t)]
    (case (some-> event name)
      "run-start"
      (update state :run merge
              (cond-> {:run-id (:run-id d) :name (:name d) :status :running :start t
                       :workdir (:workdir d) :cache-mode (kw (:cache-mode d))
                       :executor (kw (:executor d)) :container-engine (kw (:container-engine d))}
                (:resumed-from d) (assoc :resumed-from (:resumed-from d))
                (:cwd d) (assoc :cwd (:cwd d))
                (:rerunnable d) (assoc :rerunnable true)
                (seq (:profiles d)) (assoc :profiles (vec (:profiles d)))))

      "run-summary"
      (let [status (kw (:status d))]
        (cond-> (update state :run merge
                        (cond-> {:status status :end t :msecs (:run-msecs d)}
                          (:error d) (assoc :error (:error d))))
          (#{:failed :cancelled} status) end-open))

      "run-outputs"
      (assoc-in state [:run :outputs] (:outputs d))

      "workflow-start"
      (let [k (path-key (:path d))]
        (-> state
            (assoc-in [:workflows k] (cond-> {:path (path-vec (:path d)) :name (:name d)
                                              :n-steps (:n-steps d) :start t}
                                       (:steps d) (assoc :steps (vec (:steps d)))))
            (update-in [:counts :steps-total] + (or (:n-steps d) 0))))

      "workflow-done"
      (update-in state [:workflows (path-key (:path d))] merge {:end t :msecs (:run-msecs d)})

      "step-start"
      (let [k (path-key (:path d))]
        (-> state
            (assoc-in [:steps k] {:path (path-vec (:path d)) :name (:step d) :class (:class d)
                                  :status :running :start t})
            (update :step-order (fn [o] (conj (vec (remove #{k} o)) k)))))

      "step-done"
      (-> state
          (update-in [:steps (path-key (:path d))] merge
                     (cond-> {:status :done :end t :msecs (:run-msecs d)}
                       (:n-tasks d) (assoc :n-tasks (:n-tasks d))))
          (update-in [:counts :steps-done] inc))

      "step-skipped"
      (-> state
          (update-in [:steps (path-key (:path d))] merge {:status :skipped :end t})
          (update-in [:counts :steps-done] inc))

      ("scatter-start" "scatter-progress")
      (let [k (path-key (:path d))]
        (if (get-in state [:steps k])
          (update-in state [:steps k :scatter] merge
                     (cond-> {:n (:n d) :done (:done d 0)}
                       (:method d) (assoc :method (kw (:method d)))))
          state))

      "scatter-done"
      (let [k (path-key (:path d))]
        (if (get-in state [:steps k])
          (update-in state [:steps k :scatter] merge {:n (:n d) :done (:n d) :msecs (:run-msecs d)})
          state))

      "task-start"
      (upsert-task state (:workdir d)
                   (cond-> {:workdir (:workdir d) :path (path-vec (:path d)) :label (:step d)
                            :attempt (or (:attempt d) 0) :hash (:hash d) :cache-key (:cache-key d)
                            :status :submitted :start t}
                     (:tag d) (assoc :tag (:tag d))
                     (:resources d) (assoc :resources (:resources d))
                     (:inputs d) (assoc :inputs (vec (:inputs d)))))

      "task-outputs"
      (upsert-task state (:workdir d) {:outputs (vec (:outputs d))})

      "task-submitted"
      (upsert-task state (:workdir d) {:job-id (:job-id d) :status :queued})

      "task-running"
      ;; a task admitted just as the run failed is reported after the
      ;; run's end; it is cancelled, not running
      (upsert-task state (:workdir d)
                   {:status (if (#{:failed :cancelled} (get-in state [:run :status]))
                              :cancelled
                              :running)
                    :running-at t})

      "task-state"
      (let [q (kw (:state d))]
        (upsert-task state (:workdir d)
                     (cond-> {:queue q}
                       (= q :running) (assoc :status :running
                                             :running-at (or (get-in state [:tasks (:workdir d) :running-at]) t))
                       (= q :pending) (assoc :status :queued))))

      "task-done"
      (let [ok? (if (contains? d :success?) (:success? d) (= 0 (:exit d)))]
        (-> state
            (upsert-task (:workdir d)
                         (cond-> {:status (if ok? :succeeded :failed) :exit (:exit d)
                                  :end t :msecs (:run-msecs d) :queue nil}
                           (:job-id d) (assoc :job-id (:job-id d))
                           (:reason d) (assoc :reason (kw (:reason d)))
                           (:usage d) (assoc :usage (:usage d))))
            ;; executed = ran and succeeded, as the engine counts it (and the
            ;; CLI summary prints); failed attempts count as retries/failures
            (cond-> ok? (update-in [:counts :tasks-executed] inc))))

      "task-cached"
      (-> state
          (upsert-task (:workdir d) (cond-> {:workdir (:workdir d) :path (path-vec (:path d)) :label (:step d)
                                             :cache-key (:cache-key d) :status :cached :start t :end t
                                             :resumed-from (:resumed-from d)}
                                      (seq (:inputs d)) (assoc :inputs (vec (:inputs d)))
                                      (:tag d) (assoc :tag (:tag d))))
          (update-in [:counts :tasks-cached] inc))

      "task-retry"
      (-> state
          (upsert-task (:workdir d) (cond-> {:status :retried}
                                      (:reason d) (assoc :reason (kw (:reason d)))))
          (update-in [:counts :retries] inc))

      "tool-failed"
      (-> state
          (upsert-task (:workdir d) (cond-> {:status :failed :exit (:exit d)}
                                      (:reason d) (assoc :reason (kw (:reason d)))
                                      (:timed-out? d) (assoc :timed-out? true)))
          (update-in [:counts :tasks-failed] inc))

      "image-pull"
      (assoc-in state [:images (str (:image d))] {:status :pulling :start t})

      "image-ready"
      (update-in state [:images (str (:image d))] merge {:status :ready :path (:path d) :end t})

      ("config-warning" "cache-warning" "executor-warning" "remote-warning")
      (warn state t (keyword (str/replace (name event) #"-warning$" "")) (:message d))

      "resources-clamped"
      (warn state t :resources (str (:step d) ": requested " (:requested d) ", clamped to " (:clamped d)))

      ;; command, tool-stderr, ...: in the event log only
      state)))

(defn reduce-events
  "Fold `events` into a fresh state."
  [events]
  (reduce apply-event (initial-state) events))

;;; ---------------------------------------------------------------------------
;;; JSON lines
;;; ---------------------------------------------------------------------------

(defn- json-value [_k v]
  (cond
    (keyword? v) (name v)
    (symbol? v) (str v)
    (instance? File v) (str v)
    (instance? Throwable v) (str (.getMessage ^Throwable v))
    (or (map? v) (sequential? v) (set? v) (string? v) (number? v) (boolean? v) (nil? v)) v
    :else (str v)))

(defn event->json
  "One recorded event as a JSON line (no trailing newline)."
  [ev]
  (json/write-str ev :value-fn json-value :escape-slash false :escape-unicode false))

(defn json->event
  "Parse one JSON line back into an event map (keyword keys)."
  [line]
  (json/read-str line :key-fn keyword))

(defn read-events
  "The events of an `events.jsonl` file, in order. A torn last line (a run
   killed mid-write) is skipped."
  [f]
  (with-open [r (io/reader f)]
    (vec (keep (fn [line]
                 (when-not (str/blank? line)
                   (try (json->event line) (catch Exception _ nil))))
               (line-seq r)))))

(defn replay
  "The state of a run rebuilt from its `events.jsonl`."
  [f]
  (reduce-events (read-events f)))

;;; ---------------------------------------------------------------------------
;;; Sinks
;;; ---------------------------------------------------------------------------

(def ^:dynamic *sink*
  "The current run's event sink (see `sink`), bound by
   `fleur.engine/with-run`; nil outside a run."
  nil)

(defn sink
  "A sink for run `run-id`: a state atom (`state`, or a fresh one) and, when
   `file` is given, an append-only `events.jsonl` writer. Close it with
   `close!`."
  [{:keys [run-id file state]}]
  {:run-id run-id
   :state (or state (atom (initial-state)))
   :seq (atom 0)
   :lock (Object.)
   :listeners (atom {})
   :file (some-> file io/file)
   :writer (when file
             (io/make-parents (io/file file))
             (io/writer (io/file file) :append true :encoding "UTF-8"))})

(defn record!
  "Record event `id` (a keyword; its name is the event name) with `data` into
   `snk` (default `*sink*`): stamp it, fold it into the state, append it to
   the file. A failure to write the file never fails the run. Returns the
   event, or nil without a sink."
  ([id data] (record! *sink* id data))
  ([snk id data]
   (when snk
     (locking (:lock snk)
       (let [ev {:seq (swap! (:seq snk) inc)
                 :t (System/currentTimeMillis)
                 :event (name id)
                 :data (or data {})}]
         (swap! (:state snk) apply-event ev)
         (when-let [^Writer w (:writer snk)]
           (try (.write w (str (event->json ev) "\n"))
                (.flush w)
                (catch Exception _ nil)))
         (doseq [f (vals @(:listeners snk))]
           (try (f ev) (catch Exception _ nil)))
         ev)))))

(defn subscribe!
  "Call `f` with every event recorded into `snk` from now on, after first
   calling it with the already-recorded events whose `:seq` is above `since`
   (read back from the events file), all in order with no gap or
   duplicate. `f` runs under the sink's lock, so it must not block (queue
   the event). Returns the seq of the last event delivered before live ones.
   `k` identifies the subscription for `unsubscribe!`."
  [snk k f since]
  (locking (:lock snk)
    (let [backlog (when-let [file (:file snk)]
                    (when (.exists ^File file)
                      (filter #(> (:seq %) since) (read-events file))))]
      (doseq [ev backlog] (f ev))
      (swap! (:listeners snk) assoc k f)
      @(:seq snk))))

(defn unsubscribe!
  [snk k]
  (swap! (:listeners snk) dissoc k))

(defn close!
  "Close a sink's file writer."
  [snk]
  (when-let [^Writer w (:writer snk)]
    (locking (:lock snk)
      (try (.close w) (catch Exception _ nil)))))

(defn current-state
  "The state of the current run (`*sink*`), or nil outside a run."
  []
  (some-> *sink* :state deref))
