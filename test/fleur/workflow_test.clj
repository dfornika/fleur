(ns fleur.workflow-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clj-yaml.core :as yaml]
            [ubergraph.alg :as alg]
            [fleur.workflow :as wf]))

;;; ---------------------------------------------------------------------------
;;; Dependency graph
;;; ---------------------------------------------------------------------------

(deftest dependency-graph-test
  (testing "edges run from producer step to consumer, giving a valid topo order"
    (let [steps {:a {:in {} :out [:o]}
                 :b {:in {:i {:source "a/o"}} :out [:o]}
                 :c {:in {:i {:source "b/o"}} :out [:o]}}
          order (alg/topsort (wf/dependency-graph steps))]
      (is (= [:a :b :c] order))))

  (testing "a diamond keeps the fan-in step last"
    (let [steps {:a {:in {} :out [:o]}
                 :b {:in {:i {:source "a/o"}} :out [:o]}
                 :c {:in {:i {:source "a/o"}} :out [:o]}
                 :d {:in {:x {:source "b/o"} :y {:source "c/o"}} :out [:o]}}
          order (vec (alg/topsort (wf/dependency-graph steps)))]
      (is (= :a (first order)))
      (is (= :d (last order))))))

;;; ---------------------------------------------------------------------------
;;; Linear execution (pure ExpressionTool steps)
;;; ---------------------------------------------------------------------------

(defn- et-step [expression]
  {:class "ExpressionTool"
   :inputs {:n {:type "int"}}
   :outputs {:out {:type "int"}}
   :expression expression})

(def inline-math-workflow
  {:class "Workflow"
   :requirements [{:class "InlineJavascriptRequirement"}]
   :inputs {:x {:type "int"}}
   :outputs {:result {:type "int" :outputSource "increment/out"}}
   :steps {:increment {:in {:n {:source "double/out"}} :out [:out]
                       :run (et-step "${ return {out: inputs.n + 1}; }")}
           :double {:in {:n {:source "x"}} :out [:out]
                    :run (et-step "${ return {out: inputs.n * 2}; }")}}})

