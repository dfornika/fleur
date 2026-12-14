(ns fleur.task-test
  "Tests for task building/hashing, the work-directory layout of a real run,
   failure reporting, and publishing outputs into --outdir."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.command-line-tool :as clt]
            [fleur.container :as container]
            [fleur.engine :as engine]
            [fleur.process :as process]
            [fleur.task :as task]
            [fleur.workdir :as wd]))

(defn- tmp-file [content]
  (let [f (java.io.File/createTempFile "fleur-task-test" ".txt")]
    (spit f content)
    (.deleteOnExit f)
    f))

(def echo-tool
  {:class "CommandLineTool"
   :baseCommand "echo"
   :stdout "out.txt"
   :inputs {:msg {:type "string" :inputBinding {:position 1}}}
   :outputs {:o {:type "File" :outputBinding {:glob "out.txt"}}}})

(deftest cache-key-test
  (let [prep #(clt/prepare echo-tool % {})]
    (testing "deterministic over the tool and input values"
      (is (= (task/cache-key (prep {:msg "a"}) nil) (task/cache-key (prep {:msg "a"}) nil)))
      (is (not= (task/cache-key (prep {:msg "a"}) nil) (task/cache-key (prep {:msg "b"}) nil))))
    (testing "the container image is part of the key"
      (is (not= (task/cache-key (prep {:msg "a"}) "img:1") (task/cache-key (prep {:msg "a"}) "img:2"))))
    (testing "map key order does not matter"
      (is (= (task/canonical {:a 1 :b {:c 2 :d 3}}) (task/canonical (array-map :b (array-map :d 3 :c 2) :a 1))))))
  (testing "File identity: path + size + mtime"
    (let [f (tmp-file "abc")
          tool {:class "CommandLineTool" :baseCommand "cat"
                :inputs {:f {:type "File" :inputBinding {}}} :outputs {}}
          k #(task/cache-key (clt/prepare tool {:f {:class "File" :path (.getPath f)}} {}) nil)
          k1 (k)]
      (is (= k1 (k)))
      (spit f "abcd")
      (is (not= k1 (k)) "a changed file changes the key"))))

(deftest task-hash-test
  (testing "the work-dir hash separates sessions and task paths"
    (is (= 32 (count (task/task-hash "k" "s" ["a"]))))
    (is (= (task/task-hash "k" "s" ["a" 0]) (task/task-hash "k" "s" ["a" 0])))
    (is (not= (task/task-hash "k" "s" ["a" 0]) (task/task-hash "k" "s" ["a" 1])))
    (is (not= (task/task-hash "k" "s1" ["a"]) (task/task-hash "k" "s2" ["a"])))))

(deftest work-dir-layout-test
  (testing "a CommandLineTool run happens in <workdir>/<hh>/<rest>/ with the Nextflow-style files"
    (let [workdir (wd/create-temp-workdir)
          r (clt/run echo-tool {:msg "hello work dir"} {:workdir workdir})
          t (:task r)
          dir (:dir t)]
      (is (= (wd/task-dir workdir (:hash t)) dir))
      (doseq [f [".command.sh" ".command.run" ".task.edn" ".exitcode" ".command.err" "out" "tmp"]]
        (is (.exists (io/file dir f)) f))
      (is (= "0" (str/trim (slurp (io/file dir ".exitcode")))))
      (is (= (str dir "/out") (get-in t [:runtime :outdir])) "runtime.outdir is the task's out/")
      (is (= (str dir "/tmp") (get-in t [:runtime :tmpdir])))
      (is (str/includes? (slurp (io/file dir ".command.sh")) "exec echo 'hello work dir'"))
      (is (= (str dir "/out/out.txt") (get-in r [:boundOutputs :o :path]))
          "without :outdir, outputs are bound in the task's out/")
      (is (= dir (get-in r [:executionResult :workdir])))
      (is (= (:hash t) (:hash (read-string (slurp (io/file dir ".task.edn")))))))))

(deftest outdir-publish-test
  (testing "with :outdir the final outputs are copied there and the result refers to the copies"
    (let [workdir (wd/create-temp-workdir)
          outdir (str (wd/create-temp-workdir) "/results")
          r (process/run echo-tool {:msg "published"} {:workdir workdir :outdir outdir})
          p (get-in r [:boundOutputs :o :path])]
      (is (= (str outdir "/out.txt") p))
      (is (= "published" (str/trim (slurp p))))
      (testing "the published copy survives cleaning the work dir"
        (run! #(.delete %) (reverse (file-seq (io/file workdir))))
        (is (= "published" (str/trim (slurp p))))))))

(deftest publish-outputs-test
  (let [workdir (wd/create-temp-workdir)
        mk (fn [sub content]
             (let [f (io/file workdir sub "x.txt")]
               (io/make-parents f)
               (spit f content)
               (spit (io/file workdir sub "x.txt.idx") (str content "-idx"))
               {:class "File" :path (.getPath f) :basename "x.txt"
                :location (str "file://" (.getPath f))
                :secondaryFiles [{:class "File" :path (str (.getPath f) ".idx") :basename "x.txt.idx"}]}))
        a (mk "a" "A")
        b (mk "b" "B")
        outdir (str (wd/create-temp-workdir) "/out")
        r (engine/publish-outputs {:files [a b] :same a :n 3 :lit {:class "File" :basename "l" :contents "c"}}
                                  outdir workdir)]
    (testing "clashing basenames go to numbered subdirectories, secondaries follow their primary"
      (is (= (str outdir "/x.txt") (get-in r [:files 0 :path])))
      (is (= (str "file://" outdir "/x.txt") (get-in r [:files 0 :location])))
      (is (= (str outdir "/x.txt.idx") (get-in r [:files 0 :secondaryFiles 0 :path])))
      (is (= (str outdir "/2/x.txt") (get-in r [:files 1 :path])))
      (is (= "B-idx" (slurp (get-in r [:files 1 :secondaryFiles 0 :path])))))
    (testing "the same source is published once"
      (is (= (str outdir "/x.txt") (get-in r [:same :path]))))
    (testing "non-File values and literal Files pass through"
      (is (= 3 (:n r)))
      (is (= "c" (get-in r [:lit :contents]))))))

(deftest failure-report-test
  (testing "a failing tool throws with step label, exit code, work dir and stderr tail"
    (let [tool {:class "CommandLineTool"
                :baseCommand ["sh" "-c" "echo some context; echo boom on stderr >&2; exit 2"]
                :inputs {} :outputs {}}
          e (try (clt/run tool {} {}) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (some? e))
      (is (= 2 (:exit (ex-data e))))
      (is (str/includes? (ex-message e) "failed (exit 2)"))
      (is (str/includes? (ex-message e) (str "work dir: " (:workdir (ex-data e)))))
      (is (str/includes? (ex-message e) "boom on stderr"))))
  (testing "successCodes are honoured"
    (let [tool {:class "CommandLineTool" :baseCommand ["sh" "-c" "exit 7"]
                :successCodes [7] :inputs {} :outputs {}}]
      (is (= 7 (get-in (clt/run tool {}) [:executionResult :exit]))))))

(deftest time-limit-task-test
  (testing "ToolTimeLimit kills a task that runs too long"
    (let [tool {:class "CommandLineTool" :baseCommand ["sleep" "30"]
                :requirements [{:class "ToolTimeLimit" :timelimit 1}]
                :inputs {} :outputs {}}
          t0 (System/currentTimeMillis)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"timed out" (clt/run tool {})))
      (is (< (- (System/currentTimeMillis) t0) 15000)))))

(deftest escalated-resources-test
  (let [r {:cores 1 :ram 64 :time-limit 100}
        policy {:memoryFactor 2.0 :timeFactor 1.5}]
    (testing "a retry that escalates nothing mentions no resources"
      (is (nil? (task/escalated-resources r nil (task/escalate nil :exit policy))))
      (is (nil? (task/escalated-resources r {:memory 1.0 :time 1.0}
                                          (task/escalate {:memory 1.0 :time 1.0} :exit policy)))))
    (testing "only the escalated resource is reported"
      (is (= {:ram 128} (task/escalated-resources r nil (task/escalate nil :oom policy))))
      (is (= {:time-limit 150} (task/escalated-resources r nil (task/escalate nil :timeout policy))))
      (is (= {:ram 128} (task/escalated-resources {:ram 64} {:memory 2.0} {:memory 4.0}))))))

(deftest container-iwd-staged-input-test
  (testing "in a container, an input staged by InitialWorkDir refers to the
            staged copy in the outdir (bio-cwl-tools BWA-Mem2-index), not to
            its read-only input mount"
    (let [workdir (str (wd/create-temp-workdir))
          in (doto (io/file workdir "ref.fa") (spit ">x\nACGT\n"))
          other (doto (io/file workdir "reads.fq") (spit "@r\nACGT\n+\nIIII\n"))
          tool {:class "CommandLineTool"
                :requirements [{:class "DockerRequirement" :dockerPull "img"}
                               {:class "InitialWorkDirRequirement" :listing ["$(inputs.ref)"]}]
                :baseCommand ["index"]
                :arguments ["$(inputs.ref)"]
                :inputs {:ref {:type "File"}
                         :reads {:type "File" :inputBinding {:position 1}}}
                :outputs {}}
          prepared (clt/prepare tool {:ref {:class "File" :path (.getPath in)}
                                      :reads {:class "File" :path (.getPath other)}} {})
          argv (with-redefs [container/prepare! identity]
                 (engine/with-run {:workdir workdir :container-engine :docker}
                   (fn [opts] (get-in (task/build prepared opts) [:task :argv]))))]
      (is (= "/var/spool/cwl/ref.fa" (nth argv 1)))
      (is (str/starts-with? (nth argv 2) "/var/lib/cwl/inputs/")
          "other inputs keep their mounts"))))
