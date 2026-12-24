(ns fleur.slurm-test
  "Tests for the SLURM executor against fake sbatch/squeue/sacct/scontrol/
   scancel shims (test/resources/fake-slurm/), which run each job script in
   the background and keep job state in a temp dir: submit/complete, failures,
   kills without .exitcode (OOM, TIMEOUT, NODE_FAIL), accounting fallbacks,
   cancellation, queue-size throttling, flaky squeue/sbatch and exit-code lag.
   Plus an end-to-end workflow with retries through the engine."
  (:require [clojure.test :refer [are deftest testing is]]
            [fleur.events :as events]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.capture :as capture]
            [fleur.config :as config]
            [fleur.executor :as ex]
            [fleur.executor.slurm :as slurm]
            [fleur.process :as process]
            [fleur.workdir :as wd])
  (:import [java.util.concurrent CancellationException TimeUnit]))

(def ^:private shim-dir (.getAbsolutePath (io/file "test/resources/fake-slurm")))

(defn- fake-commands [state-dir]
  (into {} (for [c [:sbatch :squeue :sacct :scancel :scontrol :sinfo]]
             [c ["env" (str "FAKE_SLURM_DIR=" state-dir) (str shim-dir "/" (name c))]])))

(defn- knob! [state-dir k v] (spit (io/file state-dir k) (str v)))

(defn- make-exr
  "A SLURM executor on the fakes, with fast polling. Returns [exr state-dir]."
  ([] (make-exr {}))
  ([cfg]
   (let [d (wd/create-temp-workdir)]
     (doseq [[k v] (:knobs cfg)] (knob! d k v))
     [(slurm/make-executor (merge {:commands (fake-commands d)
                                   :pollInterval 0.1
                                   :exitcodeReadTimeout 3.0
                                   :retry-backoff-ms 50
                                   :run-name "test_run"}
                                  (dissoc cfg :knobs)))
      d])))

(def ^:private workdir (delay (wd/create-temp-workdir)))

(defn- make-task [argv & {:as extra}]
  (let [hash (subs (str/replace (str (random-uuid) (random-uuid)) "-" "") 0 32)
        dir (wd/prepare-dir! (wd/task-dir @workdir hash))
        task (merge {:id hash :hash hash :label (str "step_" (subs hash 0 4)) :dir dir :argv argv
                     :env {} :resources {:cores 2 :ram 1000 :time-limit 600}}
                    extra)]
    (wd/write! task nil)
    task))

(defn- result [fut] (.get fut 30 TimeUnit/SECONDS))

(defn- lines [f] (if (.exists (io/file f)) (str/split-lines (slurp f)) []))

(deftest job-name-test
  (are [prefix label tag expected] (= expected (wd/slurm-job-name prefix label tag))
    nil     "per_sample/2/align"  "sampleC"        "align-sampleC"
    nil     "per_sample/2/call/1" "sampleC chr2"   "call-sampleC_chr2"
    nil     "per_sample/2/call/1" nil              "call-2-1"
    nil     "multiqc"             nil              "multiqc"
    "fleur" "per_sample/2/align"  "sampleC"        "fleur-align-sampleC"
    nil     ""                    nil              nil))