(deftest run-linear-inline-test
  (testing "steps run in dependency order, wiring outputs to downstream inputs"
    (is (= 11 (get-in (wf/run inline-math-workflow {:x 5}) [:boundOutputs :result]))))

  (testing "InlineJavascriptRequirement declared on the workflow is inherited by steps"
    ;; (the ExpressionTool steps use ${...}; they'd throw without the inherited requirement)
    (is (= 21 (get-in (wf/run inline-math-workflow {:x 10}) [:boundOutputs :result])))))

(deftest run-input-default-test
  (testing "a workflow input default is used when the value isn't provided"
    (let [w (assoc-in inline-math-workflow [:inputs :x] {:type "int" :default 3})]
      (is (= 7 (get-in (wf/run w {}) [:boundOutputs :result]))))))

(deftest run-from-cwl-resource-test
  (testing "the linear_math.cwl sample runs end-to-end (steps out of declared order)"
    (let [w (yaml/parse-string (slurp (io/resource "linear_math.cwl")))]
      (is (= 11 (get-in (wf/run w {:x 5}) [:boundOutputs :result]))))))

;;; ---------------------------------------------------------------------------
;;; Cycle detection
;;; ---------------------------------------------------------------------------

(deftest cycle-detection-test
  (testing "a cyclic workflow is rejected before any step runs"
    (let [w {:class "Workflow"
             :inputs {} :outputs {}
             :steps {:a {:in {:i {:source "b/o"}} :out [:o] :run (et-step "$(inputs.n)")}
                     :b {:in {:i {:source "a/o"}} :out [:o] :run (et-step "$(inputs.n)")}}}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cycle" (wf/run w {}))))))

;;; ---------------------------------------------------------------------------
;;; A CommandLineTool step within a workflow
;;; ---------------------------------------------------------------------------

(deftest run-command-line-tool-step-test
  (testing "a CommandLineTool step runs and its File output wires to the workflow output"
    (let [w {:class "Workflow"
             :inputs {:message {:type "string"}}
             :outputs {:out {:type "File" :outputSource "echo/echoed"}}
             :steps {:echo {:in {:message {:source "message"}}
                            :out [:echoed]
                            :run {:class "CommandLineTool"
                                  :baseCommand "echo"
                                  :stdout "echoed.txt"
                                  :inputs {:message {:type "string"
                                                     :inputBinding {:position 1}}}
                                  :outputs {:echoed {:type "File"
                                                     :outputBinding {:glob "echoed.txt"}}}}}}}
          out (get-in (wf/run w {:message "hi from workflow"}) [:boundOutputs :out])]
      (is (= "echoed.txt" (:basename out)))
      (is (= "hi from workflow" (str/trim (slurp (:path out))))))))

;;; ---------------------------------------------------------------------------
;;; Inline sub-workflow (with cwljava-style over-qualified sources)
;;; ---------------------------------------------------------------------------

(deftest run-inline-subworkflow-test
  (testing "a step whose run is an inline Workflow executes, and enclosing-scope
            qualified sources (inner/x, inner/double/out) are canonicalized"
    (let [inner {:class "Workflow"
                 :inputs {:x {:type "int"}}
                 ;; cwljava scopes these with the enclosing step id `inner`:
                 :outputs {:result {:type "int" :outputSource "inner/increment/out"}}
                 :steps {:double {:in {:n {:source "inner/x"}} :out [:out]
                                  :run (et-step "${ return {out: inputs.n * 2}; }")}
                         :increment {:in {:n {:source "inner/double/out"}} :out [:out]
                                     :run (et-step "${ return {out: inputs.n + 1}; }")}}}
          outer {:class "Workflow"
                 :requirements [{:class "InlineJavascriptRequirement"}]
                 :inputs {:x {:type "int"}}
                 :outputs {:result {:type "int" :outputSource "inner/result"}}
                 :steps {:inner {:in {:x {:source "x"}} :out [:result] :run inner}}}]
      (is (= 11 (get-in (wf/run outer {:x 5}) [:boundOutputs :result]))))))

;;; ---------------------------------------------------------------------------
;;; Scatter / gather
;;; ---------------------------------------------------------------------------

(defn- add-step []
  {:class "ExpressionTool"
   :inputs {:x {:type "int"} :y {:type "int"}}
   :outputs {:out {:type "int"}}
   :expression "${ return {out: inputs.x + inputs.y}; }"})

(defn- scatter-wf
  "A one-step workflow that scatters `add-step` over inputs a and/or b."
  [step-in scatter method out-src]
  {:class "Workflow"
   :requirements [{:class "InlineJavascriptRequirement"}]
   :inputs {:a {:type "int[]"} :b {:type "int[]"}}
   :outputs {:result {:type "int[]" :outputSource out-src}}
   :steps {:s (cond-> {:in step-in :out [:out] :scatter scatter :run (add-step)}
                method (assoc :scatterMethod method))}})

(deftest scatter-single-test
  (testing "scattering one input runs the step per element and gathers an array"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:numbers {:type "Any"}}
             :outputs {:doubled {:type "int[]" :outputSource "double/out"}}
             :steps {:double {:in {:n {:source "numbers"}} :out [:out] :scatter [:n]
                              :run (et-step "${ return {out: inputs.n * 2}; }")}}}]
      (is (= [2 4 6] (get-in (wf/run w {:numbers [1 2 3]}) [:boundOutputs :doubled])))))
  (testing "an empty scatter input yields an empty output array (no jobs run)"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:numbers {:type "Any"}}
             :outputs {:doubled {:type "int[]" :outputSource "double/out"}}
             :steps {:double {:in {:n {:source "numbers"}} :out [:out] :scatter [:n]
                              :run (et-step "${ return {out: inputs.n * 2}; }")}}}]
      (is (= [] (get-in (wf/run w {:numbers []}) [:boundOutputs :doubled]))))))

