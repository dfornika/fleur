(ns fleur.trace
  "A run as a tab-separated table with one row per task, in the format of
   Nextflow's trace file, so that scripts written for those can read it.

   The columns start with Nextflow's default ones, in its order, followed by
   others of its optional fields; names and value formats are Nextflow's. What
   Fleur does not measure or know is `-`, as it is there."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.log :as log]
            [fleur.report :as report]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.time Instant ZoneId]
           [java.time.format DateTimeFormatter]
           [java.util Locale]))

(def columns
  "The columns, in order: Nextflow's defaults (up to `wchar`), then more."
  ["task_id" "hash" "native_id" "name" "status" "exit" "submit" "duration" "realtime"
   "%cpu" "peak_rss" "peak_vmem" "rchar" "wchar"
   "process" "tag" "attempt" "cpus" "memory" "time" "start" "complete" "workdir"])

;;; ---------------------------------------------------------------------------
;;; Values
;;; ---------------------------------------------------------------------------

(defn- decimal
  "`x` with one decimal, without a trailing `.0`."
  [x]
  (str/replace (String/format Locale/ROOT "%.1f" (object-array [(double x)])) #"\.0$" ""))

(defn format-duration
  "`ms` as Nextflow writes a duration: `350ms`, `5.2s`, `1h 2m 3s`."
  [ms]
  (let [ms (long ms)]
    (cond
      (< ms 1000) (str ms "ms")
      (< ms 60000) (str (decimal (/ ms 1000.0)) "s")
      :else (let [s (Math/round (/ ms 1000.0))
                  parts [[(quot s 86400) "d"] [(mod (quot s 3600) 24) "h"]
                         [(mod (quot s 60) 60) "m"] [(mod s 60) "s"]]]
              (str/join " " (for [[n unit] parts :when (pos? n)] (str n unit)))))))

(defn format-bytes
  "`n` bytes as Nextflow writes a memory size: `29.8 MB` (1 MB = 1024 KB)."
  [n]
  (loop [x (double n), [unit & more] ["B" "KB" "MB" "GB" "TB" "PB"]]
    (if (and more (>= x 1024))
      (recur (/ x 1024) more)
      (str (decimal x) (when (pos? x) (str " " unit))))))

(def ^:private ^DateTimeFormatter timestamp (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss.SSS"))

(defn- format-time [ms]
  (.format timestamp (.atZone (Instant/ofEpochMilli ms) (ZoneId/systemDefault))))

(def ^:private formats
  "How the columns that are not plain text are written; with `raw?` they are
   the bare number (ms, bytes, ms since the epoch, percent)."
  (merge (zipmap ["duration" "realtime" "time"] (repeat format-duration))
         (zipmap ["peak_rss" "memory"] (repeat format-bytes))
         (zipmap ["submit" "start" "complete"] (repeat format-time))
         {"%cpu" #(str % "%")}))

(defn- cell [raw? column v]
  (let [s (cond (nil? v) ""
                raw? (str v)
                :else ((get formats column str) v))]
    ;; a tag may hold anything, but a row is one line of tab-separated cells
    (if (str/blank? s) "-" (str/replace s #"[\t\r\n]+" " "))))

;;; ---------------------------------------------------------------------------
;;; Rows
;;; ---------------------------------------------------------------------------

(defn- status [t live?]
  (case (:status t)
    :succeeded "COMPLETED"
    (:failed :retried) "FAILED"
    :cached "CACHED"
    :cancelled "ABORTED"
    ;; without an end: still going, or the run was killed
    (cond (not live?) "ABORTED"
          (= :running (:status t)) "RUNNING"
          :else "SUBMITTED")))

(defn- short-hash
  "`ab/cdef12`: where the task's directory is, abbreviated. (From its path,
   as a reused task has no recorded hash.)"
  [workdir]
  (when workdir
    (let [f (io/file workdir) d (.getName f)]
      (str (some-> (.getParentFile f) .getName) "/" (subs d 0 (min 6 (count d)))))))

(defn- row
  "Task `t` of a run's state as {column value}; times in ms, sizes in bytes.
   A reused task did not run now, so it has no times of its own, but what it
   used when it did run is still in its work dir (Nextflow reports that too)."
  [id t live?]
  (let [cached? (= :cached (:status t))
        {:keys [wall-secs user-secs sys-secs max-rss-kib]}
        (if cached? (some-> (:workdir t) wd/read-usage) (:usage t))
        {:keys [cores ram time-limit]} (:resources t)
        submit (when-not cached? (:start t))
        end (when-not cached? (:end t))
        start (when-not cached? (report/run-start t end))]
    {"task_id" id
     "hash" (short-hash (:workdir t))
     "native_id" (:job-id t)
     "name" (log/task-name (:label t) (:tag t))
     "status" (status t live?)
     "exit" (if cached? 0 (:exit t))
     "submit" submit
     "duration" (when end (- end submit))
     "realtime" (cond wall-secs (Math/round (* 1000.0 wall-secs))
                      (and start end) (- end start))
     "%cpu" (when (and user-secs wall-secs (pos? wall-secs))
              (String/format Locale/ROOT "%.1f"
                             (object-array [(* 100.0 (/ (+ user-secs (or sys-secs 0)) wall-secs))])))
     "peak_rss" (when max-rss-kib (* 1024 max-rss-kib))
     "process" (report/step-key (:path t))
     "tag" (:tag t)
     "attempt" (when-not cached? (max 1 (:attempt t 1)))
     "cpus" cores
     "memory" (when ram (long (* 1024 1024 ram)))
     "time" (when time-limit (long (* 1000 time-limit)))
     "start" start
     "complete" end
     "workdir" (:workdir t)}))

(defn tsv
  "The trace of the run recorded as `events` (in order): a header, then its
   tasks in the order they were submitted. `:raw?` writes plain numbers
   instead of `1m 30s` and `29.8 MB`. `:live?` says that a run without an end
   is still going; otherwise it was stopped."
  [events {:keys [raw? live?]}]
  (let [state (events/reduce-events events)
        rows (map-indexed (fn [i dir] (row (inc i) (get-in state [:tasks dir]) live?)) (:task-order state))]
    (apply str (str/join "\t" columns) "\n"
           (for [r rows]
             (str (str/join "\t" (map #(cell raw? % (get r %)) columns)) "\n")))))

(defn run-tsv
  "The trace (`tsv`) of the run `rec` (from `fleur.history`) in `workdir`."
  [workdir rec {:keys [raw?]}]
  (let [id (:run-id rec)
        ev (hist/events-file workdir id)]
    (when-not (.exists ^File ev)
      (throw (ex-info (str "run " (:name rec) " has no recorded events, so there is nothing to trace")
                      {:run-id id})))
    (tsv (events/read-events ev)
         {:raw? raw? :live? (.exists (io/file (hist/run-dir workdir id) "control.json"))})))

(defn write!
  "Write the trace of the run `rec` to `file`; returns its absolute path."
  [workdir rec file opts]
  (let [out (.getAbsoluteFile (io/file file))
        text (run-tsv workdir rec opts)]
    (io/make-parents out)
    (spit out text)
    (.getPath out)))