(deftest submit-complete-test
  (let [[exr d] (make-exr {:partition "short" :account "lab" :clusterOptions ["-C" "avx2"]})]
    (try
      (testing "a job runs, completes, and reports its exit code and job id"
        (let [task (make-task ["sh" "-c" "echo hello"] :executor-opts {:partition "bigmem" :qos "high"})
              r (result (ex/submit! exr task))
              script (slurp (io/file d "jobs" (str (:job-id r) ".script")))]
          (is (= 0 (:exit r)))
          (is (= "COMPLETED" (:state r)))
          (is (re-matches #"\d+" (:job-id r)))
          (is (nil? (:reason r)))
          (is (false? (:timed-out? r)))
          (is (= "hello" (str/trim (slurp (wd/path (:dir task) :stdout)))))
          (testing "the #SBATCH header"
            (is (str/starts-with? script "#!/bin/bash\n#SBATCH --job-name=step_"))
            (is (str/includes? script (str "#SBATCH --chdir=" (:dir task) "\n")))
            (is (str/includes? script "#SBATCH --cpus-per-task=2\n"))
            (is (str/includes? script "#SBATCH --mem=1000M\n"))
            (is (str/includes? script "#SBATCH --time=00:10:00\n"))
            (is (str/includes? script "#SBATCH --partition=bigmem\n") "step settings win")
            (is (str/includes? script "#SBATCH --account=lab\n"))
            (is (str/includes? script "#SBATCH --qos=high\n"))
            (is (str/includes? script "#SBATCH -C avx2\n")))
          (testing "the job id is recorded in .task.edn"
            (is (str/includes? (slurp (wd/path (:dir task) :task)) (str ":slurm-job-id \"" (:job-id r) "\""))))))
      (testing "a failing tool reports its exit code"
        (let [r (result (ex/submit! exr (make-task ["sh" "-c" "exit 3"])))]
          (is (= 3 (:exit r)))
          (is (= "FAILED" (:state r)))
          (is (nil? (:reason r)))))
      (finally (ex/shutdown! exr)))))

(def ^:private kill-job
  ;; kill the wrapper (.command.run) itself, as SLURM kills the whole job: the
  ;; tool's parent may be GNU time, not the wrapper
  (str "p=$PPID; while [ \"$p\" -gt 1 ] && ! grep -q command.run /proc/$p/cmdline; "
       "do p=$(ps -o ppid= -p $p | tr -d ' '); done; kill -9 $PPID $p"))

(defn- killer
  "A task whose wrapper is killed (no .exitcode), ending in SLURM `state`."
  [state]
  (make-task ["sh" "-c" (str "echo " state " > ../.fake-slurm-state; " kill-job)]))

(deftest killed-without-exitcode-test
  (let [[exr _] (make-exr)]
    (try
      (testing "OOM kill: no .exitcode, reason :oom, exit 137"
        (let [r (result (ex/submit! exr (killer "OUT_OF_MEMORY")))]
          (is (= :oom (:reason r)))
          (is (= 137 (:exit r)))
          (is (= "OUT_OF_MEMORY" (:state r)))))
      (testing "TIMEOUT: timed out"
        (let [r (result (ex/submit! exr (killer "TIMEOUT")))]
          (is (= :timeout (:reason r)))
          (is (true? (:timed-out? r)))))
      (testing "a bare FAILED with slurmstepd's memory-limit message in the job log: :oom, promptly"
        (let [t0 (System/currentTimeMillis)
              r (result (ex/submit! exr (make-task ["sh" "-c" (str "echo 'slurmstepd-n1: error: Exceeded job memory limit' >> ../.command.log; " kill-job)])))]
          (is (= :oom (:reason r)))
          (is (= "FAILED" (:state r)))
          (is (< (- (System/currentTimeMillis) t0) 2500) "no wait for exitcodeReadTimeout")))
      (testing "the wrapper's own time-limit guard: timed out to the second, SLURM --time as a backstop"
        (let [t0 (System/currentTimeMillis)
              task (make-task ["sleep" "30"] :resources {:cores 1 :ram 100 :time-limit 1}
                              :wrapper-time-limit 1)
              r (result (ex/submit! exr task))]
          (is (= :timeout (:reason r)))
          (is (true? (:timed-out? r)))
          (is (= 124 (:exit r)))
          (is (< (- (System/currentTimeMillis) t0) 8000))
          (is (str/includes? (slurp (wd/path (:dir task) :command-run)) "#SBATCH --time=00:02:00"))))
      (testing "NODE_FAIL and PREEMPTED"
        (is (= :node-fail (:reason (result (ex/submit! exr (killer "NODE_FAIL"))))))
        (is (= :preempted (:reason (result (ex/submit! exr (killer "PREEMPTED")))))))
      (finally (ex/shutdown! exr)))))

(deftest accounting-fallback-test
  (testing "jobs already gone from squeue: final state from sacct"
    (let [[exr _] (make-exr {:knobs {"min-job-age" 0}})]
      (try
        (is (= :oom (:reason (result (ex/submit! exr (killer "OUT_OF_MEMORY"))))))
        (is (= 0 (:exit (result (ex/submit! exr (make-task ["true"]))))))
        (finally (ex/shutdown! exr)))))
  (testing "no accounting storage: scontrol show job"
    (let [[exr _] (make-exr {:knobs {"min-job-age" 0 "sacct-disabled" ""}})]
      (try
        (is (= :node-fail (:reason (result (ex/submit! exr (killer "NODE_FAIL"))))))
        (finally (ex/shutdown! exr))))))

(deftest exitcode-lag-test
  (testing "a finished job whose .exitcode shows up late (NFS lag) is waited for"
    (let [[exr _] (make-exr {:knobs {"exitcode-lag" 1}})]
      (try
        (let [r (result (ex/submit! exr (make-task ["sh" "-c" "exit 4"])))]
          (is (= 4 (:exit r))))
        (finally (ex/shutdown! exr)))))
  (testing "... but not longer than exitcodeReadTimeout"
    (let [[exr _] (make-exr {:exitcodeReadTimeout 0.5 :knobs {"exitcode-lag" 5}})]
      (try
        (let [r (result (ex/submit! exr (make-task ["true"])))]
          (is (= :missing-exitcode (:reason r)))
          (is (= -1 (:exit r)))
          (is (str/includes? (:message r) "did not appear within")))
        (finally (ex/shutdown! exr))))))

(deftest cancel-test
  (let [[exr d] (make-exr {:queueSize 1})]
    (try
      (testing "cancelling a running job scancels it"
        (let [task (make-task ["sleep" "30"])
              fut (ex/submit! exr task)]
          (Thread/sleep 1000)
          (ex/cancel! exr (:id task))
          (is (thrown? CancellationException (ex/await-result fut)))
          (is (seq (lines (io/file d "scancel.log"))))
          (Thread/sleep 300)
          (is (not (.exists (io/file (wd/path (:dir task) :exitcode)))) "the job was killed")))
      (testing "cancelling a task waiting for a queue slot never submits it"
        (let [a (make-task ["sleep" "1"])
              b (make-task ["true"])
              fa (ex/submit! exr a)
              fb (ex/submit! exr b)
              _ (Thread/sleep 300)
              before (count (lines (io/file d "occupancy")))]
          (ex/cancel! exr (:id b))
          (is (thrown? CancellationException (ex/await-result fb)))
          (is (= 0 (:exit (result fa))))
          (Thread/sleep 300)
          (is (= before (count (lines (io/file d "occupancy")))) "b was never submitted")))
      (testing "shutdown! scancels everything in flight"
        (let [futs (mapv #(ex/submit! exr (make-task ["sleep" (str (+ 30 %))])) (range 2))]
          (Thread/sleep 800)
          (ex/shutdown! exr)
          (doseq [f futs] (is (thrown? CancellationException (ex/await-result f))))))
      (finally (ex/shutdown! exr)))))

(deftest queue-size-test
  (testing "at most queueSize jobs are in the queue at once"
    (let [[exr d] (make-exr {:queueSize 2})]
      (try
        (let [futs (mapv (fn [_] (ex/submit! exr (make-task ["sleep" "0.3"]))) (range 6))]
          (doseq [f futs] (is (= 0 (:exit (result f)))))
          (is (= 6 (count (lines (io/file d "occupancy")))))
          (is (every? #(<= (Long/parseLong %) 2) (lines (io/file d "occupancy")))))
        (finally (ex/shutdown! exr))))))

(deftest submit-rate-limit-test
  (testing "submitRateLimit spaces submissions"
    (let [[exr _] (make-exr {:submitRateLimit (config/parse-rate "4/1s")})]
      (try
        (let [t0 (System/currentTimeMillis)
              futs (mapv (fn [_] (ex/submit! exr (make-task ["true"]))) (range 4))]
          (doseq [f futs] (result f))
          (is (>= (- (System/currentTimeMillis) t0) 700) "4 jobs at 4/s take >= 0.75s to submit"))
        (finally (ex/shutdown! exr))))))

(deftest flaky-commands-test
  (testing "failing squeue polls are tolerated (and warned about)"
    (let [[exr d] (make-exr {:poll-warn-after 1 :knobs {"squeue-fail-every" 2}})]
      (try
        (is (= [0 0 0] (mapv #(:exit (result %))
                             (mapv (fn [_] (ex/submit! exr (make-task ["sleep" "0.5"]))) (range 3)))))
        (is (>= (Long/parseLong (str/trim (slurp (io/file d "squeue-calls")))) 2)
            "squeue failed at least once along the way")
        (finally (ex/shutdown! exr)))))
  (testing "a failing sbatch is retried"
    (let [[exr _] (make-exr {:knobs {"sbatch-fail-first" 2}})]
      (try
        (is (= 0 (:exit (result (ex/submit! exr (make-task ["true"]))))))
        (finally (ex/shutdown! exr)))))
  (testing "a persistently failing sbatch fails the task with sbatch's message"
    (let [[exr _] (make-exr {:submit-retries 2 :knobs {"sbatch-fail-first" 99}})]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sbatch failed.*Socket timed out"
                              (ex/await-result (ex/submit! exr (make-task ["true"])))))
        (finally (ex/shutdown! exr))))))

(deftest permanent-sbatch-error-test
  (testing "a permanent sbatch error (invalid partition) fails at once, naming the options"
    (let [[exr d] (make-exr {:submit-retries 5 :partition "bigmem"
                             :knobs {"sbatch-fail-first" 99
                                     "sbatch-fail-message" "sbatch: error: Batch job submission failed: Invalid partition name specified"}})]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid partition.*partition=bigmem.*steps"
                              (ex/await-result (ex/submit! exr (make-task ["true"])))))
        (is (= "1" (str/trim (slurp (io/file d "submissions")))) "not retried")
        (finally (ex/shutdown! exr)))))
  (testing "classification"
    (is (slurm/permanent-sbatch-error? "sbatch: error: Batch job submission failed: Invalid account or account/partition combination specified"))
    (is (slurm/permanent-sbatch-error? "Requested node configuration is not available"))
    (is (not (slurm/permanent-sbatch-error? "Socket timed out on send/recv operation")))
    (is (not (slurm/permanent-sbatch-error? "QOSMaxSubmitJobPerUserLimit")))))

(deftest preflight-test
  (let [d (wd/create-temp-workdir)
        cfg {:commands (fake-commands d)}]
    (knob! d "partitions" "prod debug")
    (testing "known partitions pass"
      (is (nil? (slurm/preflight! cfg [["prod" "slurm.partition"] ["debug" "steps.\"x\""]]))))
    (testing "an unknown partition is reported with where it came from"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"partition \"bigmem\" \(from steps.\"sort\*\"\) does not exist.*available: debug, prod"
                            (slurm/preflight! cfg [["prod" "slurm.partition"] ["bigmem" "steps.\"sort*\""]]))))
    (testing "no check when sinfo is unavailable"
      (knob! d "sinfo-fail" "1")
      (is (nil? (slurm/preflight! cfg [["bigmem" "slurm.partition"]]))))))