(deftest scatter-valuefrom-test
  (testing "a scattered input's valueFrom is evaluated per element (self = element)"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:numbers {:type "Any"}}
             :outputs {:out {:type "int[]" :outputSource "ten/out"}}
             :steps {:ten {:in {:n {:source "numbers" :valueFrom "$(self * 10)"}}
                           :out [:out] :scatter [:n]
                           :run (et-step "${ return {out: inputs.n}; }")}}}]
      (is (= [10 20 30] (get-in (wf/run w {:numbers [1 2 3]}) [:boundOutputs :out]))))))

(deftest scatter-dotproduct-test
  (testing "dotproduct zips the arrays element-wise"
    (let [w (scatter-wf {:x {:source "a"} :y {:source "b"}} [:x :y] :dotproduct "s/out")]
      (is (= [11 22 33]
             (get-in (wf/run w {:a [1 2 3] :b [10 20 30]}) [:boundOutputs :result])))))
  (testing "dotproduct requires equal-length arrays"
    (let [w (scatter-wf {:x {:source "a"} :y {:source "b"}} [:x :y] :dotproduct "s/out")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"equal-length"
                            (wf/run w {:a [1 2] :b [10]}))))))

(deftest scatter-crossproduct-test
  (testing "flat_crossproduct produces one flat array over every combination"
    (let [w (scatter-wf {:x {:source "a"} :y {:source "b"}} [:x :y] :flat_crossproduct "s/out")]
      (is (= [11 101 12 102]
             (get-in (wf/run w {:a [1 2] :b [10 100]}) [:boundOutputs :result])))))
  (testing "nested_crossproduct nests one array level per scattered input"
    (let [w (scatter-wf {:x {:source "a"} :y {:source "b"}} [:x :y] :nested_crossproduct "s/out")]
      (is (= [[11 101] [12 102]]
             (get-in (wf/run w {:a [1 2] :b [10 100]}) [:boundOutputs :result]))))))

(deftest scatter-non-array-input-test
  (testing "a missing or non-array scattered input is a fatal error, not empty output"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:numbers {:type "Any"}}
             :outputs {:doubled {:type "int[]" :outputSource "double/out"}}
             :steps {:double {:in {:n {:source "numbers"}} :out [:out] :scatter [:n]
                              :run (et-step "${ return {out: inputs.n * 2}; }")}}}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be an array"
                            (wf/run (assoc-in w [:inputs :numbers :type] ["null" "Any"]) {})))  ; missing -> nil
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be an array"
                            (wf/run w {:numbers 5}))))))          ; scalar

;;; ---------------------------------------------------------------------------
;;; Conditional execution (when)
;;; ---------------------------------------------------------------------------

(defn- when-wf [when-expr]
  {:class "Workflow"
   :requirements [{:class "InlineJavascriptRequirement"}]
   :inputs {:x {:type "int"} :run_it {:type "boolean"}}
   :outputs {:result {:type ["null" "int"] :outputSource "maybe/out"}}
   :steps {:maybe {:in {:n {:source "x"} :run_it {:source "run_it"}}
                   :out [:out] :when when-expr
                   :run (et-step "${ return {out: inputs.n * 2}; }")}}})

(deftest conditional-when-test
  (testing "a step whose when is false is skipped; its outputs are null"
    (is (nil? (get-in (wf/run (when-wf "$(inputs.run_it)") {:x 5 :run_it false})
                      [:boundOutputs :result]))))
  (testing "a step whose when is true runs normally"
    (is (= 10 (get-in (wf/run (when-wf "$(inputs.run_it)") {:x 5 :run_it true})
                      [:boundOutputs :result]))))
  (testing "a when expression that is not boolean is a fatal error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"true or false"
                          (wf/run (when-wf "$(inputs.x)") {:x 5 :run_it true})))))

(deftest scatter-with-when-test
  (testing "when is evaluated per scatter job; skipped jobs are null in the array"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:numbers {:type "Any"}}
             :outputs {:doubled {:type "int[]" :outputSource "double/out"}}
             :steps {:double {:in {:n {:source "numbers"}} :out [:out] :scatter [:n]
                              :when "$(inputs.n > 2)"
                              :run (et-step "${ return {out: inputs.n * 2}; }")}}}]
      (is (= [nil nil 6 8]
             (get-in (wf/run w {:numbers [1 2 3 4]}) [:boundOutputs :doubled]))))))

