(ns fleur.validate-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [fleur.validate :as v]))

(def file {:class "File" :path "/x/a.txt"})

(deftest check-value-test
  (testing "matching values"
    (is (nil? (v/check-value "int" 3)))
    (is (nil? (v/check-value "float" 3)))
    (is (nil? (v/check-value ["null" "string"] nil)))
    (is (nil? (v/check-value {:type "array" :items "File"} [file file])))
    (is (nil? (v/check-value "Any" {:a 1})))
    (is (nil? (v/check-value {:type "enum" :symbols ["#x/a" "#x/b"]} "b")))
    (is (nil? (v/check-value {:type "record" :fields [{:name "f" :type "int"}]} {:f 1}))))
  (testing "mismatches name the path, expected type and value"
    (is (= "input in: expected a value of type Any (not null), got null"
           (v/check-value "Any" nil nil "input in")))
    (is (= "value: expected int, got \"x\"" (v/check-value "int" "x")))
    (is (= "value[1]: expected File, got Directory /d"
           (v/check-value {:type "array" :items "File"} [file {:class "Directory" :path "/d"}])))
    (is (= "value.f: expected int, got null"
           (v/check-value {:type "record" :fields [{:name "f" :type "int"}]} {})))
    (is (= "value: expected int | string, got true"
           (v/check-value ["int" "string"] true)))))

(deftest describe-type-test
  (is (= "File[]" (v/describe-type {:type "array" :items "File"})))
  (is (= "int?" (v/describe-type ["null" "int"])))
  (is (= "record{a: int, b: File?}"
         (v/describe-type {:type "record" :fields [{:name "a" :type "int"}
                                                   {:name "b" :type ["null" "File"]}]}))))

(deftest check-formats-test
  (let [t {:type "record"
           :fields [{:name "f1" :type "File" :format "http://x/f1"}
                    {:name "f2" :type {:type "array" :items "File"} :format "http://x/f2"}]}
        ok {:f1 (assoc file :format "http://x/f1")
            :f2 [(assoc file :format "http://x/f2")]}]
    (is (nil? (v/check-formats t ok nil nil "rec" {})))
    (is (re-find #"rec.f1: expected a File with format http://x/f1, got format http://x/Z"
                 (v/check-formats t (assoc-in ok [:f1 :format] "http://x/Z") nil nil "rec" {})))
    (is (re-find #"rec.f2\[0\]"
                 (v/check-formats t (assoc-in ok [:f2 0 :format] "http://x/Z") nil nil "rec" {})))
    (testing "files without a format, and documents with ontologies, are not rejected"
      (is (nil? (v/check-formats "File" file "http://x/f1" nil "p" {})))
      (is (nil? (v/check-formats "File" (assoc file :format "http://x/sub") "http://x/f1" nil "p"
                                 {:ontology? true}))))))

(deftest validate-inputs-test
  (let [tool {:class "CommandLineTool" :id "file:///t/tool.cwl"
              :inputs {:n {:type "int" :value "nope"}
                       :extra {:value 1}}}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Invalid job for tool.cwl: input n: expected int, got \"nope\""
                          (v/validate-inputs! tool)))
    (is (= :validation (:fleur/error (ex-data (try (v/validate-inputs! tool)
                                                   (catch clojure.lang.ExceptionInfo e e))))))
    (is (some? (v/validate-inputs! (assoc-in tool [:inputs :n :value] 3))))))

(deftest validate-outputs-test
  (let [tool {:class "CommandLineTool" :outputs {:r {:type {:type "array" :items "File"}}}}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"output r\[0\]: expected File, got Directory"
                          (v/validate-outputs! tool {:r [{:class "Directory" :path "/d"}]})))
    (is (= {:r []} (v/validate-outputs! tool {:r []})))))

(deftest validate-requirements-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-negative"
                        (v/validate-requirements! {:requirements {:ToolTimeLimit {:timelimit -1}}})))
  (is (some? (v/validate-requirements! {:requirements [{:class "ToolTimeLimit" :timelimit 0}]}))))

(deftest version-features-test
  (testing "v1.2 features in older documents"
    (is (seq (v/version-feature-errors {:class "Workflow" :steps {:s {:when "$(true)"}}} "v1.1")))
    (is (seq (v/version-feature-errors {:class "CommandLineTool"
                                        :requirements {:ResourceRequirement {:coresMin 0.5}}} "v1.1")))
    (is (seq (v/version-feature-errors {:class "CommandLineTool"
                                        :inputs {:i {:type "File" :secondaryFiles [{:pattern ".2"}]}}}
                                       "v1.0")))
    (is (seq (v/version-feature-errors {:requirements [{:class "ToolTimeLimit" :timelimit 1}]} "v1.0"))))
  (testing "allowed"
    (is (empty? (v/version-feature-errors {:steps {:s {:when "$(true)"}}} "v1.2")))
    (is (empty? (v/version-feature-errors {:inputs {:i {:type "File" :secondaryFiles [{:pattern ".2"}]}}}
                                          "v1.1")))
    (is (empty? (v/version-feature-errors {:hints {:ToolTimeLimit {:timelimit 1}}} "v1.0")))))

(deftest check-versions-test
  (let [dir (doto (io/file (System/getProperty "java.io.tmpdir") (str "fleur-ver-" (System/nanoTime))) .mkdirs)
        tool (io/file dir "tool.cwl")
        wf (io/file dir "wf.cwl")]
    (spit tool "cwlVersion: v1.0\nclass: CommandLineTool\ninputs: []\noutputs: []\nrequirements:\n  ResourceRequirement:\n    coresMin: 0.5\n")
    (spit wf "cwlVersion: v1.2\nclass: Workflow\ninputs: []\noutputs: []\nsteps:\n  s:\n    in: {}\n    out: []\n    run: tool.cwl\n")
    (testing "a referenced tool is checked against its own version"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"tool.cwl declares cwlVersion v1.0"
                            (v/check-versions! (.getPath wf)))))
    (spit tool "cwlVersion: v1.2\nclass: CommandLineTool\ninputs: []\noutputs: []\nrequirements:\n  ResourceRequirement:\n    coresMin: 0.5\n")
    (is (nil? (v/check-versions! (.getPath wf))))))
