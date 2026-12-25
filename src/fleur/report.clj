(ns fleur.report
  "A run as one shareable HTML file: summary, failures, a timeline of its
   tasks, what each step used against what it asked for, and every task.

   `report-data` boils the recorded events down to plain data; `html` embeds
   it as JSON in the template `resources/fleur/report.html`, whose script
   draws it in the browser. The file needs nothing else: no network, no
   work dir."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.log :as log])
  (:import [java.io File]))

(defn step-key
  "A task or step path without scatter indices, `per_sample/align`."
  [path]
  (str/join "/" (filter string? path)))

(defn- median [xs]
  (when (seq xs)
    (let [v (vec (sort xs)) n (count v) h (quot n 2)]
      (if (odd? n) (v h) (/ (+ (v (dec h)) (v h)) 2.0)))))

(defn- maximum [xs] (when (seq xs) (reduce max xs)))

(defn- compact [m] (into {} (remove (comp nil? val)) m))

(defn- relative
  "`path` without the work dir in front (it is shown once, in the header)."
  [path workdir]
  (if (and path workdir (str/starts-with? path (str workdir "/")))
    (subs path (inc (count workdir)))
    path))

(defn run-start
  "When the tool of task `t` (of a run's state) itself began, as far as known:
   a SLURM job's start is only noticed at the next poll, so the measured wall
   time is used when it says earlier. `end` is when the task ended, or for an
   open one the time it is looked at (may be nil). Nil if it has not begun."
  [t end]
  (let [wall-secs (get-in t [:usage :wall-secs])
        submit (:start t)]
    (when-let [began (or (:running-at t)
                         ;; ended without a recorded start (an older run)
                         (when (and (:end t) (not= :cached (:status t))) submit))]
      (max submit (if (and wall-secs end) (min began (- end (long (* 1000 wall-secs)))) began)))))

(defn- task-record
  "Times are ms since the run started; `:run` is when the tool began."
  [t {:keys [t0 t-end workdir errors]}]
  (let [{:keys [user-secs sys-secs max-rss-kib]} (:usage t)
        {:keys [cores ram time-limit]} (:resources t)
        cached? (= :cached (:status t))
        open? (nil? (:end t))
        submit (:start t)
        end (or (:end t) t-end)
        run (run-start t end)]
    (compact
     {:step (step-key (:path t))
      :label (:label t)
      :tag (:tag t)
      :status (name (:status t))
      :submit (- submit t0)
      :run (when (and run (not cached?)) (- run t0))
      :end (when-not cached? (- (max end (or run submit)) t0))
      :open (when open? true)
      :exit (:exit t)
      :reason (some-> (:reason t) name)
      :attempt (when (< 1 (:attempt t 1)) (:attempt t))
      :cores cores
      :ram ram
      :limit time-limit
      :cpu (when user-secs (+ user-secs (or sys-secs 0)))
      :rss (when max-rss-kib (/ max-rss-kib 1024.0))
      :job (some-> (:job-id t) str)
      :dir (relative (:workdir t) workdir)
      :error (get errors (:workdir t))})))

(defn- ran-secs [t] (when (and (:run t) (:end t)) (/ (- (:end t) (:run t)) 1000.0)))