;;; ---------------------------------------------------------------------------
;;; Multi-source inputs (linkMerge)
;;; ---------------------------------------------------------------------------

(deftest linkmerge-test
  (let [sum-step {:class "ExpressionTool"
                  :inputs {:nums {:type "int[]"}}
                  :outputs {:out {:type "int"}}
                  :expression "${ return {out: inputs.nums.reduce(function(a,b){return a+b;}, 0)}; }"}
        wf (fn [link-merge run]
             {:class "Workflow"
              :requirements [{:class "InlineJavascriptRequirement"}]
              :inputs {:a {:type "int"} :b {:type "int"}}
              :outputs {:total {:type "int" :outputSource "collect/out"}}
              :steps {:left  {:in {:n {:source "a"}} :out [:out]
                              :run {:class "ExpressionTool" :inputs {:n {:type "int"}}
                                    :outputs {:out {:type "int[]"}}
                                    :expression "${ return {out: [inputs.n, inputs.n + 1]}; }"}}
                      :right {:in {:n {:source "b"}} :out [:out]
                              :run {:class "ExpressionTool" :inputs {:n {:type "int"}}
                                    :outputs {:out {:type "int[]"}}
                                    :expression "${ return {out: [inputs.n, inputs.n + 1]}; }"}}
                      :collect {:in {:nums {:source ["left/out" "right/out"] :linkMerge link-merge}}
                                :out [:out] :run run}}})]
    (testing "merge_flattened concatenates the array sources one level"
      ;; left=[1,2], right=[10,11] -> [1,2,10,11] -> 24
      (is (= 24 (get-in (wf/run (wf "merge_flattened" sum-step) {:a 1 :b 10})
                        [:boundOutputs :total]))))
    (testing "merge_nested keeps one entry per source (a nested array)"
      (let [nested-sum {:class "ExpressionTool"
                        :inputs {:nums {:type "Any"}}
                        :outputs {:out {:type "int"}}
                        :expression "${ var t=0; inputs.nums.forEach(function(a){a.forEach(function(x){t+=x;});}); return {out:t}; }"}]
        ;; [[1,2],[10,11]] -> 24
        (is (= 24 (get-in (wf/run (wf "merge_nested" nested-sum) {:a 1 :b 10})
                          [:boundOutputs :total])))))
    (testing "an unknown linkMerge method is a fatal error"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"[Uu]nknown linkMerge"
                            (wf/run (wf "merge_bogus" sum-step) {:a 1 :b 10}))))))

(deftest linkmerge-outputsource-test
  (testing "linkMerge is applied to a workflow output's multi-source outputSource"
    (let [emit (fn [] {:class "ExpressionTool" :inputs {:n {:type "int"}}
                       :outputs {:out {:type "int[]"}}
                       :expression "${ return {out: [inputs.n, inputs.n + 1]}; }"})
          w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:a {:type "int"} :b {:type "int"}}
             :outputs {:merged {:type "int[]"
                                :outputSource ["left/out" "right/out"]
                                :linkMerge "merge_flattened"}}
             :steps {:left  {:in {:n {:source "a"}} :out [:out] :run (emit)}
                     :right {:in {:n {:source "b"}} :out [:out] :run (emit)}}}]
      ;; left=[1,2], right=[10,11] -> flattened [1,2,10,11]
      (is (= [1 2 10 11] (get-in (wf/run w {:a 1 :b 10}) [:boundOutputs :merged]))))))

;;; ---------------------------------------------------------------------------
;;; Dataflow scheduling: concurrency and fail-fast
;;; ---------------------------------------------------------------------------

(defn- timed-sleep-tool
  "A CommandLineTool that records its start/end time (epoch ms) in `t.txt` around
   a sleep of `secs`."
  [secs]
  {:class "CommandLineTool"
   :baseCommand ["sh" "-c" (str "date +%s%3N > t.txt; sleep " secs "; date +%s%3N >> t.txt")]
   :inputs {:tag {:type "string"}}
   :outputs {:t {:type "File" :outputBinding {:glob "t.txt"}}}})