(deftest parse-test
  (is (= {"12" "RUNNING" "13" "PENDING" "14" "CANCELLED"}
         (slurm/parse-squeue "12 RUNNING\n13 PENDING\n 14 CANCELLED+\n")))
  (is (= {"12" {:state "OUT_OF_MEMORY" :exit 137} "13" {:state "CANCELLED" :exit 143}
          "14" {:state "FAILED" :exit 2}}
         (slurm/parse-sacct "12|OUT_OF_MEMORY|0:9\n12.batch|OUT_OF_MEMORY|0:9\n13|CANCELLED by 1000|0:15\n14|FAILED|2:0\n")))
  (is (= :timeout (slurm/stepd-kill-reason "slurmstepd: error: *** JOB 5 ON n1 CANCELLED AT 2026-01-01T00:00:00 DUE TO TIME LIMIT ***")))
  (is (nil? (slurm/stepd-kill-reason "all good")))
  (is (= {:state "TIMEOUT" :exit 143}
         (slurm/parse-scontrol "JobId=5 JobName=x JobState=TIMEOUT Reason=TimeLimit ExitCode=0:15"))))

;;; ---------------------------------------------------------------------------
;;; End to end through the engine
;;; ---------------------------------------------------------------------------

(def ^:private scatter-wf
  {:class "Workflow"
   :requirements [{:class "ScatterFeatureRequirement"} {:class "InlineJavascriptRequirement"}]
   :inputs {:xs {:type {:type "array" :items "string"}}
            :marker {:type "string"}}
   :outputs {:out {:type {:type "array" :items "string"} :outputSource "shout/out"}}
   :steps {:shout {:in {:x "xs" :marker "marker"}
                   :scatter "x"
                   :out ["out"]
                   :run {:class "CommandLineTool"
                         :baseCommand ["sh" "-c"]
                         ;; job "b" is OOM-killed once (wrapper dies, SLURM says
                         ;; OUT_OF_MEMORY), then succeeds
                         :arguments [{:position 0
                                      :valueFrom "if [ \"$1\" = b ] && [ ! -e \"$2\" ]; then touch \"$2\"; echo OUT_OF_MEMORY > ../.fake-slurm-state; kill -9 $PPID; fi; echo $1 | tr a-z A-Z"}
                                     {:position 1 :valueFrom "sh"}]
                         :stdout "o.txt"
                         :inputs {:x {:type "string" :inputBinding {:position 2}}
                                  :marker {:type "string" :inputBinding {:position 3}}}
                         :outputs {:out {:type "string"
                                         :outputBinding {:glob "o.txt" :loadContents true
                                                         :outputEval "$(self[0].contents.trim())"}}}}}}})

