(ns fleur.events-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.events :as ev]
            [fleur.history :as hist]
            [fleur.inputs :as in]
            [fleur.process :as process]))

(defn- evs [& triples]
  (map-indexed (fn [i [e d t]] {:seq (inc i) :t (or t i) :event e :data d}) triples))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-events" (make-array java.nio.file.attribute.FileAttribute 0))))

(deftest reducer-test
  (testing "a task's lifecycle: submitted, queued/running (batch), done; retries are separate attempts"
    (let [st (ev/reduce-events
              (evs ["run-start" {:name "r" :run-id "id" :executor :slurm} 0]
                   ["task-start" {:step "a" :path ["a"] :workdir "/w/1" :attempt 1 :hash "h1"} 1]
                   ["task-submitted" {:step "a" :workdir "/w/1" :job-id "42"} 2]
                   ["task-state" {:workdir "/w/1" :state :running} 3]
                   ["task-done" {:workdir "/w/1" :exit 137 :success? false :reason :oom :run-msecs 5} 8]
                   ["task-retry" {:workdir "/w/1" :reason :oom :attempt 2} 8]
                   ["task-start" {:step "a" :path ["a"] :workdir "/w/2" :attempt 2} 9]
                   ["task-done" {:workdir "/w/2" :exit 0 :success? true :run-msecs 4} 13]))]
      (is (= ["/w/1" "/w/2"] (:task-order st)))
      (is (= {:status :retried :exit 137 :reason :oom :job-id "42" :queue nil}
             (select-keys (get-in st [:tasks "/w/1"]) [:status :exit :reason :job-id :queue])))
      (is (= :succeeded (get-in st [:tasks "/w/2" :status])))
      ;; executed counts successes (as the engine and CLI do), not attempts
      (is (= {:tasks-executed 1 :retries 1 :tasks-failed 0}
             (select-keys (:counts st) [:tasks-executed :retries :tasks-failed])))
      (is (= :slurm (get-in st [:run :executor])))))
  (testing "cached tasks, skipped steps, images and warnings"
    (let [st (ev/reduce-events
              (evs ["task-cached" {:step "a" :path ["a"] :workdir "/old/1" :resumed-from "brave_curie"}]
                   ["step-start" {:step "b" :path "b"}]
                   ["step-skipped" {:step "b" :path "b"}]
                   ["image-pull" {:image "debian:12"}]
                   ["image-ready" {:image "debian:12" :path "/sif/debian.sif"}]
                   ["config-warning" {:message "careful"}]))]
      (is (= :cached (get-in st [:tasks "/old/1" :status])))
      (is (= 1 (get-in st [:counts :tasks-cached])))
      (is (= :skipped (get-in st [:steps "b" :status])))
      (is (= {:status :ready :path "/sif/debian.sif"} (select-keys (get-in st [:images "debian:12"]) [:status :path])))
      (is (= [:config "careful"] ((juxt :kind :message) (first (:warnings st)))))))
  (testing "a failed run marks what was still running as cancelled"
    (let [st (ev/reduce-events
              (evs ["step-start" {:step "a" :path "a"}]
                   ["step-start" {:step "b" :path "b"}]
                   ["task-start" {:step "a" :path ["a"] :workdir "/w/a"}]
                   ["task-start" {:step "b" :path ["b"] :workdir "/w/b"}]
                   ["task-done" {:workdir "/w/a" :exit 1 :success? false}]
                   ["tool-failed" {:workdir "/w/a" :exit 1}]
                   ["run-summary" {:status :failed :error "boom"}]))]
      (is (= :failed (get-in st [:run :status])))
      (is (= "boom" (get-in st [:run :error])))
      (is (= :failed (get-in st [:tasks "/w/a" :status])))
      (is (= :cancelled (get-in st [:tasks "/w/b" :status])))
      (is (= #{:cancelled} (set (map :status (vals (:steps st))))))))
  (testing "provenance: a task's input and output files"
    (let [st (ev/reduce-events
              (evs ["task-start" {:step "a" :path ["a"] :workdir "/w/a"
                                  :inputs [{:param "x" :class "File" :path "/in/x" :size 3}]}]
                   ["task-done" {:workdir "/w/a" :exit 0 :success? true}]
                   ["task-outputs" {:step "a" :workdir "/w/a"
                                    :outputs [{:param "y" :class "File" :path "/w/a/out/y" :checksum "sha1$00"}]}]))]
      (is (= ["/in/x"] (map :path (get-in st [:tasks "/w/a" :inputs]))))
      (is (= ["sha1$00"] (map :checksum (get-in st [:tasks "/w/a" :outputs]))))))
  (testing "a cancelled run marks what was still running as cancelled"
    (let [st (ev/reduce-events
              (evs ["task-start" {:step "a" :path ["a"] :workdir "/w/a"}]
                   ["run-summary" {:status :cancelled :error "run cancelled"}]))]
      (is (= :cancelled (get-in st [:run :status])))
      (is (= :cancelled (get-in st [:tasks "/w/a" :status])))))
  (testing "warnings are capped"
    (let [st (ev/reduce-events (for [i (range (+ 10 ev/max-warnings))]
                                 {:seq i :t i :event "executor-warning" :data {:message (str i)}}))]
      (is (= ev/max-warnings (count (:warnings st))))
      (is (= (str (+ 9 ev/max-warnings)) (:message (peek (:warnings st))))))))

(deftest task-running-test
  (let [st (ev/reduce-events (evs ["task-start" {:workdir "/w/a" :step "a"}]
                                  ["task-running" {:workdir "/w/a" :step "a"}]))]
    (is (= :running (get-in st [:tasks "/w/a" :status])))
    (is (nil? (get-in st [:tasks "/w/a" :queue])) "not a batch-queue state"))
  (testing "a task admitted just as the run failed counts as cancelled"
    (let [st (ev/reduce-events (evs ["run-start" {:name "r"}]
                                    ["task-start" {:workdir "/w/a" :step "a"}]
                                    ["run-summary" {:status :failed}]
                                    ["task-running" {:workdir "/w/a" :step "a"}]))]
      (is (= :cancelled (get-in st [:tasks "/w/a" :status]))))))

(deftest json-round-trip-test
  (testing "events read back from JSON fold into the same state"
    (let [events (evs ["run-start" {:name "r" :cache-mode :deep :executor :local}]
                      ["workflow-start" {:path "" :n-steps 1}]
                      ["step-start" {:step "s" :path "s/0/t"}]
                      ["scatter-start" {:path "s/0/t" :n 2 :method :dotproduct}]
                      ["task-start" {:step "s/0/t" :path ["s" 0 "t"] :workdir "/w" :resources {:cores 2}}]
                      ["task-state" {:workdir "/w" :state :pending}]
                      ["task-done" {:workdir "/w" :exit 0 :success? true :reason nil}]
                      ["run-summary" {:status :succeeded}])
          back (map (comp ev/json->event ev/event->json) events)]
      (is (= (ev/reduce-events events) (ev/reduce-events back)))
      (is (= ["s" 0 "t"] (get-in (ev/reduce-events back) [:tasks "/w" :path]))))))

(deftest torn-line-test
  (let [f (io/file (temp-dir) "events.jsonl")]
    (spit f (str (ev/event->json {:seq 1 :t 0 :event "step-start" :data {:step "a" :path "a"}}) "\n"
                 "{\"seq\": 2, \"t\": 1, \"ev"))
    (is (= 1 (count (ev/read-events f))))
    (is (= :running (get-in (ev/replay f) [:steps "a" :status])))))

(def data-dir "workflows/test-data/short-reads")

(defn- read-qc-run [wd & [state]]
  (let [doc (process/load-document "workflows/read-qc/read-qc.cwl")
        job (:job (in/build-job doc {} {:args ["--samples" "samplesheet.csv"] :cwd data-dir}))]
    (process/run-loaded doc job (cond-> {:workdir wd} state (assoc :fleur.events/state state)))))

(defn- events-file [wd]
  (let [[run] (.listFiles (hist/runs-dir wd))]
    (hist/events-file wd (.getName ^java.io.File run))))

(deftest run-records-events-test
  (testing "a run writes events.jsonl, and replaying it rebuilds the live state"
    (let [wd (temp-dir)
          state (atom (ev/initial-state))
          _ (read-qc-run wd state)
          f (events-file wd)
          live @state
          replayed (ev/replay f)]
      (is (= live replayed))
      (is (= :succeeded (get-in live [:run :status])))
      (is (= {:steps-total 2 :steps-done 2 :tasks-executed 5}
             (select-keys (:counts live) [:steps-total :steps-done :tasks-executed])))
      (is (= {:n 4 :done 4} (select-keys (get-in live [:steps "stats" :scatter]) [:n :done])))
      (is (= #{["stats" 0] ["stats" 1] ["stats" 2] ["stats" 3] ["report"]}
             (set (map :path (vals (:tasks live))))))
      (is (every? #(= :succeeded (:status %)) (vals (:tasks live))))
      (testing "the local executor reports each task's start after admission (task-running)"
        (let [es (ev/read-events f)
              idx (fn [e wd] (first (keep-indexed (fn [i x] (when (and (= e (:event x))
                                                                       (= wd (get-in x [:data :workdir])))
                                                              i))
                                                  es)))]
          (doseq [wd (keys (:tasks live))]
            (is (< (idx "task-start" wd) (idx "task-running" wd) (idx "task-done" wd)) wd))))))
  (testing "a resumed run records its tasks as cached"
    (let [wd (temp-dir)
          _ (read-qc-run wd)
          state (atom (ev/initial-state))
          doc (process/load-document "workflows/read-qc/read-qc.cwl")
          job (:job (in/build-job doc {} {:args ["--samples" "samplesheet.csv"] :cwd data-dir}))
          _ (process/run-loaded doc job {:workdir wd :resume true :fleur.events/state state})]
      (is (= 5 (get-in @state [:counts :tasks-cached])))
      (is (= 0 (get-in @state [:counts :tasks-executed])))
      (is (some? (get-in @state [:run :resumed-from]))))))

(deftest failed-run-test
  (testing "a failing tool: the task is failed and the run records the error"
    (let [wd (temp-dir)
          state (atom (ev/initial-state))
          tool {:class "CommandLineTool" :baseCommand ["sh" "-c" "exit 3"] :inputs {} :outputs {}}]
      (is (thrown? Exception (process/run tool {} {:workdir wd :fleur.events/state state})))
      (let [st @state
            [task] (vals (:tasks st))]
        (is (= :failed (get-in st [:run :status])))
        (is (str/includes? (get-in st [:run :error]) "exit"))
        (is (= [:failed 3] ((juxt :status :exit) task)))
        (is (= 1 (get-in st [:counts :tasks-failed])))
        (is (= st (ev/replay (events-file wd))))))))

(deftest concurrent-runs-test
  (testing "two runs in one JVM keep separate states and event files"
    (let [wds [(temp-dir) (temp-dir)]
          states [(atom (ev/initial-state)) (atom (ev/initial-state))]
          futs (mapv (fn [wd st] (future (read-qc-run wd st))) wds states)]
      (run! deref futs)
      (doseq [[wd st] (map vector wds states)]
        (is (= 5 (get-in @st [:counts :tasks-executed])))
        (is (= 2 (get-in @st [:counts :steps-done])))
        (is (every? #(str/starts-with? % wd) (keys (:tasks @st))) "only this run's tasks")
        (is (= @st (ev/replay (events-file wd))))))))
