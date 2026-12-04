(ns fleur.cwljava-test
  "Tests for the cwljava preprocessing backend, which is Fleur's default backend
   (`fleur.preprocess/default-backend`). cwljava is a regular dependency pulled
   from GitHub via JitPack, so these run as part of the normal suite."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clj-yaml.core :as yaml]
            [fleur.preprocess :as pre]
            [fleur.process :as process]))

(deftest default-backend-test
  (testing "cwljava is the default preprocessing backend"
    (is (= :cwljava pre/default-backend))))

(deftest cwljava-preprocess-file-test
  (testing "cwljava (the default) loads a CommandLineTool into Fleur's map form"
    (let [doc (pre/preprocess-file "resources/javac.cwl")]
      (is (= "CommandLineTool" (:class doc)))
      (is (= "javac" (:baseCommand doc)))
      (is (some #{"$(runtime.outdir)"} (:arguments doc)))
      (testing "inputs/outputs are normalized to map form with resolved types"
        (is (= "File" (get-in doc [:inputs :src :type])))
        (is (= 1 (get-in doc [:inputs :src :inputBinding :position])))
        (is (= "*.class" (get-in doc [:outputs :classfile :outputBinding :glob]))))
      (testing "requirements/hints survive (DockerRequirement in hints)"
        (is (some #(= "DockerRequirement" (:class %)) (:hints doc)))))))

(deftest cwljava-preprocess-map-test
  (testing "cwljava also preprocesses an already-parsed document map"
    (let [parsed (yaml/parse-string (slurp (io/resource "hello_world.cwl")))
          doc (pre/preprocess parsed {:backend :cwljava})]
      (is (= "CommandLineTool" (:class doc)))
      (is (= "echo" (:baseCommand doc))))))

(deftest cwljava-run-end-to-end-test
  (testing "a cwljava-loaded tool runs through the normal pipeline"
    (let [tool (pre/preprocess-file "resources/hello_world.cwl")
          result (process/run tool {:message "cwljava end-to-end"})]
      (is (zero? (:exit (:executionResult result))))
      (is (str/includes? (:out (:executionResult result)) "cwljava end-to-end")))))

(defn- temp-cwl [content]
  (let [f (io/file (System/getProperty "java.io.tmpdir") (str "fleur-cwljava-" (System/nanoTime) ".cwl"))]
    (spit f content)
    f))

(deftest cwljava-big-integer-test
  (testing "integers too large for a long are accepted (cwljava rejects BigInteger)"
    (let [f (temp-cwl "cwlVersion: v1.2\nclass: CommandLineTool\nbaseCommand: echo\ninputs:\n  x:\n    type: double\n    default: 4200000000000000000000000000000000000000000\noutputs: []\n")]
      (try
        (is (= 4.2E42 (get-in (pre/preprocess-file (.getPath f)) [:inputs :x :default])))
        (finally (.delete f))))))

(deftest cwljava-graph-test
  (testing "a $graph document selects #main (or the named fragment)"
    (let [f (temp-cwl (str "cwlVersion: v1.2\n$graph:\n"
                           "- id: main\n  class: CommandLineTool\n  baseCommand: echo\n  inputs: []\n  outputs: []\n"
                           "- id: other\n  class: CommandLineTool\n  baseCommand: cat\n  inputs: []\n  outputs: []\n"))]
      (try
        (is (= "echo" (:baseCommand (pre/preprocess-file (.getPath f)))))
        (is (= "cat" (:baseCommand (pre/preprocess-file (str (.getPath f) "#other")))))
        (finally (.delete f))))))

(deftest cwljava-format-expression-test
  (testing "an expression-valued format is not URI-resolved"
    (let [f (temp-cwl (str "cwlVersion: v1.2\nclass: CommandLineTool\nbaseCommand: echo\ninputs: []\n"
                           "outputs:\n  o:\n    type: File\n    format: $(inputs.i.format)\n    outputBinding: {glob: x}\n"))]
      (try
        (is (= "$(inputs.i.format)" (get-in (pre/preprocess-file (.getPath f)) [:outputs :o :format])))
        (finally (.delete f))))))

(deftest cwljava-nested-subworkflow-scoping-test
  (testing "inline sub-workflows whose step ids repeat the enclosing step's id
            resolve sources in their own scope (no spurious cycle)"
    (let [f (temp-cwl (str "cwlVersion: v1.2\nclass: Workflow\n"
                           "requirements: {SubworkflowFeatureRequirement: {}, InlineJavascriptRequirement: {}}\n"
                           "inputs: {x: int}\n"
                           "outputs: {out: {type: int, outputSource: step1/out}}\n"
                           "steps:\n"
                           "  step1:\n"
                           "    in: {x: x}\n"
                           "    out: [out]\n"
                           "    run:\n"
                           "      class: Workflow\n"
                           "      inputs: {x: int}\n"
                           "      outputs: {out: {type: int, outputSource: step2/out}}\n"
                           "      steps:\n"
                           "        step1:\n"
                           "          in: {x: x}\n"
                           "          out: [out]\n"
                           "          run: {class: ExpressionTool, inputs: {x: int}, outputs: {out: int},\n"
                           "                expression: '$({\"out\": inputs.x * 2})'}\n"
                           "        step2:\n"
                           "          in: {x: step1/out}\n"
                           "          out: [out]\n"
                           "          run: {class: ExpressionTool, inputs: {x: int}, outputs: {out: int},\n"
                           "                expression: '$({\"out\": inputs.x + 1})'}\n"))]
      (try
        (let [doc (pre/preprocess-file (.getPath f))
              inner (get-in doc [:steps 0 :run])]
          (is (= "x" (get-in inner [:steps 0 :in 0 :source])))
          (is (= "step1/out" (get-in inner [:steps 1 :in 0 :source])))
          (is (= 11 (get-in (process/run doc {:x 5}) [:boundOutputs :out]))))
        (finally (.delete f))))))