(defn- interval [file]
  (mapv #(Long/parseLong (str/trim %)) (str/split-lines (slurp (:path file)))))

(defn- overlap? [[s1 e1] [s2 e2]]
  (and (< s1 e2) (< s2 e1)))

(deftest independent-steps-run-concurrently-test
  (testing "two steps with no dependency between them overlap in time"
    (let [w {:class "Workflow"
             :inputs {}
             :outputs {:ta {:type "File" :outputSource "a/t"}
                       :tb {:type "File" :outputSource "b/t"}}
             :steps {:a {:in {:tag {:default "a"}} :out [:t] :run (timed-sleep-tool 1)}
                     :b {:in {:tag {:default "b"}} :out [:t] :run (timed-sleep-tool 1)}}}
          out (:boundOutputs (wf/run w {} {:max-cores 4}))]
      (is (overlap? (interval (:ta out)) (interval (:tb out))))))
  (testing "a dependent step still waits for its upstream"
    ;; checked causally rather than by comparing wall-clock stamps from
    ;; separate processes (a clock step on a CI VM made that flaky): the
    ;; upstream writes "start", sleeps, then "done"; the dependent step copies
    ;; what it sees, which is both lines only if it waited
    (let [slow-tool {:class "CommandLineTool"
                     :baseCommand ["sh" "-c" "echo start > t.txt; sleep 0.5; echo done >> t.txt"]
                     :inputs {:tag {:type "string"}}
                     :outputs {:t {:type "File" :outputBinding {:glob "t.txt"}}}}
          copy-tool {:class "CommandLineTool"
                     :baseCommand ["sh" "-c" "cat \"$1\" > seen.txt" "sh"]
                     :inputs {:upstream {:type "File" :inputBinding {:position 1}}}
                     :outputs {:seen {:type "File" :outputBinding {:glob "seen.txt"}}}}
          w {:class "Workflow"
             :inputs {}
             :outputs {:seen {:type "File" :outputSource "c/seen"}}
             :steps {:a {:in {:tag {:default "a"}} :out [:t] :run slow-tool}
                     :c {:in {:upstream {:source "a/t"}} :out [:seen] :run copy-tool}}}
          out (:boundOutputs (wf/run w {}))]
      (is (= "start\ndone\n" (slurp (:path (:seen out))))))))

(deftest scatter-jobs-run-concurrently-test
  (testing "scatter jobs run concurrently, and identical jobs get distinct work dirs"
    (let [w {:class "Workflow"
             :inputs {:tags {:type {:type "array" :items "string"}}}
             :outputs {:ts {:type {:type "array" :items "File"} :outputSource "s/t"}}
             :steps {:s {:in {:tag {:source "tags"}} :out [:t] :scatter "tag"
                         :run (timed-sleep-tool 1)}}}
          ts (get-in (wf/run w {:tags ["x" "x" "x"]} {:max-cores 4}) [:boundOutputs :ts])
          ivs (mapv interval ts)]
      (is (= 3 (count (distinct (map :path ts)))))
      (is (overlap? (ivs 0) (ivs 1)))
      (is (overlap? (ivs 1) (ivs 2))))))

(deftest fail-fast-test
  (testing "a failing step cancels the in-flight ones and its error is reported"
    (let [w {:class "Workflow"
             :inputs {}
             :outputs {}
             :steps {:slow {:in {:tag {:default "s"}} :out [:t] :run (timed-sleep-tool 30)}
                     :boom {:in {} :out []
                            :run {:class "CommandLineTool"
                                  :baseCommand ["sh" "-c" "sleep 0.5; echo kaboom >&2; exit 3"]
                                  :inputs {} :outputs {}}}
                     :after {:in {:x {:source "slow/t"}} :out []
                             :run {:class "CommandLineTool" :baseCommand ["true"]
                                   :inputs {:x {:type "File"}} :outputs {}}}}}
          t0 (System/currentTimeMillis)
          e (try (wf/run w {} {:max-cores 4}) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (some? e))
      (is (< (- (System/currentTimeMillis) t0) 15000) "the 30s step was cancelled")
      (is (= 3 (:exit (ex-data e))) "the root failure, not a cancellation, is thrown")
      (is (str/includes? (ex-message e) "boom"))
      (is (str/includes? (ex-message e) "kaboom")))))

;;; ---------------------------------------------------------------------------
;;; pickValue, single-item sources, nested_crossproduct with an empty input
;;; ---------------------------------------------------------------------------

(deftest pick-value-test
  (testing "first_non_null"
    (is (= 2 (wf/pick-value [nil 2 3] "first_non_null" "x")))
    (is (= false (wf/pick-value [nil false] "first_non_null" "x")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"all sources .* null"
                          (wf/pick-value [nil nil] "first_non_null" "x"))))
  (testing "the_only_non_null"
    (is (= 3 (wf/pick-value [nil 3] "the_only_non_null" "x")))
    (is (thrown? clojure.lang.ExceptionInfo (wf/pick-value [1 3] "the_only_non_null" "x")))
    (is (thrown? clojure.lang.ExceptionInfo (wf/pick-value [nil nil] "the_only_non_null" "x"))))
  (testing "all_non_null"
    (is (= [1 3] (wf/pick-value [1 nil 3] "all_non_null" "x")))
    (is (= [] (wf/pick-value [nil nil] "all_non_null" "x"))))
  (testing "no method leaves the value alone"
    (is (= [nil 1] (wf/pick-value [nil 1] nil "x")))))

(defn- cond-step [guard]
  {:in {:n {:source "x"}} :out [:out] :when guard
   :run (et-step "${ return {out: inputs.n * 10}; }")})

(defn- pick-wf [pick out-type]
  {:class "Workflow"
   :requirements [{:class "InlineJavascriptRequirement"}]
   :inputs {:x {:type "int"} :def {:type "int" :default 7}}
   :outputs {:out {:type out-type
                   :outputSource ["a/out" "b/out" "def"]
                   :pickValue pick}}
   :steps {:a (cond-step "$(inputs.n > 2)")
           :b (cond-step "$(inputs.n > 5)")}})

(deftest pick-value-workflow-output-test
  (testing "first_non_null falls through skipped steps to the input default"
    (is (= 7 (get-in (wf/run (pick-wf "first_non_null" "int") {:x 1}) [:boundOutputs :out])))
    (is (= 30 (get-in (wf/run (pick-wf "first_non_null" "int") {:x 3}) [:boundOutputs :out]))))
  (testing "all_non_null collects the non-null sources"
    (is (= [30 7] (get-in (wf/run (pick-wf "all_non_null" "int[]") {:x 3}) [:boundOutputs :out]))))
  (testing "the_only_non_null fails with several non-null sources"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the_only_non_null"
                          (wf/run (pick-wf "the_only_non_null" "int") {:x 3}))))
  (testing "an array value for a non-array output type is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is an array"
                          (wf/run (pick-wf "all_non_null" "int") {:x 3})))))

