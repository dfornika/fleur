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
;;; The default view on a terminal (see `fleur.main`): a block redrawn in
;;; place, with a header (spinner, run, steps, task counts, elapsed) and one
;;; row per step, laid out like the TUI's Steps pane (a step of a scattered
;;; sub-workflow is one row counting its runs; each running step names its
;;; latest task's tag, as Nextflow does). Only the run's first line, warnings,
;;; errors and the summary print above it; when the run ends, the final block
;;; stays on screen. It keeps no state of its own: it renders the current
;;; run's state (`fleur.events`, the same value the run handle and the event
;;; log expose). `step-rows` and `render-live` are pure (and unit-tested); the
;;; handler is a thin I/O wrapper that also redraws on a timer so the clock
;;; and spinner move between events.
;;; ---------------------------------------------------------------------------

(def ^:private erase-line "\r\u001b[K")   ; CR + clear-to-end-of-line

(def ^:private spinner-frames
  ["⠋" "⠙" "⠹" "⠸" "⠼" "⠴" "⠦" "⠧" "⠇" "⠏"])

(defn- index-seg?
  "A scatter index in a path (an integer, or digits once the path went
   through a string key)."
  [x]
  (or (integer? x) (and (string? x) (boolean (re-matches #"\d+" x)))))

(defn- group-key
  "A step or task path without its scatter indices: [\"per_sample\" 3 \"qc\"]
   -> \"per_sample/qc\"."
  [path]
  (str/join "/" (map str (remove index-seg? path))))

(defn- run-key [path] (str/join "/" (map str path)))

(defn- parent-key
  "For a step inside a scattered sub-workflow, the key of that scattered
   step's run ([\"per_sample\" 3 \"qc\"] -> \"per_sample\"); nil otherwise."
  [path]
  (let [path (vec path)
        i (last (keep-indexed (fn [i x] (when (index-seg? x) i)) path))]
    (when i (run-key (subvec path 0 i)))))

(def ^:private in-flight #{:submitted :queued :running})

(defn- task-index
  "One pass over the tasks: the run keys (with all their prefixes) that have
   a task running right now, failed tasks per step group, and the latest
   in-flight task's tag per step group (and each enclosing group)."
  [state]
  (reduce
   (fn [acc t]
     (let [path (vec (:path t))
           segs (map str (remove index-seg? path))
           acc (cond-> acc
                 (= :running (:status t))
                 (update :running-at into (map #(run-key (take % path)) (range 1 (inc (count path)))))
                 (= :failed (:status t))
                 (update-in [:failed-in (group-key path)] (fnil inc 0)))]
       (if (and (:tag t) (in-flight (:status t)))
         (reduce (fn [acc n]
                   (let [k (str/join "/" (take n segs))
                         cur (get-in acc [:tag-at k])]
                     (if (or (nil? cur) (>= (or (:start t) 0) (:start cur)))
                       (assoc-in acc [:tag-at k] {:tag (:tag t) :start (or (:start t) 0)})
                       acc)))
                 acc (range 1 (inc (count segs))))
         acc)))
   {:running-at #{} :failed-in {} :tag-at {}}
   (vals (:tasks state))))

(defn step-rows
  "The live block's step rows from run state `state` (`fleur.events`), in
   order of first start. A step of a scattered sub-workflow runs once per
   scatter job and is one row (keyed by its path without scatter indices,
   `per_sample/qc`) counting its runs; other steps are a row each.
     {:key :status (:running|:waiting|:done|:skipped|:failed|:cancelled)
      :done :total            ; progress: scatter jobs, or a group's runs
      :start :end             ; epoch ms (end nil while active)
      :running :waiting :failed :skipped :cancelled   ; counts (groups)
      :tag}                   ; the latest in-flight task's tag, if any
   A running step none of whose tasks is running yet (all queued or
   submitted) is :waiting."
  [state]
  (let [steps (:steps state)
        {:keys [running-at failed-in tag-at]} (task-index state)
        ordered (keep #(get steps %) (:step-order state))
        groups (group-by #(group-key (:path %)) ordered)
        order (distinct (map #(group-key (:path %)) ordered))]
    (vec
     (for [k order
           :let [rs (get groups k)
                 parents (distinct (keep #(parent-key (:path %)) rs))
                 failed (get failed-in k 0)
                 active (filter #(= :running (:status %)) rs)
                 n-run (count (filter #(running-at (run-key (:path %))) active))
                 starts (keep :start rs)
                 tag (when (seq active) (:tag (get tag-at k)))]]
       (if (empty? parents)
         (let [s (first rs)
               st (case (:status s)
                    :running (if (pos? n-run) :running :waiting)
                    :done (if (pos? failed) :failed :done)
                    (:status s))]
           (cond-> {:key k :status st :start (:start s) :end (:end s) :failed failed}
             (:scatter s) (assoc :done (get-in s [:scatter :done]) :total (get-in s [:scatter :n]))
             tag (assoc :tag tag)))
         (let [total (max (count rs)
                          (reduce + (keep #(get-in steps [% :scatter :n]) parents)))
               n-active (count active)
               by (frequencies (map :status rs))
               ended (- (count rs) n-active)
               st (cond (pos? n-run) :running
                        (pos? n-active) :waiting
                        (pos? failed) :failed
                        (pos? (get by :cancelled 0)) :cancelled
                        (< ended total) :waiting
                        (= (get by :skipped 0) (count rs)) :skipped
                        :else :done)]
           (cond-> {:key k :status st :done ended :total total
                    :start (when (seq starts) (reduce min starts))
                    :end (when (zero? n-active) (reduce max 0 (keep :end rs)))
                    :running n-run :waiting (- n-active n-run) :failed failed
                    :skipped (get by :skipped 0) :cancelled (get by :cancelled 0)}
             tag (assoc :tag tag))))))))

(defn step-etas
  "How long each unfinished step still needs at `now`, by group key (ms): its
   tasks left at the mean duration of those that ran, spread over as many as
   are running now. A step is estimated once two of its tasks have run and
   while any is running; cached tasks say nothing about speed. (The TUI's
   `state.Etas` is the same estimate.)"
  [state now]
  (let [steps (group-by #(group-key (:path %)) (vals (:steps state)))]
    (into {}
          (for [[k ts] (group-by #(group-key (:path %)) (vals (:tasks state)))
                :let [rs (get steps k)
                      began #(or (:running-at %) (:start %))
                      ran (keep (fn [t]
                                  (when (= :succeeded (:status t))
                                    (if-let [w (get-in t [:usage :wall-secs])]
                                      (* 1000.0 w)
                                      (when (and (:end t) (began t)) (- (:end t) (began t))))))
                                ts)
                      ran (filter pos? ran)
                      running (filter #(= :running (:status %)) ts)
                      n-run (count running)]
                :when (and (seq rs) (>= (count ran) 2) (pos? n-run))
                :let [mean (/ (reduce + 0.0 ran) (count ran))
                      ended (count (filter #(#{:succeeded :cached :failed :cancelled} (:status %)) ts))
                      total (max (count rs)
                                 (reduce + (keep #(get-in state [:steps % :scatter :n])
                                                 (distinct (keep #(parent-key (:path %)) rs)))))
                      ;; tasks per run started so far (none for a skipped
                      ;; one), over all the runs to come
                      started (reduce + (for [r rs :when (not= :skipped (:status r))]
                                          (max 1 (or (get-in r [:scatter :n]) 0))))
                      expected (/ (* 1.0 started total) (count rs))
                      waiting (max 0.0 (- expected ended n-run))
                      partial (reduce + (map #(max 0.0 (- mean (- now (began %)))) running))]]
            [k (long (/ (+ (* waiting mean) partial) n-run))]))))

(defn- fmt-eta
  "An estimate rounded to what it is worth: `~35s left`, `~4m left`,
   `~1h10m left`."
  [ms]
  (let [up (fn [n d] (quot (+ n (dec d)) d))
        s (up (long ms) 1000)]
    (str "~" (cond (< s 60) (str (max 5 (* 5 (up s 5))) "s")
                   (< s 3600) (str (up s 60) "m")
                   :else (let [m (* 10 (up (quot s 60) 10))]
                           (format "%dh%02dm" (quot m 60) (mod m 60))))
         " left")))

(defn- fmt-span
  "A duration like the TUI's: `820ms`, `12.4s`, `3m05s`, `1h02m`."
  [ms]
  (let [ms (max 0 (long ms))
        s (quot ms 1000)]
    (cond (< ms 1000) (str ms "ms")
          (< ms 60000) (format "%.1fs" (/ ms 1000.0))
          (< s 3600) (format "%dm%02ds" (quot s 60) (mod s 60))
          :else (format "%dh%02dm" (quot s 3600) (mod (quot s 60) 60)))))

(def ^:private icons
  {:running "●" :waiting "◌" :done "✓" :skipped "–" :failed "✗" :cancelled "⊘"})

(def ^:private colors   ; ANSI SGR, as the TUI
  {:running "33" :waiting "34" :done "32" :skipped "90" :failed "31" :cancelled "90"
   :muted "90" :accent "1;33"})

(def ^:private colors-256   ; the TUI theme's, legible on dark and light
  {:running "38;5;178" :waiting "38;5;74" :done "38;5;71" :skipped "38;5;245"
   :failed "38;5;167" :cancelled "38;5;245" :muted "38;5;245" :accent "1;38;5;178"})

(defn- paint
  "`s` in the colour of `k` (a status, :muted or :accent). `color?` is false,
   true (16 colours) or :256."
  [color? k s]
  (let [code (when color? (get (if (= :256 color?) colors-256 colors) k))]
    (if (and code (not (str/blank? s))) (str "\u001b[" code "m" s "\u001b[0m") s)))

(defn- clip
  "Cut a plain line to `w` columns (so it never wraps, which would break
   redrawing the block in place)."
  [s w]
  (if (> (count s) w) (str (subs s 0 (max 0 (dec w))) "…") s))

(defn- ansi-clip
  "`clip` for a line that may hold colour codes (which take no room)."
  [s w]
  (let [plain (str/replace s #"\u001b\[[0-9;]*m" "")]
    (if (<= (count plain) w)
      s
      (loop [[tok & more] (re-seq #"(?s)\u001b\[[0-9;]*m|." s), n 0, out ""]
        (cond (nil? tok) out
              (str/starts-with? tok "\u001b") (recur more n (str out tok))
              (< n (dec w)) (recur more (inc n) (str out tok))
              :else (str out (when (not= plain s) "\u001b[0m") "…"))))))

(defn- paint-line
  "Join `parts` (`[text colour-key]`), cut to `w` columns, painted."
  [color? w parts]
  (let [full (str/trimr (apply str (map first parts)))
        plain (clip full w)
        text (fn [from to] (subs plain (min from (count plain)) (min to (count plain))))]
    (loop [[[s k] & more] parts, at 0, out ""]
      (if (nil? s)
        out
        (let [to (+ at (count s))]
          (recur more to (str out (paint color? k (text at to)))))))))

(def ^:private bar-width 12)

(defn- bar-parts
  "A progress bar's parts for row `r`: `━` by status (done, skipped, failed,
   cancelled, running), then the `─` track. It is only full once every run has
   ended, and a failure always shows."
  [{:keys [done total running failed skipped cancelled]}]
  (let [n #(or % 0)
        ok (max 0 (- done (n failed) (n skipped) (n cancelled)))]
    (loop [[[k c] & more] [[:done ok] [:skipped (n skipped)] [:failed (n failed)]
                           [:cancelled (n cancelled)] [:running (n running)]]
           cum 0, at 0, out []]
      (if (nil? k)
        (conj out [(apply str (repeat (- bar-width at) "─")) :muted])
        (let [cum (+ cum c)
              end (min bar-width (quot (* cum bar-width) (max 1 total)))
              end (if (and (= k :failed) (pos? c)) (min bar-width (max end (inc at))) (max end at))]
          (recur more cum end (conj out [(apply str (repeat (- end at) "━")) k])))))))

(defn- pad-r [s w] (str s (apply str (repeat (- w (count s)) \space))))
(defn- pad-l [s w] (str (apply str (repeat (- w (count s)) \space)) s))

(def ^:private count-slots [:running :waiting :failed :skipped :cancelled])
(def ^:private lead-slots  [:running :waiting])            ; before the tag
(def ^:private trail-slots [:failed :skipped :cancelled])  ; rare: after it

(defn render-live
  "Render the live block for run state `state` at `now` (epoch millis): a
   header line, then one row per step (`step-rows`) in aligned columns
   (`● per_sample/qc  ━━━━━━━━━───  31/40  2m05s  ~40s left   8 running ...`).
   Options: `:cols`/`:lines` the terminal size (rows beyond it collapse:
   finished steps into one line, then a `… n more` line; lines are cut to the
   width), `:color?` ANSI colours (true, or :256), `:final?` the run has ended (no spinner),
   `:widths` an atom of column widths that only grow, kept across the
   redraws of one run so columns don't jump as counts come and go.
   Returns a string with no trailing newline, or nil before the run starts."
  ([state now] (render-live state now {}))
  ([state now {:keys [cols lines color? final? widths] :or {cols 120 lines 40}}]
   (when (or (seq (:steps state)) (seq (:tasks state)) (get-in state [:run :start]))
     (let [run-start (or (get-in state [:run :start]) (get-in state [:workflows "" :start]) now)
           run-end (or (get-in state [:run :end]) (get-in state [:workflows "" :end]))
           elapsed (- (or (when final? run-end) now) run-start)
           frame (nth spinner-frames (mod (quot (max 0 elapsed) 100) (count spinner-frames)))
           {:keys [tasks-executed tasks-cached tasks-failed retries]} (:counts state)
           rows (step-rows state)
           ;; steps as the rows count them (a scattered sub-workflow's step
           ;; once, not once per job), as in the TUI's header
           steps-total (reduce + (vals (into {} (for [[_ w] (:workflows state)]
                                                  [(group-key (:path w)) (or (:n-steps w) 0)]))))
           steps-done (count (filter #(#{:done :skipped} (:status %)) rows))
           etas (if final? {} (step-etas state now))
           more-to-come? (< (count rows) steps-total)
           ;; a step in progress has no estimate (not counting those that run
           ;; a sub-workflow, whose steps are rows of their own): the others'
           ;; would be far too low for the run
           unknown? (some (fn [{:keys [key status]}]
                            (and (#{:running :waiting} status)
                                 (not (etas key))
                                 (not-any? #(str/starts-with? (:key %) (str key "/")) rows)))
                          rows)
           st (frequencies (map :status (vals (:tasks state))))
           jobs (frequencies (keep :queue (vals (:tasks state))))
           run-status (get-in state [:run :status])
           head (str/join
                 " · "
                 (cond-> [(str (if final?
                                 (let [k (case run-status :failed :failed :cancelled :cancelled :done)]
                                   (paint color? k (icons k)))
                                 (paint color? :accent frame))
                               " " (paint color? :accent (or (get-in state [:run :name]) "run")))]
                   (pos? (or steps-total 0)) (conj (str "steps " (or steps-done 0) "/" steps-total))
                   true (conj (str/join ", " (cond-> []
                                               (pos? (get st :running 0)) (conj (str (get st :running) " running"))
                                               (pos? (+ (get st :submitted 0) (get st :queued 0)))
                                               (conj (str (+ (get st :submitted 0) (get st :queued 0)) " waiting"))
                                               true (conj (str (or tasks-executed 0) " done"))
                                               (pos? (or tasks-cached 0)) (conj (str tasks-cached " cached"))
                                               (pos? (or retries 0)) (conj (str retries " retried"))
                                               (pos? (or tasks-failed 0)) (conj (str tasks-failed " failed")))))
                   (seq jobs) (conj (str "jobs " (get jobs :pending 0) " pending, " (get jobs :running 0) " running"))
                   true (conj (fmt-span elapsed))
                   ;; at least the slowest step's estimate; `+`: other steps
                   ;; are still to start
                   (and (seq etas) (not unknown?))
                   (conj (str/replace (fmt-eta (reduce max (vals etas)))
                                                 " left" (if more-to-come? "+ left" " left")))))
           ;; too many rows for the terminal: finished steps collapse into one
           ;; line, then the rest is cut with a "… n more" line
           room (max 1 (- lines 2))
           ended? #(#{:done :skipped} (:status %))
           rows (if (<= (count rows) room)
                  rows
                  (let [fin (filter ended? rows)]
                    (cond->> (remove ended? rows)
                      (seq fin) (cons {:summary (str (count fin) " finished step"
                                                     (when (> (count fin) 1) "s"))}))))
           rows (if (<= (count rows) room)
                  rows
                  (conj (vec (take (dec room) rows))
                        {:more (str "… " (- (count rows) (dec room)) " more")}))
           steps-only (remove #(or (:summary %) (:more %)) rows)
           prog #(when (:total %) (str (:done %) "/" (:total %)))
           ;; a step cut off by the run's end stops at it
           span #(when (:start %) (fmt-span (- (or (:end %) (when final? run-end) now) (:start %))))
           eta #(some-> (etas (:key %)) fmt-eta)
           scattered? (boolean (some #(> (or (:total %) 0) 1) steps-only))
           bars? (and scattered? (>= cols 100))
           cnt (fn [r k] (let [n (get r k 0)] (when (pos? n) (str n " " (name k)))))
           ;; the running/waiting columns are reserved up front, wide enough
           ;; for the largest step's task count, as is the progress column
           digits (count (str (reduce max 0 (keep :total steps-only))))
           reserve (fn [k] (if (and (#{:running :waiting} k) (not final?) (seq steps-only))
                             (+ digits 1 (count (name k)))
                             0))
           ;; every step a started workflow will run (`:steps` of its
           ;; workflow-start), so the name column is sized before they start
           all-keys (for [[_ w] (:workflows state), s (:steps w)]
                      (group-key (conj (vec (:path w)) s)))
           fresh {:key (reduce max 0 (map count (concat all-keys (map :key steps-only))))
                  :prog (reduce max (if (some :total steps-only) (inc (* 2 digits)) 0)
                                (map (comp count str prog) steps-only))
                  :span (reduce max 0 (map (comp count str span) steps-only))
                  ;; reserved while the run goes on, so nothing moves when an
                  ;; estimate appears
                  :eta (if (and bars? (not final?)) (count "~1h10m left") 0)
                  :tag (reduce max 0 (map (comp count str :tag) steps-only))
                  :slots (into {} (for [k count-slots]
                                    [k (reduce max (reserve k)
                                               (map #(count (or (cnt % k) "")) steps-only))]))}
           ;; across redraws a column never narrows
           {key-w :key prog-w :prog span-w :span eta-w :eta tag-w :tag slot-w :slots}
           (if widths
             (swap! widths #(merge-with (fn m [a b] (if (map? a) (merge-with m a b) (max a b)))
                                        % fresh))
             fresh)
           eta-w (if final? 0 (or eta-w 0))
           ;; a row's parts, `[text colour-key]`. Every column keeps its width
           ;; even when empty, so the tags line up; the rare failed/skipped/
           ;; cancelled counts come after the tag, so their first appearance
           ;; doesn't move it
           row (fn [r]
                 (cond
                   (:summary r) [["  "] [(icons :done) :done] [(str " " (:summary r))]]
                   (:more r) [[(str "    " (:more r)) :muted]]
                   :else
                   (let [slots (fn [ks]
                                 (map-indexed (fn [i k] [(str (if (zero? i) "   " "  ")
                                                              (pad-r (or (cnt r k) "") (slot-w k)))
                                                         k])
                                              (filter #(pos? (slot-w %)) ks)))]
                     (concat
                      [["  "] [(icons (:status r)) (:status r)] [(str " " (pad-r (:key r) key-w))]]
                      (when bars?
                        (cons ["  "] (if (> (or (:total r) 0) 1)
                                       (bar-parts r)
                                       [[(pad-r "" bar-width)]])))
                      (when (pos? prog-w) [[(str "  " (pad-l (or (prog r) "") prog-w))]])
                      [[(str "  " (pad-l (or (span r) "") span-w)) :muted]]
                      (when (pos? eta-w) [[(str "  " (pad-r (or (eta r) "") eta-w)) :muted]])
                      (slots lead-slots)
                      (when (pos? tag-w) [[(str "   " (pad-r (or (:tag r) "") tag-w))]])
                      (slots trail-slots)))))
           w (max 20 (dec cols))]
       (str/join "\n" (cons (ansi-clip head w)
                            (map #(paint-line color? w (row %)) rows)))))))

(defn- erase-lines
  "Escape sequence erasing a live block of `n` lines, with the cursor on its
   last line; leaves the cursor at the start of the block's first line."
  [n]
  (apply str erase-line (repeat (dec n) "\u001b[1A\u001b[K")))

(def ^:private permanent-ids
  "Event ids that print a line above the live block: the run's first line,
   warnings, errors and the summary. Step lifecycle, retries (counted in the
   header) and image pulls show only in the block and the log file."
  #{::run-start ::tool-failed ::resources-clamped ::run-summary
    ::cache-warning ::config-warning ::executor-warning})

(defn- run-ended? [state]
  (boolean (or (get-in state [:workflows "" :end])
               (#{:succeeded :failed :cancelled} (get-in state [:run :status])))))

(defn progress-handler
  "A Telemere handler fn that renders the live block (`render-live`) to
   `writer` (stderr) from the current run's state (`fleur.events/*sink*`).
   It must run synchronously on the emitting thread (`:async false`): each
   event is recorded into the run's state before its signal is created, and
   the sink binding is thread-local. The run's sink is remembered so a
   background timer (every `:tick-ms`, default 250; 0 = none) can redraw
   the clock between events. When the run ends the final block is printed
   for good. Options as `render-live` (`:cols`, `:lines`, `:color?`).
   0-arity (stop) stops the timer and leaves the cursor below the block."
  ([writer] (progress-handler writer {}))
  ([^java.io.Writer writer {:keys [tick-ms] :or {tick-ms 250} :as opts}]
   (let [lock (Object.)
         lines (atom 0)
         sink (atom nil)
         final (atom false)
         widths (atom {})   ; the run's column widths (render-live :widths)
         opts (assoc opts :widths widths)
         timer (atom nil)
         redraw! (fn [state perm]   ; under lock
                   (let [now (System/currentTimeMillis)]
                     (when (pos? @lines) (.write writer (erase-lines @lines)) (reset! lines 0))
                     (cond
                       (or (nil? state) @final)
                       (when perm (.write writer (str "[fleur] " perm "\n")))

                       (run-ended? state) ; the final block stays; the summary goes below it
                       (do (when-let [b (render-live state now (assoc opts :final? true))]
                             (.write writer (str b "\n")))
                           (reset! final true)
                           (when perm (.write writer (str "[fleur] " perm "\n"))))

                       :else
                       (do (when perm (.write writer (str "[fleur] " perm "\n")))
                           (when-let [b (render-live state now opts)]
                             (.write writer ^String b)
                             (reset! lines (count (str/split-lines b))))))
                     (.flush writer)))
         start-timer! (fn []
                        (when (and (pos? tick-ms) (nil? @timer))
                          (reset! timer
                                  (doto (Thread. ^Runnable
                                         (fn []
                                           (try
                                             (loop []
                                               (Thread/sleep (long tick-ms))
                                               (locking lock
                                                 (when (and (pos? @lines) (not @final))
                                                   (redraw! (some-> @sink :state deref) nil)))
                                               (recur))
                                             (catch InterruptedException _))))
                                    (.setDaemon true)
                                    (.setName "fleur-progress")
                                    (.start)))))]
     (fn
       ([]
        (locking lock
          (some-> ^Thread @timer .interrupt)
          (reset! timer nil)
          (when (pos? @lines)
            (.write writer "\n")
            (.flush writer)
            (reset! lines 0))))
       ([signal]
        (locking lock
          (when-let [snk events/*sink*]
            (when-not (identical? snk @sink) ; a new run
              (reset! sink snk)
              (reset! widths {})
              (reset! final false)))
          (start-timer!)
          (redraw! (some-> @sink :state deref)
                   (when (permanent-ids (:id signal)) (force (:msg_ signal))))))))))

(defn init!
  "Configure logging sinks. Options:

   - `:log-file`      path for the detailed EDN log (nil = no file sink)
   - `:console-level` min level for the stderr view (default `:info`)
   - `:file-level`    min level for the log file (default `:debug`)
   - `:progress?`     when true, render the live progress block on stderr
                      (`progress-handler`) instead of the plain per-event line
                      view. The live view needs the :debug scatter events, so
                      the global floor drops to :debug when it's on.
   - `:progress-opts` options for `progress-handler` (`:cols`, `:lines`,
                      `:color?`, `:tick-ms`)

   Replaces Telemere's default stdout handler with a stderr console/progress
   handler and (when `:log-file` is set) an EDN file handler. Idempotent enough
   for CLI use; call once at startup."
  ([] (init! {}))
  ([{:keys [log-file console-level file-level progress? progress-opts]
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
                     (progress-handler (io/writer System/err) (or progress-opts {}))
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

(defn remote-fetched!
  "A remote CWL document (a step's `run:` URL) was downloaded."
  [{:keys [url path] :as data}]
  (events/record! ::remote-fetched data)
  (t/event! ::remote-fetched
            {:level :debug :data data
             :msg (str "fetched " url " → " path)}))

(defn remote-warning!
  "A remote CWL document could not be downloaded; an earlier copy is used."
  [{:keys [message] :as data}]
  (events/record! ::remote-warning data)
  (t/event! ::remote-warning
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
