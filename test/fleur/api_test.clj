(ns fleur.api-test
  (:require [clojure.datafy :as d]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.events :as ev]
            [fleur.history :as hist]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-api" (make-array java.nio.file.attribute.FileAttribute 0))))

(def read-qc "workflows/read-qc/read-qc.cwl")
(def sheet-args ["--samples" "workflows/test-data/short-reads/samplesheet.csv"])

(defn- nav-in
  "Navigate `v` along `ks` the way Portal does: `(nav coll k (get coll k))`."
  [v ks]
  (reduce (fn [coll k] (d/nav coll k (get coll k))) v ks))

(defn- wait-for [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 25) (recur))))))

(deftest run-handle-test
  (let [wd (temp-dir)
        h (api/run! read-qc sheet-args {:workdir wd :no-config true})
        live (api/live h)
        out (api/result h 120000)]
    (testing "run! returns a handle; result is the output object"
      (is (api/handle? h))
      (is (= #{:report :sample_stats :passed_samples} (set (keys out))))
      (is (api/done? h))
      (is (= :succeeded (api/status h)))
      (is (nil? (api/error h)))
      (is (re-find #"#fleur/run\[\w+ succeeded 5 executed, 0 cached\]" (pr-str h))))
    (testing "the state is the fleur.events state, matching events.jsonl"
      (is (= (api/state h) (ev/replay (hist/events-file wd (api/run-id h)))))
      (is (= 5 (get-in @h [:counts :tasks-executed]))))
    (testing "the live atom followed the run to its final state"
      (is (instance? clojure.lang.Atom live))
      (is (= :succeeded (get-in @live [:run :status]))))
    (testing "navigation: run -> step -> its tasks -> a task's files -> contents"
      (let [step (nav-in @h [:steps "stats"])
            dir (some (fn [[k t]] (when (= ["stats" 0] (:path t)) k)) (:tasks step))
            task (nav-in step [:tasks dir])]
        (is (= 4 (count (:tasks step))))
        (is (= {:n 4 :done 4} (select-keys (:scatter step) [:n :done])))
        (is (= ["stats" 0] (:path task)))
        (is (str/includes? (nav-in task [:files :command.sh]) "fastq_stats.py"))
        (is (contains? (nav-in task [:files :out]) "sampleA.stats.json"))
        (is (= "sampleA" (:id (nav-in task [:files :out "sampleA.stats.json"]))) "JSON opens as data")))
    (testing "provenance: task input/output files; an input navigates to its producer"
      (let [report (nav-in @h [:tasks (last (:task-order (api/state h)))])
            [in0] (:inputs report)
            producer (d/nav (:inputs report) 0 in0)]
        (is (= "report" (:label report)))
        (is (= 4 (count (:inputs report))))
        (is (every? #(str/starts-with? (:checksum %) "sha1$") (:inputs report)))
        (is (= ["qc_report.tsv"] (map #(last (str/split (:path %) #"/")) (:outputs report))))
        (is (= ["stats" 0] (:path producer)))
        (is (some #(= (:path in0) (:path %)) (:outputs producer)))))
    (testing "resource usage measured by GNU time"
      (when (.canExecute (java.io.File. "/usr/bin/time"))
        (is (every? #(pos? (get-in % [:usage :max-rss-kib] 0)) (vals (:tasks (api/state h)))))))
    (testing "the run's own files"
      (is (= #{:run.edn :inputs.json :events.jsonl} (set (keys (:files @h)))))
      (is (= 4 (count (:samples (api/inputs h))))))
    (testing "timeline: events, states and state-at"
      (let [evs (api/events h)
            sts (vec (api/states h))]
        (is (= (count evs) (count sts)))
        (is (= (api/state h) (peek sts)))
        (is (= :running (get-in (api/state-at h 1) [:run :status])))
        (is (= (peek sts) (dissoc (api/state-at h (java.util.Date.)) :files)))
        (is (< (count (:tasks (api/state-at h (quot (count evs) 2)))) 5))))
    (testing "history: runs and load-run rebuild the same state"
      (let [[r] (api/runs wd)
            old (api/load-run wd (:name r))]
        (is (= (api/run-id h) (:run-id r)))
        (is (= :succeeded (:status r)))
        (is (= (api/state h) (api/state old)))
        (is (= :succeeded (api/status old)))
        (is (= (set (keys out)) (set (keys (api/result old)))) "a past run's result comes from the event log")
        (is (= (get-in @h [:counts]) (:counts (d/nav (api/runs wd) 0 r))))))
    (testing "a resumed run through the API: every task cached"
      (let [h2 (api/run! read-qc sheet-args {:workdir wd :no-config true :resume true})]
        (api/result h2 120000)
        (is (= 5 (get-in @h2 [:counts :tasks-cached])))
        (is (every? :outputs (vals (:tasks (api/state h2)))) "cached tasks list their outputs")))))

(def sleep-tool
  {:class "CommandLineTool" :baseCommand ["sleep" "30"] :inputs {} :outputs {}})

(deftest cancel-test
  (testing "cancel! kills the in-flight task; the run ends :cancelled"
    (let [wd (temp-dir)
          t0 (System/currentTimeMillis)
          h (api/run! sleep-tool {} {:workdir wd :no-config true})]
      (is (wait-for #(seq (:tasks (api/state h))) 20000))
      (Thread/sleep 300)
      (api/cancel! h)
      (is (thrown? Exception (api/result h 20000)))
      (is (< (- (System/currentTimeMillis) t0) 20000) "did not wait for sleep 30")
      (is (= :cancelled (api/status h)))
      (is (= #{:cancelled} (set (map :status (vals (:tasks (api/state h)))))))
      (is (= :cancelled (:status (first (api/runs wd)))) "run.edn says so too")
      (is (= (api/state h) (ev/replay (hist/events-file wd (api/run-id h)))))))
  (testing "a cancel before the run starts is honored when it does"
    (let [wd (temp-dir)
          h (api/cancel! (api/run! sleep-tool {} {:workdir wd :no-config true}))]
      (is (thrown? Exception (api/result h 20000)))
      (is (= :cancelled (api/status h)))
      (is (empty? (:tasks (api/state h)))))))

(deftest errors-test
  (testing "a document that does not load: the handle reports the failure"
    (let [h (api/run! "does/not/exist.cwl" {} {:workdir (temp-dir) :no-config true})]
      (is (thrown? Exception (api/result h 20000)))
      (is (= :failed (api/status h)))
      (is (some? (api/error h)))))
  (testing "a samplesheet passed as a job file explains itself"
    (let [h (api/run! read-qc "workflows/test-data/short-reads/samplesheet.csv"
                      {:workdir (temp-dir) :no-config true})]
      (is (thrown-with-msg? Exception #"not a job file.*--samples" (api/result h 60000)))))
  (testing "load-run of an unknown run"
    (is (thrown-with-msg? Exception #"no run" (api/load-run (temp-dir) "nope")))))

(def demo "workflows/demo/demo.cwl")

(deftest navigation-links-test
  (let [wd (temp-dir)
        h1 (api/run! demo {:n 2 :min_secs 0 :max_secs 0 :regions 2}
                     {:workdir wd :no-config true :outdir (str wd "/out")})
        _ (api/result h1 120000)
        h2 (api/rerun! h1)
        _ (api/result h2 120000)
        name-of #(get-in (api/state %) [:run :name])]
    (doseq [[what h status] [["an executed run" h1 :succeeded] ["a resumed run" h2 :cached]]]
      (testing (str what ": a published output -> the task that made it -> back to the samples")
        (let [joint (api/nav-in h [:run :outputs :cohort])
              merge (api/nav-in joint [:inputs 1])]
          (is (= ["joint" status] ((juxt :label :status) joint)))
          (is (= ["per_sample/0/merge (sample001)" "per_sample/1/merge (sample002)"] (map :from (:inputs joint))))
          (is (= "per_sample/1/merge" (:label merge)))
          (is (= merge (first (filter #(= "per_sample/1/merge" (:label %)) (api/tasks h))))
              "a task view is the same however it is reached")
          (is (= merge (let [e (get-in joint [:inputs 1])] (d/nav e :from (:from e)))))
          (is (= ["joint"] (get-in merge [:outputs 0 :read-by])))
          (is (= joint (api/nav-in (get-in merge [:outputs 0]) [:read-by 0])))
          (is (string? (api/nav-in (get-in merge [:outputs 0]) [:path])) "an entry's path leads to the contents"))))
    (testing "outputs in an array, and one that is null"
      (is (= "per_sample/1/merge" (:label (api/nav-in h1 [:run :outputs :calls 1]))))
      (is (nil? (api/nav-in h1 [:run :outputs :annotated]))))
    (testing "between runs"
      (is (= (name-of h1) (get-in (api/nav-in h2 [:run :resumed-from]) [:run :name])))
      (is (= [(name-of h2)] (:reruns (api/nav-in h1 [:run]))))
      (is (= (name-of h2) (get-in (api/nav-in h1 [:run :reruns 0]) [:run :name])))
      (let [t (api/task h2 "joint")]
        (is (= :succeeded (:status (api/nav-in t [:resumed-from]))) "a cached task -> the task that ran")))
    (testing "a task -> its step; a step or task -> its CWL source"
      (let [t (api/task h1 "align:sample001")]
        (is (= "align" (:name (api/nav-in t [:step]))))
        (is (str/ends-with? (get-in t [:source :workflow]) "demo/sample.cwl"))
        (is (= "work.cwl" (get-in t [:source :step :run])))
        (is (= "CommandLineTool" (:class (api/nav-in t [:source :run]))))
        (is (= "Workflow" (:class (api/nav-in t [:source :workflow])))))
      (is (= "ExpressionTool" (get-in (api/nav-in h1 [:steps "samples"]) [:source :run :class])) "an inline tool"))
    (testing "the run's document, inputs and event log"
      (is (= "Workflow" (:class (api/nav-in h1 [:run :document]))))
      (is (= 2 (get-in (api/nav-in h1 [:run]) [:inputs :n])))
      (is (= (map :event (api/events h1)) (map :event (api/nav-in h1 [:files :events.jsonl])))))
    (testing "dead ends are nil: a missing key, a run that has gone"
      (is (nil? (api/nav-in h2 [:run :nope :deeper])))
      (is (nil? (api/nav-in (api/state-view (assoc-in (api/state h2) [:run :workdir] (temp-dir)))
                            [:run :resumed-from]))))))