(deftest pick-value-step-input-test
  (testing "pickValue on a step input, over a scattered conditional step's output"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:xs {:type {:type "array" :items "int"}}}
             :outputs {:total {:type "int" :outputSource "sum/out"}}
             :steps {:times {:in {:n {:source "xs"}} :out [:out] :scatter [:n]
                             :when "$(inputs.n % 2 == 0)"
                             :run (et-step "${ return {out: inputs.n * 10}; }")}
                     :sum {:in {:nums {:source "times/out" :pickValue "all_non_null"}}
                           :out [:out]
                           :run {:class "ExpressionTool"
                                 :inputs {:nums {:type "Any"}}
                                 :outputs {:out {:type "int"}}
                                 :expression "${ return {out: inputs.nums.reduce(function(a,b){return a+b;}, 0)}; }"}}}}]
      ;; [nil 20 nil 40] -> [20 40] -> 60
      (is (= 60 (get-in (wf/run w {:xs [1 2 3 4]}) [:boundOutputs :total]))))))

(deftest single-item-source-list-test
  (testing "a single-item source list without linkMerge is not wrapped"
    (let [w (assoc-in inline-math-workflow [:steps :double :in :n] {:source ["x"]})]
      (is (= 11 (get-in (wf/run w {:x 5}) [:boundOutputs :result]))))))

