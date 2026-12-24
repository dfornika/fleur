(ns fleur.cache-test
  "Task caching and `--resume`: cache hits/misses, partial workflow resume,
   deep hashing, output validation, failed tasks, concurrent runs, history."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.cache :as cache]
            [fleur.capture :as capture]
            [fleur.history :as hist]
            [fleur.log :as log]
            [fleur.main :as main]
            [fleur.process :as process]
            [fleur.task :as task]
            [fleur.workdir :as wd]))

(defn- tmp-dir [] (wd/create-temp-workdir))

(defn- tmp-file [dir name content]
  (let [f (io/file dir name)]
    (spit f content)
    (.getPath f)))

(defn- last-run [workdir] (hist/find-run workdir true))

(defn- tasks [workdir] (:tasks (last-run workdir)))

(def cat-tool
  {:class "CommandLineTool"
   :baseCommand "cat"
   :stdout "out.txt"
   :inputs {:f {:type "File" :inputBinding {:position 1}}}
   :outputs {:o {:type "File" :outputBinding {:glob "out.txt"}}}})

(def echo-tool
  {:class "CommandLineTool"
   :baseCommand "echo"
   :stdout "out.txt"
   :inputs {:msg {:type "string" :inputBinding {:position 1}}}
   :outputs {:o {:type "File" :outputBinding {:glob "out.txt"}}}})

(defn- run [tool inputs opts]
  (process/run tool inputs opts))

