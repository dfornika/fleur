(ns fleur.log-test
  "Tests for the run-feedback event layer. These capture Telemere *signals*
   directly (via `with-signals`) rather than asserting on stderr/file output, so
   they need no handler plumbing and stay fast."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is use-fixtures]]
            [taoensso.telemere :as t]
            [fleur.capture :as capture]
            [fleur.events :as events]
            [fleur.log :as log]
            [fleur.process :as process]
            [fleur.preprocess :as pre]))

;; Signal *capture* is gated by the global runtime min-level (with-signals opts
;; don't lower it), so raise it to :debug for the duration and restore after.
(use-fixtures :once
  (fn [f]
    (t/set-min-level! :debug)
    (try (f) (finally (t/set-min-level! :info)))))

(defn- signals-by-id
  "Group captured signals by their :id."
  [signals]
  (group-by :id signals))

(deftest event-helpers-shape-test
  (testing "each helper emits one signal with the expected id, level, and data"
    (let [{:keys [signals]}
          (t/with-signals
            (do
              (log/workflow-start! {:name "wf" :n-steps 2})
              (log/step-start! {:step "a" :class "CommandLineTool"})
              (log/step-done! {:step "a" :run-msecs 5})
              (log/tool-failed! {:step "blastn" :exit 1 :stderr "boom"})))
          by-id (signals-by-id signals)]
      (is (= 4 (count signals)))
      (is (= :info  (:level (first (by-id :fleur.log/workflow-start)))))
      (is (= 2      (:n-steps (:data (first (by-id :fleur.log/workflow-start))))))
      (is (= :error (:level (first (by-id :fleur.log/tool-failed)))))
      (is (= 1      (:exit (:data (first (by-id :fleur.log/tool-failed)))))))))

(deftest scatter-events-test
  (testing "scatter start/done carry the task count"
    (let [{:keys [signals]}
          ;; scatter events are :debug; the :once fixture raised the floor.
          (t/with-signals
            (do
              (log/scatter-start! {:step "search" :n 5 :method nil})
              (log/scatter-done! {:step "search" :n 5 :run-msecs 20})))
          by-id (signals-by-id signals)]
      (is (= 5 (:n (:data (first (by-id :fleur.log/scatter-start))))))
      (is (= 5 (:n (:data (first (by-id :fleur.log/scatter-done)))))))))

(deftest workflow-run-emits-lifecycle-test
  (testing "running a real (non-Docker) workflow emits workflow + per-step events"
    (let [wf (pre/preprocess-file "resources/linear_math.cwl" {:backend :cwljava})
          {:keys [value signals]}
          (capture/with-signals (process/run wf {:x 5}))
          by-id (signals-by-id signals)]
      ;; linear_math is a 2-step ExpressionTool workflow (x -> +1 -> *2 = 11).
      (is (= 11 (:result (:boundOutputs value))))
      (is (= 1 (count (by-id :fleur.log/workflow-start))))
      (is (= 1 (count (by-id :fleur.log/workflow-done))))
      (is (pos? (count (by-id :fleur.log/step-start))))
      (is (= (count (by-id :fleur.log/step-start))
             (count (by-id :fleur.log/step-done)))
          "every started step also completes"))))

;;; ---------------------------------------------------------------------------
;;; Live progress display (pure state + rendering)
;;; ---------------------------------------------------------------------------

(defn- state-of
  "A run state (fleur.events) from [event-name data t] triples."
  [evs]
  (events/reduce-events (map-indexed (fn [i [e d t]] {:seq (inc i) :t t :event e :data d}) evs)))

(deftest step-rows-test
  (testing "one row per step; a scattered sub-workflow's step is one row counting its runs"
    (let [start (fn [wd path tag t] ["task-start" {:workdir wd :step (str/join "/" path) :path path :tag tag} t])
          st (state-of [["run-start" {:name "r"} 0]
                        ["workflow-start" {:n-steps 2 :path ""} 0]
                        ["step-start" {:step "ref" :path "ref"} 0]
                        ["step-done" {:path "ref"} 1000]
                        ["step-start" {:step "per" :path "per"} 1000]
                        ["scatter-start" {:path "per" :n 3} 1000]
                        ["workflow-start" {:n-steps 1 :path "per/0"} 1000]
                        ["step-start" {:step "qc" :path "per/0/qc"} 1000]
                        ["step-start" {:step "qc" :path "per/1/qc"} 1100]
                        (start "/w/0" ["per" 0 "qc"] "s1" 1000)
                        (start "/w/1" ["per" 1 "qc"] "s2" 1100)
                        ["task-running" {:workdir "/w/0"} 1200]
                        ["task-done" {:workdir "/w/0" :exit 0 :success? true} 2000]
                        ["step-done" {:path "per/0/qc"} 2000]])
          rows (log/step-rows st)]
      (is (= ["ref" "per" "per/qc"] (map :key rows)))
      (is (= {:key "ref" :status :done} (select-keys (first rows) [:key :status])))
      (is (= {:status :waiting :done 1 :total 3 :running 0 :waiting 1 :tag "s2"}
             (select-keys (nth rows 2) [:status :done :total :running :waiting :tag]))
          "a run whose task is not running yet is waiting; the latest in-flight tag")
      (testing "the live block: header, aligned rows"
        (is (= (str "⠋ r · steps 1/3 · 1 waiting, 1 done · 3.0s\n"
                    "  ✓ ref                        1.0s\n"
                    "  ◌ per     ────────────  0/3  2.0s                                       s2\n"
                    "  ◌ per/qc  ━━━━────────  1/3  2.0s                           1 waiting   s2")
               (log/render-live st 3000 {:tick-ms 0}))
            "tags line up, also on rows without counts; running/waiting reserved")
        (let [w (atom {:key 12 :slots {:waiting 11}})]
          (is (= "  ◌ per/qc        ━━━━────────  1/3  2.0s                           1 waiting     s2"
                 (-> (log/render-live st 3000 {:widths w}) str/split-lines last))
              "across redraws columns never narrow")
          (is (= 12 (:key @w)))))
      (testing "on a narrow terminal the bars and estimates give way to the numbers"
        (is (= "  ◌ per/qc  1/3  2.0s              1 waiting   s2"
               (-> (log/render-live st 3000 {:cols 80}) str/split-lines last))))
      (testing "colour never changes the text"
        (doseq [cols [30 80 120], color [true :256]]
          (is (= (log/render-live st 3000 {:cols cols})
                 (str/replace (log/render-live st 3000 {:cols cols :color? color}) #"\u001b\[[0-9;]*m" "")))))
      (testing "too many rows for the terminal: finished steps collapse, then the rest is cut"
        (is (= (str "⠋ r · steps 1/3 · 1 waiting, 1 done · 3.0s\n"
                    "  ✓ 1 finished step\n"
                    "    … 2 more")
               (log/render-live st 3000 {:lines 4})))
        (is (= ["⠋ r · steps 1/3 · 1 waiting, 1 done · 3.0s" "    … 3 more"]
               (str/split-lines (log/render-live st 3000 {:lines 3})))))
      (testing "lines are cut to the terminal width"
        (is (every? #(<= (count %) 29) (str/split-lines (log/render-live st 3000 {:cols 30})))))
      (testing "colour paints the icons"
        (is (str/includes? (log/render-live st 3000 {:color? true}) "\u001b[32m✓\u001b[0m")))))
  (testing "the final block of a failed run"
    (let [st (state-of [["run-start" {:name "r"} 0]
                        ["workflow-start" {:n-steps 1 :path ""} 0]
                        ["step-start" {:step "a" :path "a"} 0]
                        ["task-start" {:workdir "/w/a" :step "a" :path ["a"]} 0]
                        ["task-done" {:workdir "/w/a" :exit 1 :success? false} 500]
                        ["tool-failed" {:workdir "/w/a" :exit 1} 500]
                        ["run-summary" {:status :failed :executed 0 :cached 0} 600]])]
      (is (= (str "✗ r · steps 0/1 · 0 done, 1 failed · 600ms\n"
                  "  ⊘ a  600ms   1 failed")
             (log/render-live st 9999 {:final? true}))))))

;; the same run and numbers as the TUI's TestEta (tui/internal/state)
(deftest step-etas-test
  (let [evs (concat
             [["run-start" {:name "r"} 1]
              ["workflow-start" {:path "" :n-steps 2 :steps ["align" "gather"]} 1]
              ["step-start" {:path "align" :step "align"} 1]
              ["scatter-start" {:path "align" :n 10} 1]
              ["task-cached" {:workdir "/0" :step "align/0" :path ["align" 0]} 1]]
             (for [i (range 1 5)]
               ["task-start" {:workdir (str "/" i) :step (str "align/" i) :path ["align" i]} 1])
             (for [i [1 2]] ["task-running" {:workdir (str "/" i)} 1000])
             (for [i [1 2]] ["task-done" {:workdir (str "/" i) :success? true :exit 0} 11000])
             (for [i [3 4]] ["task-running" {:workdir (str "/" i)} 11000]))
        st (state-of evs)]
    (testing "5 waiting x 10 s + 2 running with 6 s left each, two at a time"
      (is (= {"align" 31000} (log/step-etas st 15000))))
    (testing "shown on the step's row, and in the header as at least that (gather is unknown)"
      (let [[head row] (str/split-lines (log/render-live st 15000))]
        (is (str/ends-with? head "~35s+ left"))
        (is (str/includes? row "  ~35s left"))))
    (testing "no estimate for the run while a step in progress has none"
      (let [st (events/apply-event st {:seq 99 :t 15000 :event "step-start" :data {:path "gather" :step "gather"}})]
        (is (not (str/includes? (first (str/split-lines (log/render-live st 15000))) "left")))))
    (testing "none once the run has ended"
      (is (not (str/includes? (log/render-live st 15000 {:final? true}) "left"))))))

(deftest progress-handler-test
  (testing "the block is redrawn in place; step lifecycle prints nothing above it; the final block stays"
    (let [w (java.io.StringWriter.)
          h (log/progress-handler w {:tick-ms 0})
          snk (events/sink {:run-id "test"})]
      (binding [events/*sink* snk]
        (doseq [[id data] [[:run-start {:name "r" :run-id "x"}]
                           [:workflow-start {:n-steps 2 :path ""}]
                           [:step-start {:step "a" :path "a"}]
                           [:step-start {:step "b" :path "b"}]
                           [:step-done {:step "a" :path "a"}]
                           [:step-done {:step "b" :path "b"}]
                           [:workflow-done {:path ""}]
                           [:run-summary {:name "r" :status :succeeded}]]]
          (events/record! id data)
          (h {:id (keyword "fleur.log" (name id)) :data data :msg_ (delay (name id))})))
      (h)
      (let [out (str w)]
        (is (re-find #"\[fleur\] run-start" out) "the run's first line prints above")
        (is (not (re-find #"\[fleur\] step-done" out)) "finished steps print no lines of their own")
        (is (re-find #"\u001b\[1A" out) "the multi-line block is redrawn in place")
        (is (re-find #"✓ r · steps 2/2 [^\n]*\n  ✓ a +\S+\n  ✓ b +\S+\n\[fleur\] run-summary\n$" out)
            "the final block stays, the summary below it"))))
  (testing "outside a run it only prints permanent lines"
    (let [w (java.io.StringWriter.)
          h (log/progress-handler w {:tick-ms 0})]
      (h {:id :fleur.log/tool-failed :data {} :msg_ (delay "✗ x")})
      (is (= "[fleur] ✗ x\n" (str w))))))

(deftest log-events-are-recorded-test
  (testing "every fleur.log event is also recorded into the bound run sink"
    (let [snk (events/sink {:run-id "t"})]
      (binding [events/*sink* snk]
        (log/step-start! {:step "s" :path "s" :class "CommandLineTool"})
        (log/scatter-progress! {:step "s" :path "s" :done 1 :n 2}))
      (is (= 2 (:seq @(:state snk))))
      (is (= {:done 1 :n 2} (get-in @(:state snk) [:steps "s" :scatter]))))))

(deftest scatter-progress-event-test
  (testing "scatter-progress! carries the running done/total counts"
    (let [{:keys [signals]}
          (t/with-signals (log/scatter-progress! {:step "search" :done 2 :n 5}))
          s (first signals)]
      (is (= :fleur.log/scatter-progress (:id s)))
      (is (= {:step "search" :done 2 :n 5} (:data s))))))