(deftest scatter-nested-crossproduct-empty-test
  (testing "nested_crossproduct keeps the outer nesting when the second input is empty"
    (let [w {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}]
             :inputs {:as {:type {:type "array" :items "int"}}
                      :bs {:type {:type "array" :items "int"}}}
             :outputs {:out {:type "Any" :outputSource "add/out"}}
             :steps {:add {:in {:a {:source "as"} :b {:source "bs"}} :out [:out]
                           :scatter [:a :b] :scatterMethod "nested_crossproduct"
                           :run {:class "ExpressionTool"
                                 :inputs {:a {:type "int"} :b {:type "int"}}
                                 :outputs {:out {:type "int"}}
                                 :expression "${ return {out: inputs.a + inputs.b}; }"}}}}]
      (is (= [[] []] (get-in (wf/run w {:as [1 2] :bs []}) [:boundOutputs :out])))
      (is (= [] (get-in (wf/run w {:as [] :bs [1]}) [:boundOutputs :out]))))))

;;; ---------------------------------------------------------------------------
;;; loadContents on workflow inputs and step inputs
;;; ---------------------------------------------------------------------------

(deftest workflow-load-contents-test
  (let [f (doto (java.io.File/createTempFile "fleur-lc" ".txt") (spit "42\n") (.deleteOnExit))
        step-run {:class "ExpressionTool"
                  :requirements [{:class "InlineJavascriptRequirement"}]
                  :inputs {:n {:type "int"}}
                  :outputs {:out {:type "int"}}
                  :expression "${ return {out: inputs.n}; }"}
        w (fn [input-spec in-spec]
            {:class "Workflow"
             :requirements [{:class "InlineJavascriptRequirement"}
                            {:class "StepInputExpressionRequirement"}]
             :inputs {:f input-spec}
             :outputs {:out {:type "int" :outputSource "one/out"}}
             :steps {:one {:in {:n (merge {:source "f" :valueFrom "$(parseInt(self.contents))"} in-spec)}
                           :out [:out] :run step-run}}})
        job {:f {:class "File" :path (.getPath f)}}]
    (testing "WorkflowInputParameter.loadContents"
      (is (= 42 (get-in (wf/run (w {:type "File" :loadContents true} {}) job) [:boundOutputs :out]))))
    (testing "WorkflowStepInput.loadContents"
      (is (= 42 (get-in (wf/run (w {:type "File"} {:loadContents true}) job) [:boundOutputs :out]))))))

;;; ---------------------------------------------------------------------------
;;; Requirement inheritance
;;; ---------------------------------------------------------------------------

(deftest inherit-requirements-test
  (let [env (fn [v] {:envDef {:V v}})]
    (testing "process > step > workflow for the same requirement class"
      (is (= (env "tool")
             (get-in (wf/inherit-requirements {:requirements {:EnvVarRequirement (env "wf")}}
                                              {:requirements {:EnvVarRequirement (env "step")}}
                                              {:requirements [(assoc (env "tool") :class "EnvVarRequirement")]})
                     [:requirements :EnvVarRequirement])))
      (is (= (env "step")
             (get-in (wf/inherit-requirements {:requirements {:EnvVarRequirement (env "wf")}}
                                              {:requirements {:EnvVarRequirement (env "step")}}
                                              {})
                     [:requirements :EnvVarRequirement]))))
    (testing "an inherited requirement overrides the process's hint of that class"
      (let [t (wf/inherit-requirements {}
                                       {:requirements {:EnvVarRequirement (env "step")}}
                                       {:hints [(assoc (env "hint") :class "EnvVarRequirement")
                                                {:class "ResourceRequirement" :coresMin 2}]})]
        (is (= (env "step") (get-in t [:requirements :EnvVarRequirement])))
        (is (nil? (get-in t [:hints :EnvVarRequirement])))
        (is (= {:coresMin 2} (get-in t [:hints :ResourceRequirement])))))))
