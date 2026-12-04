(ns fleur.expression-test
  (:require [clojure.test :refer [deftest testing is]]
            [fleur.expression :as expr]))

;;; ---------------------------------------------------------------------------
;;; Parameter reference parsing
;;; ---------------------------------------------------------------------------

(deftest parse-parameter-reference-test
  (testing "root symbol only"
    (is (= ["inputs"] (expr/parse-parameter-reference "inputs"))))

  (testing "dotted access"
    (is (= ["inputs" "src" "path"] (expr/parse-parameter-reference "inputs.src.path"))))

  (testing "bracketed string and numeric index"
    (is (= ["inputs" "a" 0] (expr/parse-parameter-reference "inputs.a[0]")))
    (is (= ["inputs" "odd key"] (expr/parse-parameter-reference "inputs['odd key']")))
    (is (= ["inputs" "q"] (expr/parse-parameter-reference "inputs[\"q\"]"))))

  (testing "leading/trailing whitespace is tolerated"
    (is (= ["runtime" "outdir"] (expr/parse-parameter-reference "  runtime.outdir  "))))

  (testing "non parameter references return nil"
    (is (nil? (expr/parse-parameter-reference "1 + 2")))
    (is (nil? (expr/parse-parameter-reference "inputs.x.toUpperCase()")))))

;;; ---------------------------------------------------------------------------
;;; Parameter reference evaluation (no JavaScript)
;;; ---------------------------------------------------------------------------

(def ctx
  {:runtime {:outdir "/out" :cores 4}
   :inputs {:message "hi"
            :n 42
            :src {:class "File" :path "resources/Hello.java"}
            :xs [10 20 30]}})

(deftest parameter-reference-evaluation-test
  (testing "runtime and scalar inputs"
    (is (= "/out" (expr/evaluate "$(runtime.outdir)" ctx)))
    (is (= 4 (expr/evaluate "$(runtime.cores)" ctx))))

  (testing "File path via dotted access"
    (is (= "resources/Hello.java" (expr/evaluate "$(inputs.src.path)" ctx))))

  (testing "array index"
    (is (= 20 (expr/evaluate "$(inputs.xs[1])" ctx))))

  (testing "a whole-string single expression preserves the value's type"
    (is (= 42 (expr/evaluate "$(inputs.n)" ctx)))
    (is (= {:class "File" :path "resources/Hello.java"}
           (expr/evaluate "$(inputs.src)" ctx))))

  (testing "missing fields, fields of non-objects and unknown roots are errors (cwltool)"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not contain key 'nope'"
                          (expr/evaluate "$(inputs.nope)" ctx)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not contain key 'nope'"
                          (expr/evaluate "$(inputs.src.nope)" ctx)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"null is not defined"
                          (expr/evaluate "$(null.something)" ctx)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot access field 'length'"
                          (expr/evaluate "$(inputs.n.length)" (assoc-in ctx [:inputs :n] 0))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"out of range"
                          (expr/evaluate "$(inputs.xs[3])" (assoc-in ctx [:inputs :xs] [1])))))
  (testing "bare null, absent self, and length of an array"
    (is (nil? (expr/evaluate "$(null)" ctx)))
    (is (nil? (expr/evaluate "$(self)" (dissoc ctx :self))))
    (is (= 2 (expr/evaluate "$(inputs.xs.length)" (assoc-in ctx [:inputs :xs] [1 2])))))
  (testing "with JavaScript, a missing field is undefined (null)"
    (is (nil? (expr/evaluate "$(inputs.nope)" ctx {:js? true})))))

(deftest interpolation-test
  (testing "expression embedded in text is stringified and concatenated"
    (is (= "out=/out" (expr/evaluate "out=$(runtime.outdir)" ctx)))
    (is (= "n is 42!" (expr/evaluate "n is $(inputs.n)!" ctx))))

  (testing "multiple expressions in one string"
    (is (= "/out/4" (expr/evaluate "$(runtime.outdir)/$(runtime.cores)" ctx))))

  (testing "embedded non-scalar is JSON encoded"
    (is (= "f=[10, 20, 30]" (expr/evaluate "f=$(inputs.xs)" ctx))))

  (testing "a string with no expression is returned unchanged"
    (is (= "just text" (expr/evaluate "just text" ctx))))

  (testing "backslash escapes an expression"
    (is (= "$(inputs.n)" (expr/evaluate "\\$(inputs.n)" ctx))))

  (testing "non-strings pass through untouched"
    (is (= 7 (expr/evaluate 7 ctx)))
    (is (= [:a] (expr/evaluate [:a] ctx)))))

(deftest single-expression-surrounding-whitespace-test
  (testing "a lone expression with surrounding whitespace keeps its raw type"
    (is (= 42 (expr/evaluate "  $(inputs.n)  " ctx)))
    (is (= 42 (expr/evaluate "$(inputs.n)\n" ctx))))
  (testing "a multi-line ${...} block scalar (trailing newline) returns its object"
    (is (= {:line_count 3}
           (expr/evaluate "${\n  return {line_count: 3};\n}\n" ctx {:js? true})))))

