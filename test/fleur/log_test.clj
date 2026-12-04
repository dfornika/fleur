(ns fleur.log-test
  "Tests for the run-feedback event layer. These capture Telemere *signals*
   directly (via `with-signals`) rather than asserting on stderr/file output, so
   they need no handler plumbing and stay fast."
  (:require [clojure.test :refer [deftest testing is use-fixtures]]
            [taoensso.telemere :as t]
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

(defn- sig [id data] {:id id :data data})

(deftest update-progress-test
  (testing "folding a lifecycle event sequence yields the expected state"
    (let [events [[(sig :fleur.log/workflow-start {:n-steps 3}) 1000]
                  [(sig :fleur.log/step-start {:step "search" :class "CommandLineTool"}) 1000]
                  [(sig :fleur.log/scatter-start {:step "search" :n 5 :method nil}) 1001]
                  [(sig :fleur.log/scatter-progress {:step "search" :done 3 :n 5}) 1002]]
          mid (reduce (fn [st [s now]] (log/update-progress st s now)) {} events)]
      (is (= 3 (:total-steps mid)))
      (is (= 0 (:completed mid)))
      (is (= 1000 (:run-start mid)))
      (is (= {"search" {:step "search" :class "CommandLineTool" :scatter {:done 3 :n 5}
                        :start 1000}}
             (:running mid)))
      (is (= ["search"] (:order mid)))
      (testing "step-done increments completed and removes the running step"
        (let [after (log/update-progress mid (sig :fleur.log/step-done {:step "search"}) 1003)]
          (is (= 1 (:completed after)))
          (is (empty? (:running after)))
          (is (empty? (:order after)))))
      (testing "workflow-done marks the run finished"
        (let [after (log/update-progress mid (sig :fleur.log/workflow-done {}) 1003)]
          (is (true? (:done? after))))))))

(deftest update-progress-concurrent-test
  (testing "several steps can run at once, keyed by their unique :path"
    (let [st (reduce (fn [st [s now]] (log/update-progress st s now))
                     {}
                     [[(sig :fleur.log/workflow-start {:n-steps 4}) 0]
                      [(sig :fleur.log/step-start {:step "a" :path "a"}) 10]
                      [(sig :fleur.log/step-start {:step "b" :path "b"}) 20]
                      [(sig :fleur.log/scatter-start {:step "b" :path "b" :n 4}) 21]
                      [(sig :fleur.log/step-done {:step "a" :path "a"}) 30]
                      [(sig :fleur.log/step-start {:step "c" :path "c"}) 40]])]
      (is (= 1 (:completed st)))
      (is (= ["b" "c"] (:order st)))
      (is (= {:done 0 :n 4} (get-in st [:running "b" :scatter])))))
  (testing "a nested sub-workflow adds its steps and only the outer done ends the run"
    (let [st (reduce (fn [st [s now]] (log/update-progress st s now))
                     {}
                     [[(sig :fleur.log/workflow-start {:n-steps 2}) 0]
                      [(sig :fleur.log/step-start {:step "sub" :path "sub"}) 1]
                      [(sig :fleur.log/workflow-start {:n-steps 3}) 2]
                      [(sig :fleur.log/step-start {:step "x" :path "sub/x"}) 3]
                      [(sig :fleur.log/step-done {:step "x" :path "sub/x"}) 4]
                      [(sig :fleur.log/workflow-done {}) 5]])]
      (is (= 5 (:total-steps st)))
      (is (= 0 (:run-start st)) "the nested start does not reset the clock")
      (is (not (:done? st)))
      (is (= ["sub"] (:order st)))
      (is (:done? (log/update-progress st (sig :fleur.log/workflow-done {}) 6))))))

(deftest render-live-test
  (testing "a scattered step renders step name, tasks, step count, elapsed"
    (let [state {:total-steps 3 :completed 1 :run-start 0
                 :running {"search" {:step "search" :scatter {:done 3 :n 5}}}
                 :order ["search"]}]
      (is (= "[fleur] ⠋   search   tasks 3/5   2/3 steps   0:04"
             (log/render-live state 4000)))))
  (testing "a non-scatter step omits the tasks segment"
    (let [state {:total-steps 3 :completed 0 :run-start 0
                 :running {"build_db" {:step "build_db" :scatter nil}}
                 :order ["build_db"]}]
      (is (= "[fleur] ⠋   build_db   1/3 steps   0:00"
             (log/render-live state 812)))))
  (testing "SLURM jobs: queue state counts (from task-state events, dropped on task-done)"
    (let [sig (fn [id d] {:id id :data d})
          st (reduce (fn [s [sg t]] (log/update-progress s sg t))
                     {:total-steps 3 :completed 1 :run-start 0
                      :running {"search" {:step "search" :scatter {:done 0 :n 3}}}
                      :order ["search"]}
                     [[(sig :fleur.log/task-state {:workdir "/w/a" :state :pending}) 1]
                      [(sig :fleur.log/task-state {:workdir "/w/b" :state :pending}) 1]
                      [(sig :fleur.log/task-state {:workdir "/w/c" :state :pending}) 1]
                      [(sig :fleur.log/task-state {:workdir "/w/a" :state :running}) 2]
                      [(sig :fleur.log/task-done {:workdir "/w/c"}) 3]])]
      (is (= "[fleur] ⠋   search   tasks 0/3   2/3 steps   jobs: 1 pending · 1 running   0:04"
             (log/render-live st 4000)))))
  (testing "nothing running renders nothing"
    (is (nil? (log/render-live {:total-steps 3 :completed 3 :running {} :order []} 10))))
  (testing "several running steps render a summary line plus one line each"
    (let [state {:total-steps 4 :completed 1 :run-start 0
                 :running {"a" {:step "a" :scatter {:done 1 :n 4} :start 1000}
                           "b" {:step "b" :scatter nil :start 3000}}
                 :order ["a" "b"]}]
      (is (= (str "[fleur] ⠋   1/4 steps done   2 running   0:04\n"
                  "[fleur]     ▸ a   tasks 1/4   0:03\n"
                  "[fleur]     ▸ b   0:01")
             (log/render-live state 4000))))))

(deftest progress-handler-concurrent-test
  (testing "the handler redraws a multi-line live block and clears it on stop"
    (let [w (java.io.StringWriter.)
          h (log/progress-handler w)
          ev (fn [id data] {:id id :data data :msg_ (delay (name id))})]
      (h (ev :fleur.log/workflow-start {:n-steps 2}))
      (h (ev :fleur.log/step-start {:step "a" :path "a"}))
      (h (ev :fleur.log/step-start {:step "b" :path "b"}))
      (h (ev :fleur.log/step-done {:step "a" :path "a"}))
      (h (ev :fleur.log/step-done {:step "b" :path "b"}))
      (h (ev :fleur.log/workflow-done {}))
      (h)
      (let [out (str w)]
        (is (re-find #"▸ a" out) "both steps got a live line")
        (is (re-find #"▸ b" out))
        (is (re-find #"\[fleur\] step-done" out) "finished steps print permanent lines")
        (is (re-find #"\u001b\[1A" out) "the multi-line block is erased by moving up")))))

(deftest scatter-progress-event-test
  (testing "scatter-progress! carries the running done/total counts"
    (let [{:keys [signals]}
          (t/with-signals (log/scatter-progress! {:step "search" :done 2 :n 5}))
          s (first signals)]
      (is (= :fleur.log/scatter-progress (:id s)))
      (is (= {:step "search" :done 2 :n 5} (:data s))))))
