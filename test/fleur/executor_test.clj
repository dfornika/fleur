(ns fleur.executor-test
  "Tests for the local executor: running .command.run, cores/RAM admission,
   clamping, cancellation and time limits."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [taoensso.telemere :as t]
            [fleur.executor :as ex]
            [fleur.executor.local :as local]
            [fleur.workdir :as wd])
  (:import [java.util.concurrent CancellationException TimeUnit]))

(def ^:private workdir (delay (wd/create-temp-workdir)))

(defn- make-task
  "Prepare a work dir and wrapper for a task running `argv`."
  [argv & {:as extra}]
  (let [hash (format "%032x" (BigInteger. 1 (.getBytes (str (random-uuid)) "UTF-8")))
        hash (subs hash 0 32)
        dir (wd/prepare-dir! (wd/task-dir @workdir hash))
        task (merge {:id hash :hash hash :label (first argv) :dir dir :argv argv
                     :env {} :resources {:cores 1 :ram 0}}
                    extra)]
    (wd/write! task nil)
    task))

(defn- result [fut] (.get fut 30 TimeUnit/SECONDS))

(deftest run-task-test
  (let [exr (local/make-executor {:max-cores 2 :max-ram 1024})]
    (try
      (testing "a task runs its wrapper and reports exit code, timings and dir"
        (let [task (make-task ["sh" "-c" "echo hello; exit 3"])
              r (result (ex/submit! exr task))]
          (is (= 3 (:exit r)))
          (is (= (:id task) (:task-id r)))
          (is (= (:dir task) (:dir r)))
          (is (<= (:start-ms r) (:end-ms r)))
          (is (false? (:timed-out? r)))
          (is (= "hello" (str/trim (slurp (wd/path (:dir task) :stdout)))))))
      (finally (ex/shutdown! exr)))))

(defn- sleeper [secs]
  (make-task ["sh" "-c" (str "sleep " secs)]))

(defn- overlap? [a b]
  (and (< (:start-ms a) (:end-ms b)) (< (:start-ms b) (:end-ms a))))

(deftest admission-test
  (testing "with a 1-core budget, two 1-core tasks run one after the other"
    (let [exr (local/make-executor {:max-cores 1 :max-ram 1024})]
      (try
        (let [[a b] (mapv #(ex/submit! exr %) [(sleeper 0.4) (sleeper 0.4)])
              [ra rb] [(result a) (result b)]]
          (is (not (overlap? ra rb))))
        (finally (ex/shutdown! exr)))))
  (testing "with a 2-core budget they overlap"
    (let [exr (local/make-executor {:max-cores 2 :max-ram 1024})]
      (try
        (let [[a b] (mapv #(ex/submit! exr %) [(sleeper 0.5) (sleeper 0.5)])]
          (is (overlap? (result a) (result b))))
        (finally (ex/shutdown! exr)))))
  (testing "RAM is budgeted too"
    (let [exr (local/make-executor {:max-cores 4 :max-ram 1000})]
      (try
        (let [mk #(assoc-in (sleeper 0.4) [:resources :ram] 600)
              [a b] (mapv #(ex/submit! exr %) [(mk) (mk)])]
          (is (not (overlap? (result a) (result b)))))
        (finally (ex/shutdown! exr))))))

(deftest clamp-test
  (testing "a request larger than the whole budget is clamped (with a warning), not deadlocked"
    (let [exr (local/make-executor {:max-cores 2 :max-ram 100})]
      (try
        (let [task (assoc (make-task ["true"]) :resources {:cores 64 :ram 4096})
              {:keys [value signals]} (t/with-signals (result (ex/submit! exr task)))]
          (is (= 0 (:exit value)))
          (is (some #(= :fleur.log/resources-clamped (:id %)) signals)))
        (finally (ex/shutdown! exr))))))

(deftest cancel-running-test
  (testing "cancelling a running task kills it and fails its future with a cancellation"
    (let [exr (local/make-executor {:max-cores 2 :max-ram 1024})]
      (try
        (let [task (sleeper 30)
              fut (ex/submit! exr task)
              t0 (System/currentTimeMillis)]
          (Thread/sleep 300)
          (ex/cancel! exr (:id task))
          (is (thrown? CancellationException (ex/await-result fut)))
          (is (< (- (System/currentTimeMillis) t0) 10000) "cancellation is prompt"))
        (finally (ex/shutdown! exr))))))

(deftest cancel-runs-kill-argv-test
  (testing "stopping a task runs its :kill-argv (e.g. docker rm -f) before killing the wrapper"
    (let [exr (local/make-executor {:max-cores 1 :max-ram 1024})]
      (try
        (let [marker (java.io.File/createTempFile "fleur-kill" ".marker")
              _ (.delete marker)
              task (assoc (sleeper 30) :kill-argv ["touch" (.getPath marker)])
              fut (ex/submit! exr task)]
          (Thread/sleep 300)
          (ex/cancel! exr (:id task))
          (is (thrown? CancellationException (ex/await-result fut)))
          (is (.exists marker)))
        (finally (ex/shutdown! exr))))))

(deftest cancel-queued-test
  (testing "a queued task can be cancelled without disturbing the running one"
    (let [exr (local/make-executor {:max-cores 1 :max-ram 1024})]
      (try
        (let [running (sleeper 1)
              queued (make-task ["sh" "-c" "echo ran > marker"])
              f1 (ex/submit! exr running)
              ;; admission order between virtual threads isn't guaranteed:
              ;; let the first task take the only core before queueing
              _ (Thread/sleep 300)
              f2 (ex/submit! exr queued)]
          (ex/cancel! exr (:id queued))
          (is (thrown? CancellationException (ex/await-result f2)))
          (is (= 0 (:exit (result f1))))
          (Thread/sleep 200)
          (is (not (.exists (clojure.java.io/file (:dir queued) "out" "marker")))
              "the cancelled task never ran"))
        (finally (ex/shutdown! exr))))))

(deftest time-limit-test
  (testing "a task exceeding its :time-limit is killed and marked timed out"
    (let [exr (local/make-executor {:max-cores 1 :max-ram 1024})]
      (try
        (let [task (assoc-in (sleeper 30) [:resources :time-limit] 1)
              t0 (System/currentTimeMillis)
              r (result (ex/submit! exr task))]
          (is (true? (:timed-out? r)))
          (is (< (- (System/currentTimeMillis) t0) 10000)))
        (finally (ex/shutdown! exr))))))
