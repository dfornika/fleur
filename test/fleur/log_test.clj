(ns fleur.log-test
  "Tests for the run-feedback event layer. These capture Telemere *signals*
   directly (via `with-signals`) rather than asserting on stderr/file output, so
   they need no handler plumbing and stay fast."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is use-fixtures]]
            [taoensso.telemere :as t]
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
          (t/with-signals (process/run wf {:x 5}))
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

(deftest progress-view-test
  (testing "the live view is derived from the shared run state"
    (let [st (state-of [["run-start" {:name "r"} 900]
                        ["workflow-start" {:n-steps 3 :path ""} 1000]
                        ["step-start" {:step "search" :path "search" :class "CommandLineTool"} 1000]
                        ["scatter-start" {:step "search" :path "search" :n 5} 1001]
                        ["scatter-progress" {:step "search" :path "search" :done 3 :n 5} 1002]])
          v (log/progress-view st)]
      (is (= 3 (:total-steps v)))
      (is (= 0 (:completed v)))
      (is (= 1000 (:run-start v)))
      (is (= [{:step "search" :scatter {:done 3 :n 5} :start 1000}] (:running v)))
      (is (not (:done? v)))
      (testing "step-done counts the step and drops it from the running list"
        (let [v (log/progress-view (events/apply-event st {:t 1003 :event "step-done" :data {:path "search"}}))]
          (is (= 1 (:completed v)))
          (is (empty? (:running v)))))
      (testing "the outermost workflow-done ends the live view"
        (is (:done? (log/progress-view (events/apply-event st {:t 1003 :event "workflow-done" :data {:path ""}})))))))
  (testing "concurrent steps (keyed by path) and nested sub-workflows"
    (let [st (state-of [["workflow-start" {:n-steps 4 :path ""} 0]
                        ["step-start" {:step "a" :path "a"} 10]
                        ["step-start" {:step "b" :path "b"} 20]
                        ["scatter-start" {:step "b" :path "b" :n 4} 21]
                        ["step-done" {:step "a" :path "a"} 30]
                        ["step-start" {:step "sub" :path "sub"} 40]
                        ["workflow-start" {:n-steps 3 :path "sub"} 41]
                        ["step-start" {:step "x" :path "sub/x"} 42]
                        ["step-done" {:step "x" :path "sub/x"} 43]
                        ["workflow-done" {:path "sub"} 44]])
          v (log/progress-view st)]
      (is (= 7 (:total-steps v)))
      (is (= 2 (:completed v)))
      (is (= 0 (:run-start v)) "a nested start does not reset the clock")
      (is (not (:done? v)) "only the outermost workflow ends the run")
      (is (= ["b" "sub"] (map :step (:running v))))
      (is (= {:done 0 :n 4} (:scatter (first (:running v))))))))

(deftest render-live-test
  (testing "a scattered step renders step name, tasks, step count, elapsed"
    (let [st (state-of [["workflow-start" {:n-steps 3 :path ""} 0]
                        ["step-start" {:step "build" :path "build"} 0]
                        ["step-done" {:path "build"} 1]
                        ["step-start" {:step "search" :path "search"} 2]
                        ["scatter-progress" {:path "search" :done 3 :n 5} 3]])]
      (is (= "[fleur] ⠋   search   tasks 3/5   2/3 steps   0:04" (log/render-live st 4000)))))
  (testing "a non-scatter step omits the tasks segment"
    (let [st (state-of [["workflow-start" {:n-steps 3 :path ""} 0]
                        ["step-start" {:step "build_db" :path "build_db"} 0]])]
      (is (= "[fleur] ⠋   build_db   1/3 steps   0:00" (log/render-live st 812)))))
  (testing "SLURM jobs: queue state counts (from task-state events, cleared on task-done)"
    (let [st (state-of [["workflow-start" {:n-steps 3 :path ""} 0]
                        ["step-start" {:step "build" :path "build"} 0]
                        ["step-done" {:path "build"} 0]
                        ["step-start" {:step "search" :path "search"} 0]
                        ["scatter-start" {:path "search" :n 3} 0]
                        ["task-state" {:workdir "/w/a" :state :pending} 1]
                        ["task-state" {:workdir "/w/b" :state :pending} 1]
                        ["task-state" {:workdir "/w/c" :state :pending} 1]
                        ["task-state" {:workdir "/w/a" :state :running} 2]
                        ["task-done" {:workdir "/w/c" :exit 0} 3]])]
      (is (= "[fleur] ⠋   search   tasks 0/3   2/3 steps   jobs: 1 pending · 1 running   0:04"
             (log/render-live st 4000)))))
  (testing "in-flight task tags: on the step's line, nested ones on the outer step, capped"
    (let [start (fn [wd path tag] ["task-start" {:workdir wd :step path :path path :tag tag} 1])
          st (state-of [["workflow-start" {:n-steps 2 :path ""} 0]
                        ["step-start" {:step "stats" :path "stats"} 0]
                        ["scatter-start" {:path "stats" :n 6} 0]
                        (start "/w/0" "stats/0" "sampleA")
                        (start "/w/1" "stats/1" "sampleB")
                        (start "/w/2" "stats/2" "a-very-long-sample-name-indeed")
                        (start "/w/3" "stats/3" "sampleD")
                        (start "/w/4" "stats/4" "sampleE")
                        ["task-done" {:workdir "/w/1" :exit 0} 2]
                        ["scatter-progress" {:path "stats" :done 1 :n 6} 2]])]
      (is (= "[fleur] ⠋   stats   tasks 1/6   sampleA, a-very-long-sample-name…, sampleD +1   1/2 steps   0:04"
             (log/render-live st 4000)))
      (let [st (state-of [["workflow-start" {:n-steps 3 :path ""} 0]
                          ["step-start" {:step "align" :path "align"} 0]
                          ["step-start" {:step "qc" :path "qc"} 0]
                          ["step-start" {:step "bwa" :path "align/0/bwa"} 0]
                          ["task-start" {:workdir "/w/a" :step "align/0/bwa" :path ["align" 0 "bwa"] :tag "s1"} 1]
                          ["task-start" {:workdir "/w/q" :step "qc" :path ["qc"]} 1]])]
        (is (= ["s1"] (:tags (first (:running (log/progress-view st))))))
        (is (= "[fleur]     ▸ bwa   s1   0:04"
               (last (str/split-lines (log/render-live st 4000)))))
        (is (not (contains? (second (:running (log/progress-view st))) :tags))
            "an untagged task adds nothing"))))
  (testing "nothing running renders nothing"
    (is (nil? (log/render-live (state-of [["workflow-start" {:n-steps 1 :path ""} 0]]) 10))))
  (testing "several running steps render a summary line plus one line each"
    (let [st (state-of [["workflow-start" {:n-steps 4 :path ""} 0]
                        ["step-start" {:step "z" :path "z"} 0]
                        ["step-done" {:path "z"} 0]
                        ["step-start" {:step "a" :path "a"} 1000]
                        ["scatter-progress" {:path "a" :done 1 :n 4} 1000]
                        ["step-start" {:step "b" :path "b"} 3000]])]
      (is (= (str "[fleur] ⠋   1/4 steps done   2 running   0:04\n"
                  "[fleur]     ▸ a   tasks 1/4   0:03\n"
                  "[fleur]     ▸ b   0:01")
             (log/render-live st 4000))))))

(deftest progress-handler-concurrent-test
  (testing "the handler renders the run's state, redraws a multi-line block, clears it on stop"
    (let [w (java.io.StringWriter.)
          h (log/progress-handler w)
          snk (events/sink {:run-id "test"})]
      (binding [events/*sink* snk]
        (doseq [[id data] [[:workflow-start {:n-steps 2 :path ""}]
                           [:step-start {:step "a" :path "a"}]
                           [:step-start {:step "b" :path "b"}]
                           [:step-done {:step "a" :path "a"}]
                           [:step-done {:step "b" :path "b"}]
                           [:workflow-done {:path ""}]]]
          (events/record! id data)
          (h {:id (keyword "fleur.log" (name id)) :data data :msg_ (delay (name id))})))
      (h)
      (let [out (str w)]
        (is (re-find #"▸ a" out) "both steps got a live line")
        (is (re-find #"▸ b" out))
        (is (re-find #"\[fleur\] step-done" out) "finished steps print permanent lines")
        (is (re-find #"\u001b\[1A" out) "the multi-line block is erased by moving up"))))
  (testing "outside a run it only prints permanent lines"
    (let [w (java.io.StringWriter.)
          h (log/progress-handler w)]
      (h {:id :fleur.log/step-done :data {} :msg_ (delay "✓ x")})
      (is (= "[fleur] ✓ x\n" (str w))))))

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