(deftest parameter-reference-mode-rejects-javascript-test
  (testing "${...} needs InlineJavascriptRequirement"
    (is (thrown? clojure.lang.ExceptionInfo (expr/evaluate "${ return 1; }" ctx))))
  (testing "a non-trivial $(...) needs InlineJavascriptRequirement"
    (is (thrown? clojure.lang.ExceptionInfo (expr/evaluate "$(1 + 2)" ctx)))))

;;; ---------------------------------------------------------------------------
;;; JavaScript evaluation (InlineJavascriptRequirement -> :js? true)
;;; ---------------------------------------------------------------------------

(def js {:js? true})

(deftest javascript-expression-test
  (testing "arithmetic expression"
    (is (= 3 (expr/evaluate "$(1 + 2)" ctx js))))

  (testing "references injected as JS objects"
    (is (= "HI" (expr/evaluate "$(inputs.message.toUpperCase())" ctx js)))
    (is (= 3 (expr/evaluate "$(inputs.xs.length)" ctx js))))

  (testing "${...} function body form"
    (is (= 60 (expr/evaluate "${ return inputs.xs[0] + inputs.xs[2] + 20; }" ctx js))))

  (testing "array/object results round-trip to Clojure data"
    (is (= [20 40 60]
           (expr/evaluate "${ return inputs.xs.map(function(x){ return x*2; }); }" ctx js)))
    (is (= {:doubled 84}
           (expr/evaluate "${ return {doubled: inputs.n * 2}; }" ctx js))))

  (testing "integer-valued results come back as integers"
    (is (= 84 (expr/evaluate "$(inputs.n * 2)" ctx js)))
    (is (= 2.5 (expr/evaluate "$(5 / 2)" ctx js)))))

(deftest contains-expression?-test
  (is (true? (expr/contains-expression? "a $(inputs.x) b")))
  (is (false? (expr/contains-expression? "no expressions here")))
  (is (false? (expr/contains-expression? "\\$(escaped)")))
  (is (false? (expr/contains-expression? 42))))

(deftest js-object-literal-expression-test
  (testing "$(...) is evaluated as an expression, so an object literal works"
    (is (= {:output 42}
           (expr/evaluate "$({'output': parseInt('42')})" {} {:js? true})))))

(deftest expression-lib-test
  (testing "expressionLib definitions are available to expressions"
    (is (= 6 (expr/evaluate "$(triple(2))"
                            {:fleur/expression-lib ["function triple(x) { return 3 * x; }"]}
                            {:js? true})))))

(deftest parameter-reference-escapes-test
  (testing "escaped quotes in bracketed keys, null, and array .length"
    (let [ctx {:inputs {:bar {(keyword "b'az") 1 (keyword "b\"az") 2} :xs [1 2 3]}}]
      (is (= 1 (expr/evaluate "$(inputs.bar['b\\'az'])" ctx)))
      (is (= 2 (expr/evaluate "$(inputs.bar[\"b\\\"az\"])" ctx)))
      (is (nil? (expr/evaluate "$(null)" ctx)))
      (is (= 3 (expr/evaluate "$(inputs.xs.length)" ctx))))))

(deftest interpolate-escapes-and-whitespace-test
  (let [ctx {:inputs {:x "v" :n 3 :o {:b 1 :a [1.5 "s"]}}}]
    (testing "backslash escapes follow cwl-utils interpolate"
      (is (= "$(inputs.x)" (expr/evaluate "\\$(inputs.x)" ctx)))
      (is (= "a \\ v" (expr/evaluate "a \\\\ $(inputs.x)" ctx)))
      (is (= "\\q v" (expr/evaluate "\\q $(inputs.x)" ctx))))
    (testing "non-string results are spliced as Python-style sorted JSON"
      (is (= "o={\"a\": [1.5, \"s\"], \"b\": 1}" (expr/evaluate "o=$(inputs.o)" ctx))))
    (testing "whitespace is stripped by default, kept on request"
      (is (= 3 (expr/evaluate "  $(inputs.n)\n" ctx)))
      (is (= "$(inputs.n)\n" (str "$(inputs.n)" "\n")))
      (is (= "3\n" (expr/evaluate "$(inputs.n)\n" ctx {:strip-whitespace? false}))))))

(deftest py-json-dumps-test
  (is (= "[1, 2.0, null, true, \"\\u00e9\"]" (expr/py-json-dumps [1 2.0 nil true "é"])))
  (is (= "1e-05" (expr/py-json-dumps 1e-5))))

(deftest js-array-apply-test
  (testing "Array.apply over an array-like works (Rhino language version 1.7)"
    (is (= {:o [0 1 2]}
           (expr/evaluate "${return {'o': Array.apply(null, {length: inputs.i}).map(Number.call, Number)};}"
                          {:inputs {:i 3}} {:js? true})))))
