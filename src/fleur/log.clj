(ns fleur.log
  "Run feedback / structured logging for Fleur, built on Telemere.

   Two sinks, configured by `init!`:

   - a **minimal, human-friendly** view on **stderr** (so the CLI's result JSON
     stays clean on stdout), showing workflow/step/scatter lifecycle with
     durations; and
   - an optional **detailed EDN log file** carrying the full structured signals
     (argv, tool stderr, mounts, ...).

   All Telemere calls live here so the rest of the codebase logs through a small,
   stable event vocabulary (`workflow-start!`, `step-done!`, `tool-failed!`, ...).
   Each event carries a concise `:msg` (what the human sees) plus structured
   `:data` (what the file/tools see)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.events :as events]
            [taoensso.telemere :as t]))

;;; ---------------------------------------------------------------------------
;;; Handler setup
;;; ---------------------------------------------------------------------------

(defn- human-output-fn
  "Format a signal as a single minimal line: `[fleur] <msg>`. Each event's :msg
   carries its own leading marker (▶ ✓ – ✗ $ ...). Structured :data is
   intentionally omitted here (it lives in the EDN log file)."
  [signal]
  (str "[fleur] " (force (:msg_ signal)) \newline))

;;; ---------------------------------------------------------------------------
;;; Live progress display (TTY)
;;;
;;; A handler that renders a nextflow-style live view to stderr: finished steps
;;; print permanent lines that scroll up, while a live block at the bottom
;;; tracks the running steps. It keeps no state of its own: it renders the
;;; current run's state (`fleur.events`, the same value the run handle and the
;;; event log expose). `progress-view` and `render-live` are pure (and
;;; unit-tested); the handler is a thin I/O wrapper.
;;; ---------------------------------------------------------------------------

(def ^:private erase-line "\r\u001b[K")   ; CR + clear-to-end-of-line

(def ^:private spinner-frames
  ["⠋" "⠙" "⠹" "⠸" "⠼" "⠴" "⠦" "⠧" "⠇" "⠏"])

