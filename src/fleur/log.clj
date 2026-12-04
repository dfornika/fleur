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
;;; A stateful handler that renders a nextflow-style live view to stderr:
;;; finished steps print permanent lines that scroll up, while a single live
;;; line at the bottom tracks the in-progress step. The state model and line
;;; rendering are pure (and unit-tested); the handler is a thin I/O wrapper.
;;; ---------------------------------------------------------------------------

(def ^:private erase-line "\r[K")   ; CR + clear-to-end-of-line

(def ^:private spinner-frames
  ["⠋" "⠙" "⠹" "⠸" "⠼" "⠴" "⠦" "⠧" "⠇" "⠏"])

(defn- step-key
  "The key identifying one running step in the progress state: the event's
   unique `:path` (distinguishes concurrent steps of the same name, e.g. inside
   a scattered sub-workflow), falling back to its `:step` name."
  [d]
  (or (:path d) (:step d)))

(defn update-progress
  "Fold one signal into the progress state. Pure. `now` is epoch millis.
   State:
     {:total-steps n :completed k :run-start ms :depth d :done? bool
      :running {key {:step :class :scatter {:done :n} :start ms}}
      :order   [key ...]                  ; running steps, in start order
      :jobs    {workdir :pending|:running}} ; batch-scheduler jobs (SLURM)
   Several steps may run at once (dataflow scheduling). Nested sub-workflows add
   their steps to `:total-steps`; the run is done when the outermost workflow
   finishes."
  [state signal now]
  (let [d (:data signal)
        k (step-key d)
        drop-step (fn [s] (-> s
                              (update :running dissoc k)
                              (update :order (fn [o] (vec (remove #{k} o))))))]
    (case (:id signal)
      ::workflow-start   (if (pos? (:depth state 0))
                           (-> state
                               (update :total-steps (fnil + 0) (or (:n-steps d) 0))
                               (update :depth inc))
                           (assoc state :total-steps (:n-steps d) :completed 0
                                  :running {} :order [] :run-start now
                                  :depth 1 :done? false))
      ::step-start       (-> state
                             (assoc-in [:running k] {:step (:step d) :class (:class d)
                                                     :scatter nil :start now})
                             (update :order (fn [o] (conj (vec (remove #{k} o)) k))))
      (::scatter-start
       ::scatter-progress) (if (get-in state [:running k])
                             (assoc-in state [:running k :scatter]
                                       {:done (:done d 0) :n (:n d)})
                             state)
      (::step-done
       ::step-skipped)   (-> state (update :completed (fnil inc 0)) drop-step)
      ::task-state       (assoc-in state [:jobs (:workdir d)] (:state d))
      ::task-done        (update state :jobs dissoc (:workdir d))
      ::workflow-done    (let [depth (dec (:depth state 1))]
                           (if (pos? depth)
                             (assoc state :depth depth)
                             (assoc state :depth 0 :done? true :running {} :order [])))
      state)))

(defn- fmt-elapsed [ms]
  (let [s (quot ms 1000)] (format "%d:%02d" (quot s 60) (mod s 60))))

(def ^:private max-live-steps
  "At most this many running steps get their own live line."
  8)

(defn render-live
  "Render the live block for `state` at `now` (epoch millis), or nil when no
   step is running. One running step renders as a single line
   (`spinner  step  [tasks k/n]  i/N steps  elapsed`); several render as a
   summary line followed by one line per running step (in start order, capped,
   with a `… n more` line). Returns a string with no trailing newline."
  [state now]
  (let [elapsed (max 0 (- now (:run-start state 0)))
        frame   (nth spinner-frames (mod (quot elapsed 80) (count spinner-frames)))
        total   (:total-steps state)
        done    (:completed state 0)
        running (keep (:running state) (:order state))
        tasks   (fn [scatter] (str "tasks " (:done scatter) "/" (:n scatter)))
        ;; batch-scheduler jobs (SLURM): how many wait in the queue / run
        jobs    (vals (:jobs state))
        queue   (when (seq jobs)
                  (let [f (frequencies jobs)]
                    (str "jobs: " (get f :pending 0) " pending · " (get f :running 0) " running")))]
    (case (count running)
      0 nil
      1 (let [{:keys [step scatter]} (first running)
              idx (if total (min total (inc done)) (inc done))
              parts (cond-> [frame (str step)]
                      scatter (conj (tasks scatter))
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
            line  (fn [{:keys [step scatter start]}]
                    (str "[fleur]     ▸ "
                         (str/join "   " (cond-> [(str step)]
                                             scatter (conj (tasks scatter))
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
  "A Telemere handler fn that renders live progress to `writer` (stderr).
   0-arity (stop) clears any live block so the cursor ends on a clean row."
  [writer]
  (let [state (atom {:live-lines 0})]
    (fn
      ([]
       (locking state
         (when (pos? (:live-lines @state))
           (.write writer (erase-lines (:live-lines @state)))
           (.flush writer)
           (swap! state assoc :live-lines 0))))
      ([signal]
       (locking state
         (let [now  (System/currentTimeMillis)
               perm (when (permanent-ids (:id signal)) (force (:msg_ signal)))]
           (when (pos? (:live-lines @state)) (.write writer (erase-lines (:live-lines @state))))
           (when perm (.write writer (str "[fleur] " perm "\n")))
           (swap! state update-progress signal now)
           (let [s @state
                 live (when-not (:done? s) (render-live s now))]
             (if live
               (do (.write writer ^String live)
                   (swap! state assoc :live-lines (count (str/split-lines live))))
               (swap! state assoc :live-lines 0)))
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
  (t/event! ::workflow-start
            {:level :info :data data
             :msg (str "workflow " (or name "?") " · " n-steps " steps")}))

(defn workflow-done! [{:keys [name run-msecs] :as data}]
  (t/event! ::workflow-done
            {:level :info :data data
             :msg (str "workflow " (or name "?") " done (" (fmt-dur run-msecs) ")")}))

(defn step-start! [{:keys [step class] :as data}]
  (t/event! ::step-start
            {:level :info :data data
             :msg (str "▶ " step (when class (str " (" class ")")))}))

(defn step-done! [{:keys [step run-msecs n-tasks] :as data}]
  (t/event! ::step-done
            {:level :info :data data
             :msg (str "✓ " step
                       (when n-tasks (str " · " n-tasks " task" (when (not= 1 n-tasks) "s")))
                       " (" (fmt-dur run-msecs) ")")}))

(defn step-skipped! [{:keys [step] :as data}]
  (t/event! ::step-skipped
            {:level :info :data data
             :msg (str "– " step " (skipped: when=false)")}))

(defn scatter-start! [{:keys [step n method] :as data}]
  (t/event! ::scatter-start
            {:level :debug :data data
             :msg (str "scatter " step ": " n " task" (when (not= 1 n) "s")
                       (when method (str " (" (clojure.core/name method) ")")))}))

(defn scatter-progress! [{:keys [step done n] :as data}]
  (t/event! ::scatter-progress
            {:level :debug :data data
             :msg (str "scatter " step ": " done "/" n)}))

(defn scatter-done! [{:keys [step n run-msecs] :as data}]
  (t/event! ::scatter-done
            {:level :debug :data data
             :msg (str "scatter " step " done: " n " task" (when (not= 1 n) "s")
                       " (" (fmt-dur run-msecs) ")")}))

(defn command! [{:keys [step argv] :as data}]
  (t/event! ::command
            {:level :debug :data data
             :msg (str "$ " (str/join " " argv))}))

(defn tool-stderr! [{:keys [step stderr] :as data}]
  (t/event! ::tool-stderr
            {:level :debug :data data
             :msg (str "stderr[" step "]: " (first (str/split-lines (str/trim stderr))))}))

(defn tool-failed! [{:keys [step exit workdir timed-out?] :as data}]
  (t/event! ::tool-failed
            {:level :error :data data
             :msg (str "✗ " step (if timed-out? " timed out" (str " exited " exit))
                       (when workdir (str " (work dir: " workdir ")")))}))

(defn task-start!
  "A task (one CommandLineTool invocation) was submitted to the executor."
  [{:keys [step workdir] :as data}]
  (t/event! ::task-start
            {:level :debug :data data
             :msg (str "task " step " → " workdir)}))

(defn task-done!
  "A task finished (successfully or not); carries its exit code and work dir."
  [{:keys [step exit workdir run-msecs] :as data}]
  (t/event! ::task-done
            {:level :debug :data data
             :msg (str "task " step " exit " exit
                       (when run-msecs (str " (" (fmt-dur run-msecs) ")"))
                       " " workdir)}))

(defn resources-clamped!
  "A task requested more cores/RAM than the executor's whole budget and was
   clamped to it."
  [{:keys [step requested clamped] :as data}]
  (t/event! ::resources-clamped
            {:level :warn :data data
             :msg (str "! " step " requests " (:cores requested) " cores / "
                       (:ram requested) " MiB; clamped to " (:cores clamped)
                       " cores / " (:ram clamped) " MiB (the executor budget)")}))

(defn image-pull! [{:keys [image] :as data}]
  (t/event! ::image-pull
            {:level :info :data data
             :msg (str "pulling image " image)}))

;;; Runs, caching and --resume

(defn run-start!
  "A top-level run started: its generated name, run (session) id and, when
   resuming, the run it resumes."
  [{:keys [name run-id resumed-from cache-mode executor container-engine profiles] :as data}]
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
  [{:keys [step attempt max-attempts reason exit resources] :as data}]
  (t/event! ::task-retry
            {:level :warn :data data
             :msg (str "↻ " step " failed ("
                       (if reason (clojure.core/name reason) (str "exit " exit))
                       "); retrying, attempt " attempt "/" max-attempts
                       (when resources (str " with " (fmt-res resources))))}))

(defn task-submitted!
  "A task was submitted to a batch scheduler as job `job-id`."
  [{:keys [step job-id workdir] :as data}]
  (t/event! ::task-submitted
            {:level :debug :data data
             :msg (str "job " job-id " ← " step " (" workdir ")")}))

(defn task-state!
  "A batch job changed queue state (`:pending`, `:running`)."
  [{:keys [step job-id state] :as data}]
  (t/event! ::task-state
            {:level :debug :data data
             :msg (str "job " job-id " " step " " (clojure.core/name state))}))

(defn executor-warning!
  "A transient executor problem (e.g. a failed squeue poll or sbatch retry)."
  [{:keys [message] :as data}]
  (t/event! ::executor-warning
            {:level :warn :data data
             :msg (str "! " message)}))

(defn image-ready!
  "A container image is available (e.g. an Apptainer SIF in the cache)."
  [{:keys [image path] :as data}]
  (t/event! ::image-ready
            {:level :debug :data data
             :msg (str "image " image " → " path)}))

(defn task-cached!
  "A task was not executed: an identical earlier task's outputs were reused."
  [{:keys [step workdir] :as data}]
  (t/event! ::task-cached
            {:level :info :data data
             :msg (str "↺ " step " (cached)")}))

(defn cache-warning!
  "Something about caching/resume the user should know (no previous run, a
   recording failure, mismatched cache modes)."
  [{:keys [message] :as data}]
  (t/event! ::cache-warning
            {:level :warn :data data
             :msg (str "! " message)}))

(defn run-summary!
  "A top-level run finished: status and how many tasks were executed vs reused
   from the cache."
  [{:keys [name status executed cached run-msecs] :as data}]
  (t/event! ::run-summary
            {:level (if (= status :failed) :error :info) :data data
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
