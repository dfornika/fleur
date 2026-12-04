(ns fleur.config-test
  "Tests for run configuration: value parsing, validation messages, merging,
   profiles, per-step settings and the retry policy (incl. an end-to-end retry
   with memory escalation on the local executor)."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.command-line-tool :as clt]
            [fleur.config :as config]
            [fleur.workdir :as wd]
            [taoensso.telemere :as t]))

(deftest parse-values-test
  (testing "sizes (MiB)"
    (is (= 512 (config/parse-size "512M")))
    (is (= 32768 (config/parse-size "32G")))
    (is (= 32768 (config/parse-size "32 GB")))
    (is (= 1536 (config/parse-size "1.5G")))
    (is (= 100 (config/parse-size 100)))
    (is (= (* 2 1024 1024) (config/parse-size "2T")))
    (is (nil? (config/parse-size "lots")))
    (is (nil? (config/parse-size -1))))
  (testing "durations (seconds)"
    (is (= 14400.0 (config/parse-duration "4h")))
    (is (= 9000.0 (config/parse-duration "2h30m")))
    (is (= 90.0 (config/parse-duration "90s")))
    (is (= 86400.0 (config/parse-duration "1d")))
    (is (= 3600.0 (config/parse-duration "01:00:00")))
    (is (= 93600.0 (config/parse-duration "1-02:00:00")))
    (is (= 0.5 (config/parse-duration "500ms")))
    (is (nil? (config/parse-duration "soon")))
    (is (nil? (config/parse-duration "4h junk"))))
  (testing "rates"
    (is (= {:n 10.0 :per-secs 1.0} (config/parse-rate "10/1s")))
    (is (= {:n 50.0 :per-secs 120.0} (config/parse-rate "50/2min")))
    (is (= {:n 5.0 :per-secs 1.0} (config/parse-rate "5/s")))
    (is (= {:n 2.0 :per-secs 1.0} (config/parse-rate 2)))
    (is (nil? (config/parse-rate "fast")))))

(deftest validate-test
  (testing "a full config normalizes"
    (let [cfg (config/validate
               {"executor" "slurm"
                "slurm" {"partition" "short" "queueSize" 50 "clusterOptions" "--constraint=avx2 --exclusive"
                         "submitRateLimit" "10/1min" "pollInterval" "15s"}
                "container" {"engine" "apptainer"
                             "apptainer" {"cacheDir" "/scratch/sif" "runOptions" ["--writable-tmpfs"]}}
                "retry" {"maxRetries" 2 "retryOn" ["oom" 1 "TIMEOUT"] "memoryFactor" 2}
                "steps" {"align*" {"cpus" 8 "mem" "32G" "time" "4h" "partition" "bigmem"}
                         "wf/sort" {"mem" 4096}}})]
      (is (= :slurm (:executor cfg)))
      (is (= ["--constraint=avx2" "--exclusive"] (get-in cfg [:slurm :clusterOptions])))
      (is (= {:n 10.0 :per-secs 60.0} (get-in cfg [:slurm :submitRateLimit])))
      (is (= 15.0 (get-in cfg [:slurm :pollInterval])))
      (is (= :apptainer (get-in cfg [:container :engine])))
      (is (= [:oom 1 :timeout] (get-in cfg [:retry :retryOn])))
      (is (= [["align*" {:cpus 8 :mem 32768 :time 14400.0 :partition "bigmem"}]
              ["wf/sort" {:mem 4096}]]
             (:steps cfg)))))
  (testing "every problem is reported, with key paths and did-you-mean hints"
    (let [e (try (config/validate {"slurm" {"partiton" "x" "queueSize" 0}
                                   "executer" "slurm"
                                   "container" {"engine" "podman"}
                                   "steps" {"a" {"mem" "lots"}}
                                   "retry" {"retryOn" ["sometimes"]}}
                                  "fleur.yml")
                 nil
                 (catch clojure.lang.ExceptionInfo e e))
          msg (ex-message e)]
      (is (some? e))
      (is (str/includes? msg "fleur.yml"))
      (is (str/includes? msg "unknown key 'slurm.partiton' (did you mean 'partition'?)"))
      (is (str/includes? msg "slurm.queueSize: expected a positive integer, got 0"))
      (is (str/includes? msg "unknown key 'executer' (did you mean 'executor'?)"))
      (is (str/includes? msg "container.engine: expected one of"))
      (is (str/includes? msg "steps.a.mem: expected a memory size"))
      (is (str/includes? msg "retry.retryOn: expected a list of exit codes"))
      (is (= 6 (count (:errors (ex-data e))))))))