(defn progress-view
  "What the live block shows, from a run state (`fleur.events`):
     {:total-steps n :completed k :run-start ms :done? bool
      :running [{:step :scatter {:done :n} :start ms
                 :tags [..]} ...]                             ; in start order
      :jobs    [:pending|:running ...]}                       ; batch jobs (SLURM)
   `:tags` are the tags (`fleur:tag`) of the step's tasks still in flight
   (also those of nested sub-workflow steps), in task start order.
   Nested sub-workflows add their steps to the totals; the run is done when
   the outermost workflow (path \"\") has finished, or the run has."
  [state]
  (let [steps (:steps state)
        active (for [wd (:task-order state)
                     :let [t (get-in state [:tasks wd])]
                     :when (and (:tag t) (#{:submitted :queued :running} (:status t)))]
                 t)
        tags-of (fn [path]
                  (let [n (count path)]
                    ;; step paths come from strings ("align/0/bwa"):
                    ;; compare scatter indices as strings
                    (vec (distinct (for [t active
                                         :let [tp (mapv str (:path t))]
                                         :when (and (>= (count tp) n) (= path (subvec tp 0 n)))]
                                     (:tag t))))))]
    {:total-steps (let [n (get-in state [:counts :steps-total])] (when (pos? (or n 0)) n))
     :completed (get-in state [:counts :steps-done] 0)
     :run-start (or (get-in state [:workflows "" :start]) (get-in state [:run :start]) 0)
     :done? (boolean (or (get-in state [:workflows "" :end])
                         (#{:succeeded :failed :cancelled} (get-in state [:run :status]))))
     :running (vec (for [k (:step-order state)
                         :let [s (get steps k)]
                         :when (= :running (:status s))]
                     (let [tags (tags-of (mapv str (:path s)))]
                       (cond-> {:step (:name s) :scatter (some-> (:scatter s) (select-keys [:done :n]))
                                :start (:start s)}
                         (seq tags) (assoc :tags tags)))))
     :jobs (vec (keep :queue (vals (:tasks state))))}))

(defn- fmt-elapsed [ms]
  (let [s (quot ms 1000)] (format "%d:%02d" (quot s 60) (mod s 60))))

(def ^:private max-live-steps
  "At most this many running steps get their own live line."
  8)

(def ^:private max-live-tags
  "At most this many in-flight task tags are named on a step's live line."
  3)

(defn- tag-list
  "`a, b, c +2`: the first `max-live-tags` tags (each at most 24 chars), then
   how many more; nil when there are none."
  [tags]
  (when (seq tags)
    (let [cut #(if (> (count %) 24) (str (subs % 0 23) "…") %)
          shown (map cut (take max-live-tags tags))
          more (- (count tags) (count shown))]
      (str (str/join ", " shown) (when (pos? more) (str " +" more))))))

(defn render-live
  "Render the live block for run state `state` (`fleur.events`) at `now`
   (epoch millis), or nil when no step is running. One running step renders
   as a single line (`spinner  step  [tasks k/n]  [tags]  i/N steps  elapsed`,
   tags being those of its in-flight tasks: `sampleA, sampleC +2`);
   several render as a summary line followed by one line per running step (in
   start order, capped, with a `… n more` line). Returns a string with no
   trailing newline."
  [state now]
  (let [{:keys [total-steps completed run-start running jobs]} (progress-view state)
        elapsed (max 0 (- now (or run-start 0)))
        frame   (nth spinner-frames (mod (quot elapsed 80) (count spinner-frames)))
        total   total-steps
        done    completed
        tasks   (fn [scatter] (str "tasks " (:done scatter) "/" (:n scatter)))
        ;; batch-scheduler jobs (SLURM): how many wait in the queue / run
        queue   (when (seq jobs)
                  (let [f (frequencies jobs)]
                    (str "jobs: " (get f :pending 0) " pending · " (get f :running 0) " running")))]
    (case (count running)
      0 nil
      1 (let [{:keys [step scatter tags]} (first running)
              idx (if total (min total (inc done)) (inc done))
              parts (cond-> [frame (str step)]
                      scatter (conj (tasks scatter))
                      (seq tags) (conj (tag-list tags))
                      true    (conj (str idx (when total (str "/" total)) " steps"))
                      queue   (conj queue)
                      true    (conj (fmt-elapsed elapsed)))]
          (str "[fleur] " (str/join "   " parts)))
      (let [shown (take max-live-steps running)
            more  (- (count running) (count shown))
            head  (str "[fleur] " (str/join "   " (cond-> [frame
                                                              (str done (when total (str "/" total)) " steps done")
                                                              (str (count running) " running")]
                                                       queue (conj queue)
                                                       true  (conj (fmt-elapsed elapsed)))))
            line  (fn [{:keys [step scatter start tags]}]
                    (str "[fleur]     ▸ "
                         (str/join "   " (cond-> [(str step)]
                                             scatter (conj (tasks scatter))
                                             (seq tags) (conj (tag-list tags))
                                             true    (conj (fmt-elapsed (max 0 (- now (or start now)))))))))]
        (str/join "\n" (cond-> (into [head] (map line shown))
                         (pos? more) (conj (str "[fleur]     … " more " more"))))))))

(defn- erase-lines
  "Escape sequence erasing a live block of `n` lines, with the cursor on its
   last line; leaves the cursor at the start of the block's first line."
  [n]
  (apply str erase-line (repeat (dec n) "\u001b[1A\u001b[K")))

(def ^:private permanent-ids
  "Event ids that print a permanent (scrollback) line in progress mode; other
   events only update the live line (or are file-only)."
  #{::workflow-start ::step-done ::step-skipped ::image-pull ::tool-failed
    ::resources-clamped ::workflow-done ::run-start ::run-summary ::task-cached
    ::cache-warning ::config-warning ::task-retry ::executor-warning})

(defn progress-handler
  "A Telemere handler fn that renders live progress to `writer` (stderr) from
   the current run's state (`fleur.events/*sink*`). It must run synchronously
   on the emitting thread (`:async false`): each event is recorded into the
   run's state before its signal is created, and the sink binding is
   thread-local. 0-arity (stop) clears any live block so the cursor ends on a
   clean row."
  [writer]
  (let [lines (atom 0)]
    (fn
      ([]
       (locking lines
         (when (pos? @lines)
           (.write writer (erase-lines @lines))
           (.flush writer)
           (reset! lines 0))))
      ([signal]
       (locking lines
         (let [now  (System/currentTimeMillis)
               perm (when (permanent-ids (:id signal)) (force (:msg_ signal)))
               state (events/current-state)]
           (when (pos? @lines) (.write writer (erase-lines @lines)))
           (when perm (.write writer (str "[fleur] " perm "\n")))
           (let [live (when (and state (not (:done? (progress-view state))))
                        (render-live state now))]
             (if live
               (do (.write writer ^String live)
                   (reset! lines (count (str/split-lines live))))
               (reset! lines 0)))
           (.flush writer)))))))

(defn init!
  "Configure logging sinks. Options:

   - `:log-file`      path for the detailed EDN log (nil = no file sink)
   - `:console-level` min level for the stderr view (default `:info`)
   - `:file-level`    min level for the log file (default `:debug`)
   - `:progress?`     when true, render a live progress display on stderr (a
                      scrolling list of finished steps plus one live status line)
                      instead of the plain per-event line view. The live view
                      needs the :debug scatter events, so the global floor drops
                      to :debug when it's on.

   Replaces Telemere's default stdout handler with a stderr console/progress
   handler and (when `:log-file` is set) an EDN file handler. Idempotent enough
   for CLI use; call once at startup."
  ([] (init! {}))
  ([{:keys [log-file console-level file-level progress?]
     :or   {console-level :info file-level :debug}}]
   ;; The global floor must admit the lowest-level sink; per-handler :min-level
   ;; then gates each sink independently. A file sink or the progress view both
   ;; need :debug, so the floor drops to :debug when either is on.
   (t/set-min-level! (if (or log-file progress?) :debug console-level))
   (t/remove-handler! :default/console)
   ;; Progress view and the plain line view are mutually exclusive on stderr, so
   ;; output never doubles.
   (if progress?
     (t/add-handler! :fleur/progress
                     (progress-handler (io/writer System/err))
                     {:min-level :debug :async false})
     (t/add-handler! :fleur/console
                     (t/handler:console {:stream (io/writer System/err)
                                         :output-fn human-output-fn})
                     {:min-level console-level}))
   (when log-file
     (let [f (io/file log-file)]
       (io/make-parents f)                ; create the parent dir if it's missing
       (t/add-handler! :fleur/file
                       (t/handler:console {:stream (io/writer f :append true)
                                           :output-fn (t/pr-signal-fn {:pr-fn :edn})})
                       {:min-level file-level})))
   nil))

(defn shutdown!
  "Flush and stop all handlers. Call before the process exits so async/buffered
   output reaches stderr and the log file."
  []
  (t/stop-handlers!))

;;; ---------------------------------------------------------------------------
;;; Timing
;;; ---------------------------------------------------------------------------

(defn now-nanos [] (System/nanoTime))

(defn msecs-since
  "Elapsed milliseconds since a `now-nanos` reading, rounded to the ms."
  [start-nanos]
  (Math/round (/ (double (- (System/nanoTime) start-nanos)) 1e6)))

(defn- fmt-dur
  "Human duration: `820ms` or `3.2s`."
  [msecs]
  (if (< msecs 1000)
    (str msecs "ms")
    (format "%.1fs" (/ (double msecs) 1000.0))))

;;; ---------------------------------------------------------------------------
;;; Event vocabulary
;;; ---------------------------------------------------------------------------

(defn workflow-start! [{:keys [name n-steps] :as data}]
  (events/record! ::workflow-start data)
  (t/event! ::workflow-start
            {:level :info :data data
             :msg (str "workflow " (or name "?") " · " n-steps " steps")}))

(defn workflow-done! [{:keys [name run-msecs] :as data}]
  (events/record! ::workflow-done data)
  (t/event! ::workflow-done
            {:level :info :data data
             :msg (str "workflow " (or name "?") " done (" (fmt-dur run-msecs) ")")}))

(defn step-start! [{:keys [step class] :as data}]
  (events/record! ::step-start data)
  (t/event! ::step-start
            {:level :info :data data
             :msg (str "▶ " step (when class (str " (" class ")")))}))

(defn step-done! [{:keys [step run-msecs n-tasks] :as data}]
  (events/record! ::step-done data)
  (t/event! ::step-done
            {:level :info :data data
             :msg (str "✓ " step
                       (when n-tasks (str " · " n-tasks " task" (when (not= 1 n-tasks) "s")))
                       " (" (fmt-dur run-msecs) ")")}))

(defn step-skipped! [{:keys [step] :as data}]
  (events/record! ::step-skipped data)
  (t/event! ::step-skipped
            {:level :info :data data
             :msg (str "– " step " (skipped: when=false)")}))

(defn scatter-start! [{:keys [step n method] :as data}]
  (events/record! ::scatter-start data)
  (t/event! ::scatter-start
            {:level :debug :data data
             :msg (str "scatter " step ": " n " task" (when (not= 1 n) "s")
                       (when method (str " (" (clojure.core/name method) ")")))}))

(defn scatter-progress! [{:keys [step done n] :as data}]
  (events/record! ::scatter-progress data)
  (t/event! ::scatter-progress
            {:level :debug :data data
             :msg (str "scatter " step ": " done "/" n)}))

(defn scatter-done! [{:keys [step n run-msecs] :as data}]
  (events/record! ::scatter-done data)
  (t/event! ::scatter-done
            {:level :debug :data data
             :msg (str "scatter " step " done: " n " task" (when (not= 1 n) "s")
                       " (" (fmt-dur run-msecs) ")")}))

(defn command! [{:keys [step argv] :as data}]
  (events/record! ::command data)
  (t/event! ::command
            {:level :debug :data data
             :msg (str "$ " (str/join " " argv))}))

(defn task-name
  "A task's display name: its label (step path + scatter index), followed by
   its tag in parentheses when it has one, e.g. `align/2 (sampleC)`."
  [step tag]
  (if (str/blank? tag) (str step) (str step " (" tag ")")))

(defn tool-stderr! [{:keys [step tag stderr] :as data}]
  (events/record! ::tool-stderr data)
  (t/event! ::tool-stderr
            {:level :debug :data data
             :msg (str "stderr[" (task-name step tag) "]: " (first (str/split-lines (str/trim stderr))))}))

(defn tool-failed! [{:keys [step tag exit workdir timed-out?] :as data}]
  (events/record! ::tool-failed data)
  (t/event! ::tool-failed
            {:level :error :data data
             :msg (str "✗ " (task-name step tag) (if timed-out? " timed out" (str " exited " exit))
                       (when workdir (str " (work dir: " workdir ")")))}))

(defn task-start!
  "A task (one CommandLineTool invocation) was submitted to the executor."
  [{:keys [step tag workdir] :as data}]
  (events/record! ::task-start data)
  (t/event! ::task-start
            {:level :debug :data data
             :msg (str "task " (task-name step tag) " → " workdir)}))

(defn task-done!
  "A task finished (successfully or not); carries its exit code and work dir."
  [{:keys [step tag exit workdir run-msecs] :as data}]
  (events/record! ::task-done data)
  (t/event! ::task-done
            {:level :debug :data data
             :msg (str "task " (task-name step tag) " exit " exit
                       (when run-msecs (str " (" (fmt-dur run-msecs) ")"))
                       " " workdir)}))

(defn task-outputs!
  "A task's outputs were bound: the files it produced (path, size,
   checksum), for provenance. Recorded in the event log; debug on stderr."
  [{:keys [step tag outputs] :as data}]
  (events/record! ::task-outputs data)
  (t/event! ::task-outputs
            {:level :debug :data data
             :msg (str "task " (task-name step tag) " → " (count outputs) " output file(s)")}))

(defn resources-clamped!
  "A task requested more cores/RAM than the executor's whole budget and was
   clamped to it."
  [{:keys [step requested clamped] :as data}]
  (events/record! ::resources-clamped data)
  (t/event! ::resources-clamped
            {:level :warn :data data
             :msg (str "! " step " requests " (:cores requested) " cores / "
                       (:ram requested) " MiB; clamped to " (:cores clamped)
                       " cores / " (:ram clamped) " MiB (the executor budget)")}))

(defn image-pull! [{:keys [image] :as data}]
  (events/record! ::image-pull data)
  (t/event! ::image-pull
            {:level :info :data data
             :msg (str "pulling image " image)}))

;;; Runs, caching and --resume

(defn run-start!
  "A top-level run started: its generated name, run (session) id and, when
   resuming, the run it resumes."
  [{:keys [name run-id resumed-from cache-mode executor container-engine profiles] :as data}]
  (events/record! ::run-start data)
  (t/event! ::run-start
            {:level :info :data data
             :msg (str "run " name " (session " run-id ")"
                       (when executor (str " · executor " (clojure.core/name executor)))
                       (str " · containers " (clojure.core/name (or container-engine :docker)))
                       (when (seq profiles) (str " · profile " (str/join "," profiles)))
                       (when resumed-from (str " · resuming " (:name resumed-from)))
                       (when (= :deep cache-mode) " · cache=deep"))}))

(defn config-warning!
  "Something about the run configuration the user should know."
  [{:keys [message] :as data}]
  (events/record! ::config-warning data)
  (t/event! ::config-warning
            {:level :warn :data data
             :msg (str "! " message)}))

;;; Retries, batch-scheduler jobs, container images

(defn- fmt-res [{:keys [cores ram time-limit]}]
  (str/join ", " (cond-> []
                   cores (conj (str cores " cpus"))
                   ram (conj (str ram " MiB"))
                   time-limit (conj (str (long time-limit) "s")))))

(defn task-retry!
  "A failed task is retried (attempt `attempt` of `max-attempts`), possibly
   with escalated resources."
  [{:keys [step tag attempt max-attempts reason exit resources] :as data}]
  (events/record! ::task-retry data)
  (t/event! ::task-retry
            {:level :warn :data data
             :msg (str "↻ " (task-name step tag) " failed ("
                       (if reason (clojure.core/name reason) (str "exit " exit))
                       "); retrying, attempt " attempt "/" max-attempts
                       (when resources (str " with " (fmt-res resources))))}))

(defn task-submitted!
  "A task was submitted to a batch scheduler as job `job-id`."
  [{:keys [step job-id workdir] :as data}]
  (events/record! ::task-submitted data)
  (t/event! ::task-submitted
            {:level :debug :data data
             :msg (str "job " job-id " ← " step " (" workdir ")")}))

(defn task-running!
  "A task left the executor's queue and started running (the local executor,
   once its cores/RAM are admitted; batch executors use `task-state!`)."
  [{:keys [step tag] :as data}]
  (events/record! ::task-running data)
  (t/event! ::task-running
            {:level :debug :data data
             :msg (str "task " (task-name step tag) " running")}))

(defn task-state!
  "A batch job changed queue state (`:pending`, `:running`)."
  [{:keys [step job-id state] :as data}]
  (events/record! ::task-state data)
  (t/event! ::task-state
            {:level :debug :data data
             :msg (str "job " job-id " " step " " (clojure.core/name state))}))

(defn executor-warning!
  "A transient executor problem (e.g. a failed squeue poll or sbatch retry)."
  [{:keys [message] :as data}]
  (events/record! ::executor-warning data)
  (t/event! ::executor-warning
            {:level :warn :data data
             :msg (str "! " message)}))

(defn image-ready!
  "A container image is available (e.g. an Apptainer SIF in the cache)."
  [{:keys [image path] :as data}]
  (events/record! ::image-ready data)
  (t/event! ::image-ready
            {:level :debug :data data
             :msg (str "image " image " → " path)}))

(defn task-cached!
  "A task was not executed: an identical earlier task's outputs were reused."
  [{:keys [step tag workdir] :as data}]
  (events/record! ::task-cached data)
  (t/event! ::task-cached
            {:level :info :data data
             :msg (str "↺ " (task-name step tag) " (cached)")}))

(defn cache-warning!
  "Something about caching/resume the user should know (no previous run, a
   recording failure, mismatched cache modes)."
  [{:keys [message] :as data}]
  (events/record! ::cache-warning data)
  (t/event! ::cache-warning
            {:level :warn :data data
             :msg (str "! " message)}))

(defn run-outputs!
  "A top-level run succeeded with this output object (after publishing):
   recorded in the event log so a past run's result can be recovered."
  [data]
  (events/record! ::run-outputs data)
  (t/event! ::run-outputs {:level :debug :data data :msg "run outputs"}))

(defn run-summary!
  "A top-level run finished: status and how many tasks were executed vs reused
   from the cache."
  [{:keys [name status executed cached run-msecs] :as data}]
  (events/record! ::run-summary data)
  (t/event! ::run-summary
            {:level (case status :failed :error :cancelled :warn :info) :data data
             :msg (str "run " name " " (clojure.core/name status) " · "
                       executed " task" (when (not= 1 executed) "s") " executed, "
                       cached " cached"
                       (when run-msecs (str " (" (fmt-dur run-msecs) ")")))}))

;; Fleur is quiet by default: drop Telemere's built-in stdout handler as soon as
;; this namespace loads, so merely requiring Fleur never prints to stdout (which
;; carries the CLI's result JSON) or pollutes test output. Signals are still
;; *created* (so `with-signals` capture works in tests); enable real sinks
;; explicitly via `init!`.
(defonce ^:private _quiet-by-default
  (do (t/remove-handler! :default/console) nil))