(deftest identical-rerun-hits-test
  (let [w (tmp-dir)
        r1 (run echo-tool {:msg "hello"} {:workdir w})
        rec1 (last-run w)
        r2 (run echo-tool {:msg "hello"} {:workdir w :resume true})
        rec2 (last-run w)]
    (testing "the first run executes and records its outputs"
      (is (= {:executed 1 :cached 0} (:tasks rec1)))
      (is (= :succeeded (:status rec1)))
      (is (.isFile (io/file (get-in r1 [:task :dir]) ".outputs.edn"))))
    (testing "the resumed run reuses them without executing"
      (is (= {:executed 0 :cached 1} (:tasks rec2)))
      (is (true? (get-in r2 [:executionResult :cached?])))
      (is (= (:boundOutputs r1) (:boundOutputs r2)))
      (is (= (get-in r1 [:task :dir]) (get-in r2 [:task :dir])))
      (is (= {:run-id (:run-id rec1) :name (:name rec1)} (:resumed-from rec2))))
    (testing "the never-executed work dir of the cache hit is removed"
      (is (= 1 (count (filter #(.isFile %) (filter #(= ".task.edn" (.getName %)) (file-seq (io/file w))))))))
    (testing "without --resume the task runs again"
      (run echo-tool {:msg "hello"} {:workdir w})
      (is (= {:executed 1 :cached 0} (tasks w))))
    (testing "resuming a resumed run still sees the task"
      (run echo-tool {:msg "hello"} {:workdir w :resume (:name rec2)})
      (is (= {:executed 0 :cached 1} (tasks w))))))

(deftest misses-test
  (let [w (tmp-dir)
        _ (run echo-tool {:msg "a"} {:workdir w})
        base (:run-id (last-run w))
        again (fn [tool inputs]
                (run tool inputs {:workdir w :resume base})
                (tasks w))]
    (testing "same task hits"
      (is (= {:executed 0 :cached 1} (again echo-tool {:msg "a"}))))
    (testing "changed input value"
      (is (= {:executed 1 :cached 0} (again echo-tool {:msg "b"}))))
    (testing "changed argv (an extra argument)"
      (is (= {:executed 1 :cached 0}
             (again (assoc echo-tool :arguments ["-n"]) {:msg "a"}))))
    (testing "changed env (EnvVarRequirement)"
      (is (= {:executed 1 :cached 0}
             (again (assoc echo-tool :requirements [{:class "EnvVarRequirement"
                                                     :envDef {:FOO "1"}}])
                    {:msg "a"}))))
    (testing "changed InitialWorkDir content"
      (let [iwd (fn [c] (assoc echo-tool :requirements
                               [{:class "InitialWorkDirRequirement"
                                 :listing [{:entryname "x.txt" :entry c}]}]))]
        (run (iwd "one") {:msg "a"} {:workdir w})
        (let [rid (:run-id (last-run w))]
          (run (iwd "one") {:msg "a"} {:workdir w :resume rid})
          (is (= {:executed 0 :cached 1} (tasks w)))
          (run (iwd "two") {:msg "a"} {:workdir w :resume rid})
          (is (= {:executed 1 :cached 0} (tasks w))))))))

(deftest resolved-key-test
  (testing "the container spec (image), argv, env are all part of the key; the task dir is not"
    (let [d1 (tmp-dir) d2 (tmp-dir)
          tool {:inputs {}}
          t {:dir d1 :argv ["x" (str d1 "/out/a")] :env {} :success-codes [0]
             :container {:engine :docker :image "img:1" :mounts [{:host (str d1 "/out") :container "/o"}]}}
          k #(task/resolved-key % tool "ik" :standard)]
      (is (= (k t) (k (assoc t :dir d2 :argv ["x" (str d2 "/out/a")]
                             :container (assoc (:container t) :mounts [{:host (str d2 "/out") :container "/o"}])))))
      (is (not= (k t) (k (assoc-in t [:container :image] "img:2"))))
      (is (not= (k t) (k (assoc t :argv ["y"]))))
      (is (not= (k t) (k (assoc t :env {"A" "1"}))))
      (is (not= (k t) (task/resolved-key t tool "ik2" :standard)))
      (is (not= (k t) (task/resolved-key t tool "ik" :deep))))))

(def three-step-workflow
  ;; s1 <- x, s2 <- y, s3 <- s1 + s2
  (let [cat2 {:class "CommandLineTool"
              :baseCommand "cat"
              :stdout "joined.txt"
              :inputs {:a {:type "File" :inputBinding {:position 1}}
                       :b {:type "File" :inputBinding {:position 2}}}
              :outputs {:o {:type "File" :outputBinding {:glob "joined.txt"}}}}]
    {:class "Workflow"
     :inputs {:x {:type "string"} :y {:type "string"}}
     :outputs {:result {:type "File" :outputSource "s3/o"}}
     :steps {:s1 {:in {:msg {:source "x"}} :out [:o] :run echo-tool}
             :s2 {:in {:msg {:source "y"}} :out [:o] :run echo-tool}
             :s3 {:in {:a {:source "s1/o"} :b {:source "s2/o"}} :out [:o] :run cat2}}}))

(deftest partial-workflow-resume-test
  (let [w (tmp-dir)
        out #(str/trim (slurp (get-in % [:boundOutputs :result :path])))]
    (is (= "one\ntwo" (out (run three-step-workflow {:x "one" :y "two"} {:workdir w}))))
    (is (= {:executed 3 :cached 0} (tasks w)))
    (testing "an identical resume executes nothing"
      (is (= "one\ntwo" (out (run three-step-workflow {:x "one" :y "two"} {:workdir w :resume true}))))
      (is (= {:executed 0 :cached 3} (tasks w))))
    (testing "changing y re-runs only s2 and its downstream s3"
      (let [r (run three-step-workflow {:x "one" :y "TWO"} {:workdir w :resume true})]
        (is (= {:executed 2 :cached 1} (tasks w)))
        (is (= "one\nTWO" (out r)))))
    (testing "the cache hit is logged distinctly"
      (let [{:keys [signals]} (capture/with-signals
                                (run three-step-workflow {:x "one" :y "TWO"} {:workdir w :resume true}))
            cached (filter #(= ::log/task-cached (:id %)) signals)
            summary (first (filter #(= ::log/run-summary (:id %)) signals))]
        (is (= #{"s1" "s2" "s3"} (set (map (comp :step :data) cached))))
        (is (= "↺ s1 (cached)" (force (:msg_ (first (filter #(= "s1" (get-in % [:data :step])) cached))))))
        (is (= 3 (get-in summary [:data :cached])))
        (is (str/includes? (force (:msg_ summary)) "0 tasks executed, 3 cached"))))))

(deftest scatter-reorder-resume-test
  (testing "scatter jobs are found by cache key, not position: a reordered and
            extended scatter input re-runs only the new element"
    (let [w (tmp-dir)
          wf {:class "Workflow"
              :requirements [{:class "ScatterFeatureRequirement"}]
              :inputs {:xs {:type {:type "array" :items "string"}}}
              :outputs {:os {:type {:type "array" :items "File"} :outputSource "s/o"}}
              :steps {:s {:in {:msg {:source "xs"}} :out [:o] :scatter "msg" :run echo-tool}}}]
      (run wf {:xs ["a" "b" "c"]} {:workdir w})
      (is (= {:executed 3 :cached 0} (tasks w)))
      (let [r (run wf {:xs ["c" "a" "d" "b"]} {:workdir w :resume true})]
        (is (= {:executed 1 :cached 3} (tasks w)))
        (is (= ["c" "a" "d" "b"]
               (map #(str/trim (slurp (:path %))) (get-in r [:boundOutputs :os]))))))))

(deftest deep-hashing-test
  (let [w (tmp-dir)
        d (tmp-dir)
        p (tmp-file d "in.txt" "same content")
        f {:class "File" :path p}
        touch! #(.setLastModified (io/file p) (+ 5000 (.lastModified (io/file p))))]
    (testing "standard mode: a touched file (same content, new mtime) misses"
      (run cat-tool {:f f} {:workdir w})
      (touch!)
      (run cat-tool {:f f} {:workdir w :resume true})
      (is (= {:executed 1 :cached 0} (tasks w))))
    (testing "deep mode: identity is content, so a touched file still hits"
      (run cat-tool {:f f} {:workdir w :cache :deep})
      (touch!)
      (run cat-tool {:f f} {:workdir w :cache :deep :resume true})
      (is (= {:executed 0 :cached 1} (tasks w))))
    (testing "deep mode: the same content at another path hits too"
      (let [p2 (tmp-file (tmp-dir) "in.txt" "same content")]
        (run cat-tool {:f {:class "File" :path p2}} {:workdir w :cache :deep :resume true})
        (is (= {:executed 0 :cached 1} (tasks w)))))
    (testing "deep mode: changed content misses"
      (spit p "other content")
      (run cat-tool {:f f} {:workdir w :cache :deep :resume true})
      (is (= {:executed 1 :cached 0} (tasks w))))
    (testing "the file-content hash is memoized per (path, size, mtime) but sees changes"
      (spit p "v1")
      (let [h1 (cache/content-hash p)]
        (spit p "v22")
        (is (not= h1 (cache/content-hash p)))))))

(deftest invalid-outputs-miss-test
  (let [w (tmp-dir)
        r (run echo-tool {:msg "x"} {:workdir w})
        out-path (get-in r [:boundOutputs :o :path])]
    (testing "a modified output file invalidates the entry"
      (spit out-path "tampered!!")
      (run echo-tool {:msg "x"} {:workdir w :resume true})
      (is (= {:executed 1 :cached 0} (tasks w))))
    (testing "a missing output file invalidates the entry"
      (let [r (run echo-tool {:msg "y"} {:workdir w})
            rid (:run-id (last-run w))]
        (io/delete-file (get-in r [:boundOutputs :o :path]))
        (run echo-tool {:msg "y"} {:workdir w :resume rid})
        (is (= {:executed 1 :cached 0} (tasks w)))))
    (testing "a non-success .exitcode invalidates the entry"
      (let [r (run echo-tool {:msg "z"} {:workdir w})
            rid (:run-id (last-run w))]
        (spit (io/file (get-in r [:task :dir]) ".exitcode") "1\n")
        (run echo-tool {:msg "z"} {:workdir w :resume rid})
        (is (= {:executed 1 :cached 0} (tasks w)))))))

(deftest failed-task-never-cached-test
  (let [w (tmp-dir)
        fail-tool {:class "CommandLineTool" :baseCommand ["sh" "-c" "exit 3"]
                   :inputs {} :outputs {}}]
    (is (thrown? Exception (run fail-tool {} {:workdir w})))
    (let [rec (last-run w)]
      (is (= :failed (:status rec)))
      (is (= {:executed 0 :cached 0} (:tasks rec)))
      (is (some? (:error rec)))
      (is (empty? (filter #(= ".outputs.edn" (.getName %)) (file-seq (io/file w)))))
      (is (not (.exists (io/file (hist/run-dir w (:run-id rec)) "cache")))))
    (testing "resuming re-executes (and fails again)"
      (is (thrown-with-msg? Exception #"exit 3" (run fail-tool {} {:workdir w :resume true}))))))

(deftest concurrent-runs-test
  (let [w (tmp-dir)
        slow {:class "CommandLineTool" :baseCommand ["sh" "-c" "sleep 2; echo done"]
              :stdout "o.txt" :inputs {}
              :outputs {:o {:type "File" :outputBinding {:glob "o.txt"}}}}]
    (testing "a task still running in another run is never reused"
      (let [a (future (run slow {} {:workdir w :session-id "run-a"}))]
        (loop [i 0] (when (and (< i 100) (nil? (hist/read-run w "run-a"))) (Thread/sleep 50) (recur (inc i))))
        (run slow {} {:workdir w :resume "run-a" :session-id "run-b"})
        @a
        (is (= {:executed 1 :cached 0} (:tasks (hist/read-run w "run-b"))))
        (is (= {:executed 1 :cached 0} (:tasks (hist/read-run w "run-a"))))))
    (testing "concurrent resumes of the same run both hit; every run gets a unique name"
      (let [rs (doall (for [i (range 4)]
                        (future (run slow {} {:workdir w :resume "run-a" :session-id (str "par-" i)}))))]
        (run! deref rs)
        (doseq [i (range 4)]
          (is (= {:executed 0 :cached 1} (:tasks (hist/read-run w (str "par-" i))))))
        (let [names (map :name (hist/list-runs w))]
          (is (= (count names) (count (distinct names)))))))))

(deftest history-test
  (let [w (tmp-dir)]
    (run echo-tool {:msg "1"} {:workdir w :session-id "aaaa-1111" :document "/x/doc.cwl"
                               :command-line ["doc.cwl" "job.yml"]})
    (Thread/sleep 5)
    (run echo-tool {:msg "2"} {:workdir w :session-id "bbbb-2222"})
    (let [[r1 r2] (hist/list-runs w)]
      (is (= ["aaaa-1111" "bbbb-2222"] [(:run-id r1) (:run-id r2)]))
      (is (re-matches #"[a-z]+_[a-z]+" (:name r1)))
      (is (= "/x/doc.cwl" (:document r1)))
      (is (= ["doc.cwl" "job.yml"] (:command-line r1)))
      (is (<= (:start r1) (:end r1)))
      (testing "find-run: last, by name, by id, by unique prefix"
        (is (= "bbbb-2222" (:run-id (hist/find-run w true))))
        (is (= "aaaa-1111" (:run-id (hist/find-run w (:name r1)))))
        (is (= "aaaa-1111" (:run-id (hist/find-run w "aaaa-1111"))))
        (is (= "bbbb-2222" (:run-id (hist/find-run w "bbbb"))))
        (is (nil? (hist/find-run w "nope")))))
    (testing "resuming an unknown run is an error; --resume with no history just runs"
      (is (thrown-with-msg? Exception #"no run named" (run echo-tool {:msg "1"} {:workdir w :resume "nope"})))
      (let [w2 (tmp-dir)]
        (run echo-tool {:msg "1"} {:workdir w2 :resume true})
        (is (= {:executed 1 :cached 0} (tasks w2)))))
    (testing "an unknown cache mode is rejected"
      (is (thrown-with-msg? Exception #"cache mode" (run echo-tool {:msg "1"} {:workdir w :cache :fast}))))))

(deftest resume-args-test
  (is (= ["--resume=" "-v" "doc.cwl"] (main/normalize-resume-args ["--resume" "-v" "doc.cwl"])))
  (is (= ["--resume=brave_curie" "deps.edn"] (main/normalize-resume-args ["--resume" "brave_curie" "deps.edn"])))
  (is (= ["--resume=" "deps.edn"] (main/normalize-resume-args ["--resume" "deps.edn"])))
  (is (= ["x.cwl" "--resume="] (main/normalize-resume-args ["x.cwl" "--resume"]))))

(deftest run-file-resume-test
  (testing "a preprocessed document (cwljava: random blank-node ids for inline
            step `run`s) still hashes the same on every load"
    (let [d (tmp-dir)
          w (tmp-dir)
          doc (tmp-file d "wf.cwl" (str "cwlVersion: v1.2\n"
                                        "class: Workflow\n"
                                        "inputs: {x: string}\n"
                                        "outputs: {o: {type: File, outputSource: s/o}}\n"
                                        "steps:\n"
                                        "  s:\n"
                                        "    in: {msg: x}\n"
                                        "    out: [o]\n"
                                        "    run:\n"
                                        "      class: CommandLineTool\n"
                                        "      baseCommand: echo\n"
                                        "      inputs: {msg: {type: string, inputBinding: {}}}\n"
                                        "      stdout: o.txt\n"
                                        "      outputs: {o: {type: File, outputBinding: {glob: o.txt}}}\n"))]
      (process/run-file doc {:x "hi"} {:workdir w})
      (process/run-file doc {:x "hi"} {:workdir w :resume true})
      (is (= {:executed 0 :cached 1} (tasks w))))))