(defn- write-yaml [dir name content]
  (let [f (io/file dir name)]
    (io/make-parents f)
    (spit f content)
    (.getPath f)))

(deftest load-merge-profiles-test
  (let [dir (wd/create-temp-workdir)
        a (write-yaml dir "a.yml" (str "executor: local\n"
                                       "slurm: {partition: short, queueSize: 10}\n"
                                       "steps:\n  'align*': {cpus: 4}\n  sort: {mem: 1G}\n"
                                       "profiles:\n"
                                       "  cluster:\n    executor: slurm\n    container: {engine: apptainer}\n"
                                       "  big:\n    steps:\n      'align*': {mem: 64G}\n"))
        b (write-yaml dir "b.yml" (str "slurm: {queueSize: 20}\n"
                                       "steps:\n  'align*': {cpus: 8}\n  index: {cpus: 2}\n"))]
    (testing "later files override earlier ones (deep merge; step globs merge in place)"
      (let [cfg (config/load-config {:implicit? false :files [a b]})]
        (is (= :local (:executor cfg)))
        (is (= {:partition "short" :queueSize 20} (:slurm cfg)))
        (is (= [["align*" {:cpus 8}] ["sort" {:mem 1024}] ["index" {:cpus 2}]] (:steps cfg)))
        (is (= [a b] (:sources cfg)))))
    (testing "profiles apply in order on top of the base"
      (let [cfg (config/load-config {:implicit? false :files [a b] :profiles "cluster,big"})]
        (is (= :slurm (:executor cfg)))
        (is (= :apptainer (get-in cfg [:container :engine])))
        (is (= {:cpus 8 :mem 65536} (second (first (:steps cfg)))))
        (is (= ["cluster" "big"] (:profiles-applied cfg)))
        (is (not (contains? cfg :profiles)))))
    (testing "an unknown profile is an error naming the defined ones"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown profile 'gpu'.*big, cluster"
                            (config/load-config {:implicit? false :files [a] :profiles ["gpu"]}))))
    (testing "fleur.yml in the given directory is read implicitly"
      (write-yaml dir "fleur.yml" "executor: slurm\n")
      (is (= :slurm (:executor (config/load-config {:cwd dir})))))
    (testing "a YAML syntax error names the file"
      (let [bad (write-yaml dir "bad.yml" "executor: [unclosed\n")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot parse config .*bad.yml"
                              (config/load-config {:implicit? false :files [bad]})))))
    (testing "a missing -c file is an error"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"config file not found"
                            (config/load-config {:implicit? false :files [(str dir "/nope.yml")]}))))))

(deftest step-settings-test
  (let [cfg (config/validate {"steps" {"*" {"time" "1h"}
                                       "align*" {"cpus" 8 "mem" "32G"}
                                       "wf/align_reads" {"mem" "64G"}
                                       "sort?" {"cpus" 2}}})]
    (testing "globs match the innermost step name, the step path and the label; later globs win"
      (is (= {:time 3600.0 :cpus 8 :mem 65536}
             (config/step-settings cfg "wf/align_reads/3" ["wf" "align_reads" 3])))
      (is (= {:time 3600.0 :cpus 8 :mem 32768}
             (config/step-settings cfg "align" ["align"])))
      (is (= {:time 3600.0 :cpus 2} (config/step-settings cfg "sort1" ["sort1"])))
      (is (= {:time 3600.0} (config/step-settings cfg "sort12" ["sort12"]))))
    (testing "no steps section: nothing applies"
      (is (= {} (config/step-settings {} "x" ["x"]))))))