(defn- step-record
  "What the tasks of one step used and asked for. Only tasks that succeeded in
   this run are measured: a cached one did not run, a failed one may have
   stopped early. Memory counts every attempt, since it is a peak."
  [key status tasks]
  (let [ran (filter #(= "succeeded" (:status %)) tasks)
        secs (keep ran-secs ran)
        cores-used (for [t ran :let [s (ran-secs t)] :when (and (:cpu t) s (pos? s))] (/ (:cpu t) s))]
    (compact
     {:key key
      :status status
      :tasks (count tasks)
      :counts (frequencies (map :status tasks))
      :wait (median (for [t tasks :when (:run t)] (/ (- (:run t) (:submit t)) 1000.0)))
      :median (median secs)
      :max (maximum secs)
      :total (when (seq secs) (reduce + secs))
      :cores-used (median cores-used)
      :cores (maximum (keep :cores tasks))
      :rss (maximum (keep :rss tasks))
      :ram (maximum (keep :ram tasks))})))

(defn- most-at-once
  "The highest number of tasks running at the same moment."
  [tasks]
  (->> tasks
       (filter #(and (:run %) (:end %) (< (:run %) (:end %))))
       (mapcat (fn [t] [[(:run t) 1] [(:end t) -1]]))
       sort                                 ; an end sorts before a start at the same ms
       (reductions (fn [n [_ d]] (+ n d)) 0)
       (reduce max 0)))

(defn- output-files
  "The Files and Directories in an output object, as [name path size]."
  [outputs workdir]
  (letfn [(walk [k v]
            (cond
              (and (map? v) (#{"File" "Directory"} (:class v)))
              (let [p (or (:path v) (:location v))]
                (cons (compact {:output k :path (relative (some-> p (str/replace-first #"^file://" "")) workdir)
                                :size (:size v)})
                      (mapcat #(walk k %) (:secondaryFiles v))))
              (map? v) (mapcat #(walk k %) (vals v))
              (sequential? v) (mapcat #(walk k %) v)))]
    (vec (mapcat (fn [[k v]] (walk (name k) v)) outputs))))

(def max-outputs 500)

(defn report-data
  "The report of the run recorded as `events` (in order), with its history
   record `rec` (`fleur.history/read-run`; may be nil). `live?` says a run
   without an end is still going; otherwise it was stopped."
  [events {:keys [rec live?]}]
  (let [state (events/reduce-events events)
        {:keys [run counts]} state
        workdir (:workdir run)
        t0 (:start run)
        t-end (or (:end run) (:updated state) t0)
        ;; the stderr tail of failed and retried tasks is only in the events
        errors (into {} (for [{:keys [event data]} events
                              :when (and (= "tool-failed" (name event)) (not (str/blank? (:stderr data))))]
                          [(:workdir data) (:stderr data)]))
        ctx {:t0 t0 :t-end t-end :workdir workdir :errors errors}
        tasks (mapv #(task-record (get-in state [:tasks %]) ctx) (:task-order state))
        by-step (group-by :step tasks)
        steps (vec (for [{:keys [key status]} (log/step-rows state)
                         :let [ts (get by-step key)]
                         :when (or (seq ts) (= :skipped status))]
                     (step-record key (name status) ts)))
        ;; a tool run on its own has no step
        steps (if-let [ts (get by-step "")] (into [(step-record "" (name (:status run)) ts)] steps) steps)
        measured (filter #(and (:cpu %) (ran-secs %)) tasks)
        peak (when-let [ts (seq (filter :rss tasks))] (apply max-key :rss ts))
        files (output-files (:outputs run) workdir)]
    (compact
     {:name (:name run)
      :id (:run-id run)
      :title (or (get-in state [:workflows "" :name]) (some-> (:document rec) io/file .getName))
      :status (cond (not= :running (:status run)) (name (:status run))
                    live? "running"
                    :else "stopped")
      :start t0
      :msecs (- t-end t0)
      :error (:error run)
      :executor (some-> (:executor run) name)
      :engine (some-> (:container-engine run) name)
      :workdir workdir
      :cwd (or (:cwd run) (:cwd rec))
      :document (:document rec)
      :command (seq (:command-line rec))
      :profiles (seq (:profiles run))
      :resumed-from (get-in run [:resumed-from :name])
      :counts (select-keys counts [:tasks-executed :tasks-cached :tasks-failed :retries])
      :cpu (when (seq measured) (reduce + (map :cpu measured)))
      :reserved (when (seq measured) (reduce + (map #(* (or (:cores %) 1) (ran-secs %)) measured)))
      :peak (when peak {:rss (:rss peak) :label (:label peak) :tag (:tag peak)})
      :at-once (most-at-once tasks)
      :steps steps
      :tasks tasks
      :warnings (seq (map :message (:warnings state)))
      :outputs (seq (take max-outputs files))
      :n-outputs (count files)})))

(defn html
  "The report page for `data` (`report-data`)."
  [data]
  (let [template (slurp (io/resource "fleur/report.html"))
        ;; inside a <script>, only `<` could end it early
        json (str/replace (json/write-str data :escape-slash false) "<" "\\u003c")]
    ;; str/replace with a string match takes the replacement literally
    (-> template
        (str/replace "{{title}}" (-> (str (:name data) " · Fleur run report")
                                     (str/replace "&" "&amp;") (str/replace "<" "&lt;")))
        (str/replace "{{data}}" json))))

(defn write!
  "Write the report of the run `rec` (from `fleur.history`) in `workdir` to
   `file`. Returns the file's absolute path."
  [workdir rec file]
  (let [id (:run-id rec)
        ev (hist/events-file workdir id)
        _ (when-not (.exists ^File ev)
            (throw (ex-info (str "run " (:name rec) " has no recorded events, so there is nothing to report")
                            {:run-id id})))
        out (.getAbsoluteFile (io/file file))
        page (html (report-data (events/read-events ev)
                                {:rec rec
                                 :live? (.exists (io/file (hist/run-dir workdir id) "control.json"))}))]
    (io/make-parents out)
    (spit out page)
    (.getPath out)))