(deftest workflow-on-fake-slurm-test
  (testing "a scatter workflow runs on SLURM; an OOM-killed job is retried with more memory"
    (let [state-dir (wd/create-temp-workdir)
          workdir (wd/create-temp-workdir)
          cfg (config/validate {"executor" "slurm"
                                "retry" {"maxRetries" 1}
                                "steps" {"shout" {"mem" "500M"}}})
          cfg (assoc cfg :slurm {:commands (fake-commands state-dir) :pollInterval 0.1
                                 :exitcodeReadTimeout 3.0})
          state (atom (events/initial-state))
          {:keys [value signals]}
          (capture/with-signals
            (process/run scatter-wf {:xs ["a" "b" "c"] :marker (str workdir "/marker")}
                         {:workdir workdir :config cfg :fleur.events/state state}))
          retry (first (filter #(= :fleur.log/task-retry (:id %)) signals))
          scripts (map slurp (filter #(str/ends-with? (.getName %) ".script")
                                     (.listFiles (io/file state-dir "jobs"))))]
      (is (= ["A" "B" "C"] (get-in value [:boundOutputs :out])))
      (is (= :oom (get-in retry [:data :reason])))
      (is (= 4 (count scripts)) "3 jobs + 1 retry")
      (is (= 1 (count (filter #(str/includes? % "--mem=1000M") scripts))) "the retry got 2x memory")
      (is (= 3 (count (filter #(str/includes? % "--mem=500M") scripts))))
      (is (some #(and (= :fleur.log/run-start (:id %)) (= :slurm (get-in % [:data :executor]))) signals))
      (testing "job events from the executor's own threads reach the run state"
        (let [tasks (vals (:tasks @state))]
          (is (= 4 (count tasks)))
          (is (every? :job-id tasks) "every task has its SLURM job id")
          (is (= {:succeeded 3 :retried 1} (frequencies (map :status tasks))))
          (is (= :oom (:reason (first (filter #(= :retried (:status %)) tasks))))))))))