(deftest retry-policy-test
  (let [policy (config/retry-policy {:retry {:maxRetries 2}} {})]
    (testing "defaults: infrastructure failures are retried"
      (is (config/retryable? policy {:exit 137 :reason :oom}))
      (is (config/retryable? policy {:exit 137}) "exit 137 counts as an OOM kill")
      (is (config/retryable? policy {:exit nil :reason :timeout}))
      (is (config/retryable? policy {:exit 1 :reason :node-fail}))
      (is (not (config/retryable? policy {:exit 1}))))
    (testing "exit codes and `any`"
      (is (config/retryable? {:retryOn [3]} {:exit 3}))
      (is (not (config/retryable? {:retryOn [3]} {:exit 4})))
      (is (config/retryable? {:retryOn [:any]} {:exit 4})))
    (testing "step settings override the global policy"
      (is (= 5 (:maxRetries (config/retry-policy {:retry {:maxRetries 1}} {:maxRetries 5})))))))

(def ^:private flaky-tool
  "Fails with exit 137 (like an OOM kill) until a marker exists; prints
   runtime.ram when it succeeds."
  {:class "CommandLineTool"
   :requirements [{:class "ResourceRequirement" :ramMin 100}]
   :baseCommand ["sh" "-c"]
   :arguments [{:valueFrom "if [ -e \"$1\" ]; then echo ram=$2; else touch \"$1\"; exit 137; fi"
                :position 0}
               {:valueFrom "sh" :position 1}]
   :stdout "out.txt"
   :inputs {:marker {:type "string" :inputBinding {:position 2}}
            :ram {:type "string" :default "$(runtime.ram)"
                  :inputBinding {:position 3 :valueFrom "$(runtime.ram)"}}}
   :outputs {:o {:type "File" :outputBinding {:glob "out.txt"}}}})

(deftest retry-end-to-end-test
  (let [workdir (wd/create-temp-workdir)
        marker (str workdir "/marker")]
    (testing "an OOM-like failure is retried in a new work dir with doubled memory"
      (let [{:keys [value signals]}
            (t/with-signals
              (clt/run flaky-tool {:marker marker}
                       {:workdir workdir
                        :config (config/validate {"retry" {"maxRetries" 2}})}))
            retries (filter #(= :fleur.log/task-retry (:id %)) signals)]
        (is (= "ram=200" (str/trim (slurp (get-in value [:boundOutputs :o :path])))))
        (is (= 2 (get-in value [:task :attempt])))
        (is (= 200 (get-in value [:task :resources :ram])))
        (is (= 1 (count retries)))
        (is (= :oom (get-in (first retries) [:data :reason])))
        (is (.exists (io/file (get-in (first retries) [:data :workdir]) ".exitcode"))
            "the failed attempt's work dir is kept")))
    (testing "without a retry policy the failure is final"
      (io/delete-file marker true)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed \(exit 137: killed by SIGKILL"
                            (clt/run flaky-tool {:marker marker} {:workdir workdir}))))
    (testing "per-step settings override the resources (and runtime.ram)"
      (let [r (clt/run flaky-tool {:marker marker}
                       {:workdir workdir
                        :config (config/validate {"steps" {"*" {"mem" "1G" "cpus" 3 "time" "1h"}}})})]
        (is (= "ram=1024" (str/trim (slurp (get-in r [:boundOutputs :o :path])))))
        (is (= {:cores 3 :ram 1024 :time-limit 3600}
               (select-keys (get-in r [:task :resources]) [:cores :ram :time-limit])))))))

(deftest user-config-file-test
  (when-not (or (System/getenv "FLEUR_HOME") (System/getenv "XDG_CONFIG_HOME"))
    (let [home (.toFile (java.nio.file.Files/createTempDirectory "fleur-home" (make-array java.nio.file.attribute.FileAttribute 0)))
          old (System/getProperty "user.home")]
      (try
        (System/setProperty "user.home" (.getPath home))
        (testing "defaults to ~/.fleur/config.yml"
          (is (= (str home "/.fleur/config.yml") (config/user-config-file))))
        (testing "prefers ~/.config/fleur/config.yml when it exists"
          (let [xdg (clojure.java.io/file home ".config/fleur/config.yml")]
            (.mkdirs (.getParentFile xdg))
            (spit xdg "executor: local\n")
            (is (= (.getPath xdg) (config/user-config-file)))))
        (finally (System/setProperty "user.home" old))))))
