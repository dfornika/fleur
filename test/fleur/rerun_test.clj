(ns fleur.rerun-test
  "REPL-driven development (fleur.api, Phase 6b): find a failed task, edit
   the tool, rerun with the cache; force steps; retry with new settings."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.datafy]
            [clojure.java.shell]
            [fleur.api :as api]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-rerun" (make-array java.nio.file.attribute.FileAttribute 0))))

(def ^:private workflow
  "cwlVersion: v1.2
class: Workflow
inputs:
  msg: string
outputs:
  n:
    type: File
    outputSource: count/n
steps:
  make:
    run: make.cwl
    in: {msg: msg}
    out: [txt]
  count:
    run: count.cwl
    in: {f: make/txt}
    out: [n]
")

(def ^:private make-tool
  "cwlVersion: v1.2
class: CommandLineTool
baseCommand: echo
inputs:
  msg: {type: string, inputBinding: {position: 1}}
stdout: msg.txt
outputs:
  txt: {type: File, outputBinding: {glob: msg.txt}}
")

(defn- count-tool [cmd]
  (str "cwlVersion: v1.2
class: CommandLineTool
requirements:
  ResourceRequirement: {ramMin: 100}
baseCommand: [sh, -c, '" cmd "', sh]
inputs:
  f: {type: File, inputBinding: {position: 1}}
stdout: n.txt
outputs:
  n: {type: File, outputBinding: {glob: n.txt}}
"))

(defn- project []
  (let [d (temp-dir)]
    (spit (io/file d "wf.cwl") workflow)
    (spit (io/file d "make.cwl") make-tool)
    (spit (io/file d "count.cwl") (count-tool "echo broken >&2; exit 2"))
    d))

(defn- executed [h] (get-in (api/state h) [:counts :tasks-executed]))
(defn- cached [h] (get-in (api/state h) [:counts :tasks-cached]))

(deftest fix-and-rerun-test
  (let [d (project)
        wd (str d "/work")
        h (api/run! (str d "/wf.cwl") {:msg "hello"} {:workdir wd :no-config true})]
    (testing "the run fails in count; the failed task is easy to get at"
      (is (thrown? Exception (api/result h 60000)))
      (is (= :failed (api/status h)))
      (is (= ["count"] (map :label (api/failed h))))
      (let [t (api/task h "count")]
        (is (= 2 (:exit t)))
        (is (str/includes? (clojure.datafy/nav (:files t) :command.err (:command.err (:files t))) "broken"))
        (is (= (str "bash " (:workdir t) "/.command.run") (api/shell-cmd t)))))
    (testing "shell-cmd reproduces the failure by hand"
      (let [{:keys [exit]} (clojure.java.shell/sh "bash" "-c" (api/shell-cmd (api/task h "count")))]
        (is (= 2 exit))))
    (testing "fix the tool and rerun: make is reused, count runs"
      (spit (io/file d "count.cwl") (count-tool "wc -c < \"$1\""))
      (let [h2 (api/rerun! h)]
        (is (= "6" (str/trim (slurp (:path (:n (api/result h2 60000)))))))
        (is (= [1 1] [(executed h2) (cached h2)]))
        (is (= :cached (:status (api/task h2 "make"))))
        (testing ":from forces a step (and so what follows it)"
          (let [h3 (api/rerun! h2 {:from "make"})]
            (api/result h3 60000)
            (is (= [2 0] [(executed h3) (cached h3)]))))
        (testing "retry! a task with more memory: upstream cached, the step reruns with it"
          (let [h4 (api/retry! (api/task h2 "count") {:mem "300M"})]
            (api/result h4 60000)
            (is (= [1 1] [(executed h4) (cached h4)]))
            (is (= 300 (get-in (api/task h4 "count") [:resources :ram])))))
        (testing "new inputs merge over the recorded ones"
          (let [h5 (api/rerun! h2 {:inputs {:msg "hello, world"}})]
            (is (= "13" (str/trim (slurp (:path (:n (api/result h5 60000)))))))
            (is (= [2 0] [(executed h5) (cached h5)]))))
        (testing "a past run loaded from the work dir reruns too"
          (let [old (api/load-run wd (get-in (api/state h2) [:run :name]))
                h6 (api/rerun! old)]
            (api/result h6 60000)
            (is (= [0 2] [(executed h6) (cached h6)]))))))))

(deftest task-lookup-test
  (let [d (project)
        h (api/run! (str d "/wf.cwl") {:msg "x"} {:workdir (str d "/work") :no-config true})]
    (try (api/result h 60000) (catch Exception _ nil))
    (is (= ["make" "count"] (map :label (api/tasks h))))
    (is (= ["make"] (map :label (api/tasks h "ma*"))))
    (is (thrown-with-msg? Exception #"no task matches \"nope\"; tasks: make, count" (api/task h "nope")))
    (is (thrown-with-msg? Exception #"2 tasks match" (api/task h "*")))))
