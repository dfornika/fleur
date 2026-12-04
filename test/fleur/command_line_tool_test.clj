(ns fleur.command-line-tool-test
  "Tests for behaviour we consider correct. These should stay green."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.data.json :as json]
            [clj-yaml.core :as yaml]
            [fleur.command-line-tool :as t]))

;;; ---------------------------------------------------------------------------
;;; Input value association
;;; ---------------------------------------------------------------------------

(deftest assoc-inputs-with-values-test
  (testing "provided job values are assoc'd under each input's :value"
    (is (= {:inputs {:message {:type "string" :value "hi"}}}
           (t/assoc-inputs-with-values
            {:inputs {:message {:type "string"}}}
            {:message "hi"}))))

  (testing "multiple inputs are all associated"
    (is (= {:inputs {:a {:value 1} :b {:value 2}}}
           (t/assoc-inputs-with-values
            {:inputs {:a {} :b {}}}
            {:a 1 :b 2})))))

;;; ---------------------------------------------------------------------------
;;; Default values
;;; ---------------------------------------------------------------------------

(deftest assoc-default-if-exists-test
  (testing "a :default becomes the :value"
    (is (= {:type "string" :default "d" :value "d"}
           (t/assoc-default-if-exists {:type "string" :default "d"}))))

  (testing "no :default leaves the input untouched"
    (is (= {:type "string"}
           (t/assoc-default-if-exists {:type "string"})))))

(deftest assoc-inputs-with-default-values-test
  (testing "defaults are applied per-input, others left alone"
    (is (= {:inputs {:m {:default "x" :value "x"} :n {}}}
           (t/assoc-inputs-with-default-values
            {:inputs {:m {:default "x"} :n {}}})))))

;;; ---------------------------------------------------------------------------
;;; Sorting by inputBinding position
;;; ---------------------------------------------------------------------------

(deftest input-sorter-test
  (testing "reads :position from :inputBinding"
    (is (= 3 (t/input-sorter [:a {:inputBinding {:position 3}}]))))

  (testing "defaults to 0 when no position is present"
    (is (= 0 (t/input-sorter [:a {}])))))

(deftest sort-inputs-test
  (testing "inputs are ordered by their binding position"
    (is (= [:b :a :c]
           (map first
                (t/sort-inputs
                 {:a {:inputBinding {:position 2}}
                  :b {:inputBinding {:position 1}}
                  :c {:inputBinding {:position 3}}}))))))

;;; ---------------------------------------------------------------------------
;;; Command line construction (CWL CommandLineTool algorithm)
;;; ---------------------------------------------------------------------------

(deftest build-command-line-scalar-inputs-test
  (testing "a string input is emitted as-is after baseCommand"
    (is (= '("echo" "Hello World")
           (:commandLine
            (t/build-command-line
             {:baseCommand "echo"
              :inputs {:message {:type "string" :value "Hello World"
                                 :inputBinding {:position 1}}}})))))

  (testing "a File input is resolved to its path"
    (is (= '("javac" "resources/Hello.java")
           (:commandLine
            (t/build-command-line
             {:baseCommand "javac"
              :inputs {:src {:type "File"
                             :value {:class "File" :path "resources/Hello.java"}
                             :inputBinding {:position 1}}}}))))))

(deftest build-command-line-base-command-test
  (testing "a vector baseCommand is spliced, not nested"
    (is (= '("tar" "--extract")
           (:commandLine
            (t/build-command-line {:baseCommand ["tar" "--extract"] :inputs {}})))))

  (testing "a missing baseCommand contributes nothing"
    (is (= '("value")
           (:commandLine
            (t/build-command-line
             {:inputs {:a {:type "string" :value "value"
                           :inputBinding {:position 1}}}}))))))

(deftest build-command-line-position-test
  (testing "inputs are ordered by inputBinding position, not map order"
    (is (= '("cmd" "B" "A")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs (array-map
                       :a {:type "string" :value "A" :inputBinding {:position 2}}
                       :b {:type "string" :value "B" :inputBinding {:position 1}})}))))))

(deftest build-command-line-prefix-test
  (testing "a prefix is emitted as a separate token by default"
    (is (= '("tar" "--file" "hello.tar")
           (:commandLine
            (t/build-command-line
             {:baseCommand "tar"
              :inputs {:tarfile {:type "string" :value "hello.tar"
                                 :inputBinding {:prefix "--file"}}}})))))

  (testing "separate=false concatenates prefix and value into one token"
    (is (= '("cmd" "-Ivalue")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:x {:type "string" :value "value"
                           :inputBinding {:prefix "-I" :separate false}}}}))))))

(deftest build-command-line-arguments-test
  (testing "arguments precede positioned inputs and keep their order"
    (is (= '("javac" "-d" "outdir" "Hello.java")
           (:commandLine
            (t/build-command-line
             {:baseCommand "javac"
              :arguments ["-d" "outdir"]
              :inputs {:src {:type "string" :value "Hello.java"
                             :inputBinding {:position 1}}}}))))))

(deftest build-command-line-record-test
  (testing "a record input's fields are bound (recursively) by their own inputBinding"
    (is (= '("echo" "3" "4")
           (:commandLine
            (t/build-command-line
             {:baseCommand "echo"
              :inputs {:point {:type {:type "record"
                                      :fields [{:name "x" :type "int" :inputBinding {:position 1}}
                                               {:name "y" :type "int" :inputBinding {:position 2}}]}
                               :value {:x 3 :y 4}}}})))))
  (testing "record field bindings interleave with other inputs by position"
    (is (= '("cmd" "A" "fx" "Z")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs (array-map
                       :rec {:type {:type "record"
                                    :fields [{:name "f" :type "string"
                                              :inputBinding {:position 2 :prefix "fx" :separate false}}]}
                             :value {:f ""}}
                       :a {:type "string" :value "A" :inputBinding {:position 1}}
                       :z {:type "string" :value "Z" :inputBinding {:position 3}})}))))))

(deftest build-command-line-boolean-test
  (testing "a true boolean emits only its prefix"
    (is (= '("cmd" "--verbose")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:v {:type "boolean" :value true
                           :inputBinding {:prefix "--verbose"}}}})))))

  (testing "a false boolean emits nothing"
    (is (= '("cmd")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:v {:type "boolean" :value false
                           :inputBinding {:prefix "--verbose"}}}}))))))

(deftest build-command-line-array-test
  (testing "an array with itemSeparator joins into one token"
    (is (= '("cmd" "-I" "a,b,c")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:xs {:type "array" :value ["a" "b" "c"]
                            :inputBinding {:prefix "-I" :itemSeparator ","}}}})))))

  (testing "an array without itemSeparator emits the prefix then each element"
    (is (= '("cmd" "-I" "a" "b")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:xs {:type "array" :value ["a" "b"]
                            :inputBinding {:prefix "-I"}}}}))))))

(deftest build-command-line-null-and-no-binding-test
  (testing "a null value contributes nothing"
    (is (= '("cmd")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:opt {:type "string" :value nil
                             :inputBinding {:prefix "--opt"}}}})))))

  (testing "an input without an inputBinding is not placed on the command line"
    (is (= '("cmd")
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:hidden {:type "string" :value "x"}}}))))))

;;; ---------------------------------------------------------------------------
;;; Command line construction with expression evaluation (2-arity)
;;; ---------------------------------------------------------------------------

(deftest build-command-line-literal-without-context-test
  (testing "without a context, expressions are emitted literally"
    (is (= '("javac" "-d" "$(runtime.outdir)" "Hello.java")
           (:commandLine
            (t/build-command-line
             {:baseCommand "javac"
              :arguments ["-d" "$(runtime.outdir)"]
              :inputs {:src {:type "string" :value "Hello.java"
                             :inputBinding {:position 1}}}}))))))

(deftest build-command-line-parameter-reference-test
  (testing "arguments' parameter references resolve against the context"
    (let [tool {:baseCommand "javac"
                :arguments ["-d" "$(runtime.outdir)"]
                :inputs {:src {:type "File"
                               :value {:class "File" :path "resources/Hello.java"}
                               :inputBinding {:position 1}}}}
          ctx (t/evaluation-context tool {:outdir "/tmp/out"})]
      (is (= '("javac" "-d" "/tmp/out" "resources/Hello.java")
             (:commandLine (t/build-command-line tool ctx)))))))

(deftest build-command-line-value-from-test
  (testing "an input inputBinding :valueFrom is evaluated with self = value"
    (let [tool {:baseCommand "echo"
                :inputs {:x {:type "string" :value "abc"
                             :inputBinding {:position 1 :valueFrom "$(self)-suffix"}}}}
          ctx (t/evaluation-context tool {})]
      (is (= '("echo" "abc-suffix")
             (:commandLine (t/build-command-line tool ctx)))))))

(deftest build-command-line-inline-javascript-test
  (testing "InlineJavascriptRequirement enables JS in expressions"
    (let [tool {:baseCommand "echo"
                :requirements [{:class "InlineJavascriptRequirement"}]
                :arguments [{:valueFrom "$(inputs.n * 2)"}]
                :inputs {:n {:type "int" :value 21}}}
          ctx (t/evaluation-context tool {})]
      (is (= '("echo" "42")
             (:commandLine (t/build-command-line tool ctx))))))

  (testing "without InlineJavascriptRequirement a JS expression is rejected"
    (let [tool {:baseCommand "echo"
                :arguments [{:valueFrom "$(inputs.n * 2)"}]
                :inputs {:n {:type "int" :value 21}}}
          ctx (t/evaluation-context tool {})]
      (is (thrown? clojure.lang.ExceptionInfo (t/build-command-line tool ctx))))))

;;; ---------------------------------------------------------------------------
;;; Glob matching for outputs
;;; ---------------------------------------------------------------------------

(deftest glob-pattern-to-regex-test
  (testing "* matches any run of characters, . is literal"
    (let [re (t/glob-pattern-to-regex "*.class")]
      (is (re-matches re "Hello.class"))
      (is (not (re-matches re "Hello.java")))))

  (testing "a plain filename only matches itself"
    (let [re (t/glob-pattern-to-regex "hello.txt")]
      (is (re-matches re "hello.txt"))
      (is (not (re-matches re "helloXtxt"))))))

(defn- with-temp-dir
  "Create a temp dir, call (f dir), then recursively delete it."
  [f]
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "fleur-test-" (System/nanoTime)))]
    (.mkdirs dir)
    (try
      (f dir)
      (finally
        (doseq [file (reverse (file-seq dir))]
          (.delete file))))))

(deftest glob-files-test
  (testing "only files matching the pattern are returned"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "a.class") "")
        (spit (io/file dir "b.class") "")
        (spit (io/file dir "c.java") "")
        (let [matches (t/glob-files (.getPath dir) "*.class")]
          (is (= 2 (count matches)))
          (is (= #{"a.class" "b.class"}
                 (set (map #(.getName (io/file %)) matches)))))))))

;;; ---------------------------------------------------------------------------
;;; Output binding branches that don't touch the filesystem
;;; ---------------------------------------------------------------------------

(deftest bind-outputs-test
  (testing "a tool with no outputs is returned unchanged"
    (let [tool {:baseCommand "echo"}]
      (is (= tool (t/bind-outputs tool)))))

  (testing "a required File output with no glob (no match) is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Did not find output file"
                          (t/bind-outputs {:outputs {:result {:type "File"
                                                              :outputBinding {}}}}))))
  (testing "an optional File output with no match is null"
    (is (= {:result nil}
           (:boundOutputs
            (t/bind-outputs {:outputs {:result {:type ["null" "File"]
                                                :outputBinding {}}}}))))))

;;; ---------------------------------------------------------------------------
;;; Output binding with a context: glob expressions, secondaryFiles, format
;;; ---------------------------------------------------------------------------

(deftest bind-outputs-collects-from-outdir-test
  (testing "files are collected from runtime.outdir, array output type"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "a.class") "")
        (spit (io/file dir "b.class") "")
        (let [tool {:outputs {:cls {:type "File[]" :outputBinding {:glob "*.class"}}}}
              ctx {:runtime {:outdir (.getPath dir)}}
              cls (:cls (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= 2 (count cls)))
          (is (= #{"a.class" "b.class"} (set (map :basename cls)))))))))

(deftest bind-outputs-glob-expression-test
  (testing "an outputBinding :glob expression is evaluated against the context"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "report.txt") "")
        (let [tool {:outputs {:r {:type "File" :outputBinding {:glob "$(inputs.name)"}}}}
              ctx {:runtime {:outdir (.getPath dir)} :inputs {:name "report.txt"}}
              r (:r (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= "report.txt" (:basename r))))))))

(deftest bind-outputs-secondary-files-test
  (testing "secondaryFiles are resolved by suffix and caret rules, if they exist"
    (with-temp-dir
      (fn [dir]
        (doseq [f ["reads.bam" "reads.bai" "reads.bam.md5"]]
          (spit (io/file dir f) ""))
        (let [tool {:outputs {:bam {:type "File"
                                    :outputBinding {:glob "reads.bam"}
                                    :secondaryFiles ["^.bai" ".md5"]}}}
              ctx {:runtime {:outdir (.getPath dir)}}
              bam (:bam (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= #{"reads.bai" "reads.bam.md5"}
                 (set (map :basename (:secondaryFiles bam))))))))))

(deftest bind-outputs-format-test
  (testing "an output :format is attached (and evaluated) on the bound File"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "d.txt") "")
        (let [tool {:outputs {:o {:type "File" :format "http://example.org/fmt"
                                  :outputBinding {:glob "d.txt"}}}}
              ctx {:runtime {:outdir (.getPath dir)}}
              o (:o (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= "http://example.org/fmt" (:format o))))))))

(deftest bind-outputs-load-contents-test
  (testing "loadContents attaches the file's contents to the bound File"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "data.txt") "line1\nline2\n")
        (let [tool {:outputs {:o {:type "File"
                                  :outputBinding {:glob "data.txt" :loadContents true}}}}
              ctx {:runtime {:outdir (.getPath dir)}}
              o (:o (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= "line1\nline2\n" (:contents o))))))))

(deftest bind-outputs-output-eval-test
  (testing "outputEval derives a scalar output from the globbed File(s) via self"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "count.txt") "  42\n")
        (let [tool {:requirements [{:class "InlineJavascriptRequirement"}]
                    :outputs {:n {:type "int"
                                  :outputBinding {:glob "count.txt"
                                                  :loadContents true
                                                  :outputEval "$(parseInt(self[0].contents))"}}}}
              ctx {:runtime {:outdir (.getPath dir)}}
              n (:n (:boundOutputs (t/bind-outputs tool ctx)))]
          (is (= 42 n)))))))

;;; ---------------------------------------------------------------------------
;;; Execution: stdin / stdout / stderr redirection
;;; ---------------------------------------------------------------------------

(deftest execute-stdout-redirection-test
  (testing "captured stdout is written to the named file under outdir"
    (with-temp-dir
      (fn [dir]
        (let [tool {:commandLine ["echo" "hello world"] :stdout "out.txt"}
              ctx {:runtime {:outdir (.getPath dir)}}
              result (t/execute tool ctx)]
          (is (zero? (:exit (:executionResult result))))
          (is (= "hello world" (str/trim (slurp (io/file dir "out.txt"))))))))))

(deftest execute-stdin-redirection-test
  (testing "stdin is redirected from the named file"
    (with-temp-dir
      (fn [dir]
        (let [in (io/file dir "in.txt")]
          (spit in "piped content")
          (let [tool {:commandLine ["cat"] :stdin (.getPath in) :stdout "o.txt"}
                ctx {:runtime {:outdir (.getPath dir)}}]
            (t/execute tool ctx)
            (is (= "piped content" (slurp (io/file dir "o.txt"))))))))))

(deftest execute-env-var-requirement-test
  (testing "EnvVarRequirement variables (incl. expressions) are set in the env"
    (with-temp-dir
      (fn [dir]
        (let [tool {:commandLine ["sh" "-c" "printf %s \"$GREETING\""]
                    :requirements [{:class "EnvVarRequirement"
                                    :envDef {:GREETING "$(inputs.msg)"}}]
                    :inputs {:msg {:type "string" :value "hi there"}}
                    :stdout "o.txt"}
              ctx (t/evaluation-context tool {:outdir (.getPath dir)})]
          (t/execute tool ctx)
          (is (= "hi there" (slurp (io/file dir "o.txt")))))))))

;;; ---------------------------------------------------------------------------
;;; End-to-end run
;;; ---------------------------------------------------------------------------

(deftest run-end-to-end-test
  (testing "run builds runtime + context, executes, and binds outputs"
    (let [tool {:baseCommand "echo"
                :arguments ["hi there"]
                :stdout "message.txt"
                :inputs {}
                :outputs {:out {:type "File" :outputBinding {:glob "message.txt"}}}}
          result (t/run tool {})
          out (:out (:boundOutputs result))]
      (is (zero? (:exit (:executionResult result))))
      (is (= "message.txt" (:basename out)))
      (is (= "hi there" (str/trim (slurp (:path out))))))))

(deftest expand-std-stream-outputs-test
  (testing "type: stdout becomes a File globbing a generated stdout filename"
    (let [t (t/expand-std-stream-outputs {:outputs {:out {:type "stdout"}}})]
      (is (= "out.stdout" (:stdout t)))
      (is (= {:type "File" :outputBinding {:glob "out.stdout"}} (get-in t [:outputs :out])))))
  (testing "an explicit stdout filename is preserved; stderr shorthand too"
    (let [t (t/expand-std-stream-outputs {:stdout "log.txt"
                                          :outputs {:o {:type "stdout"} :e {:type "stderr"}}})]
      (is (= "log.txt" (:stdout t)))
      (is (= "log.txt" (get-in t [:outputs :o :outputBinding :glob])))
      (is (= "e.stderr" (:stderr t)))
      (is (= "e.stderr" (get-in t [:outputs :e :outputBinding :glob])))))
  (testing "other output fields and outputBinding options are preserved, not overwritten"
    (let [t (t/expand-std-stream-outputs
             {:outputs {:out {:type "stdout"
                              :format "edam:format_1964"
                              :secondaryFiles [".idx"]
                              :doc "the captured log"
                              :outputBinding {:loadContents true
                                              :outputEval "$(self[0].contents)"}}}})
          spec (get-in t [:outputs :out])]
      (is (= "File" (:type spec)))
      (is (= "out.stdout" (get-in spec [:outputBinding :glob])) "glob is added")
      (is (= "edam:format_1964" (:format spec)) ":format preserved")
      (is (= [".idx"] (:secondaryFiles spec)) ":secondaryFiles preserved")
      (is (= "the captured log" (:doc spec)) ":doc preserved")
      (is (true? (get-in spec [:outputBinding :loadContents])) "outputBinding :loadContents preserved")
      (is (= "$(self[0].contents)" (get-in spec [:outputBinding :outputEval])) "outputEval preserved"))))

(deftest run-stdout-shorthand-test
  (testing "a type: stdout output collects the captured stdout as a File"
    (let [tool {:baseCommand "echo" :arguments ["from stdout shorthand"]
                :inputs {} :outputs {:out {:type "stdout"}}}
          out (:out (:boundOutputs (t/run tool {})))]
      (is (= "from stdout shorthand" (str/trim (slurp (:path out))))))))

(deftest run-tar-extract-integration-test
  (testing "the tar_extract sample runs end-to-end: a relative input path is
            resolved to absolute, tar runs in outdir, and the output is bound"
    (let [tool (yaml/parse-string (slurp (io/resource "tar_extract.cwl")))
          job  (json/read-str (slurp (io/resource "tar_extract-job.json")) :key-fn keyword)
          ;; The job's File path ("hello.tar") is relative to the job file's
          ;; directory (resources/).
          result (t/run tool job {:job-basedir "resources"})
          out (:example_out (:boundOutputs result))]
      (is (str/ends-with? (nth (:commandLine result) 3) "/resources/hello.tar")
          "the relative tarfile path was resolved to an absolute path")
      (is (zero? (:exit (:executionResult result))))
      (is (= "hello.txt" (:basename out)))
      (is (.exists (io/file (:path out)))))))

;;; ---------------------------------------------------------------------------
;;; cwltool-compatible binding: unions, nested bindings, shell commands
;;; ---------------------------------------------------------------------------

(deftest build-command-line-compound-types-test
  (testing "a union-typed input binds against the matching member (no crash)"
    (is (= ["echo" "-x" "a" "b"]
           (:commandLine
            (t/build-command-line
             {:baseCommand "echo"
              :inputs {:x {:type ["null" {:type "array" :items "string"}]
                           :value ["a" "b"]
                           :inputBinding {:prefix "-x"}}}})))))
  (testing "an array type's own inputBinding applies to each item"
    (is (= ["bwa" "-YYY" "a" "-YYY" "b"]
           (:commandLine
            (t/build-command-line
             {:baseCommand "bwa"
              :inputs {:reads {:type {:type "array" :items "string"
                                      :inputBinding {:prefix "-YYY"}}
                               :value ["a" "b"]
                               :inputBinding {:position 1}}}})))))
  (testing "record field bindings nest under the record's position"
    (is (= ["cmd" "-a" "-b" "1" "-c" "2" "-d" "-e" "3"]
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:a {:type {:type "record"
                                  :fields [{:name "file:///t#a/b" :type "int" :inputBinding {:prefix "-b" :position 1}}
                                           {:name "file:///t#a/c" :type "int" :inputBinding {:prefix "-c" :position 3}}]}
                           :value {:b 1 :c 2}
                           :inputBinding {:prefix "-a" :position 5}}
                       :d {:type {:type "record"
                                  :fields [{:name "e" :type "int" :inputBinding {:prefix "-e" :position 2}}]}
                           :value {:e 3}
                           :inputBinding {:prefix "-d" :position 6}}}})))))
  (testing "a null input is skipped even with a valueFrom"
    (is (= ["cmd"]
           (:commandLine
            (t/build-command-line
             {:baseCommand "cmd"
              :inputs {:x {:type ["null" "string"] :value nil
                           :inputBinding {:valueFrom "constant"}}}}
             {:inputs {:x nil} :runtime {}}))))))

(deftest build-command-line-position-expression-test
  (testing "positions may be expressions; a null argument position means 0"
    (let [tool {:baseCommand "echo"
                :requirements [{:class "InlineJavascriptRequirement"}]
                :inputs {:one {:type "int" :value 1 :inputBinding {:position "$(self)"}}
                         :two {:type "int" :value 2
                               :inputBinding {:valueFrom "c" :position "${return self+1;}"}}}
                :arguments [{:position "${return 2;}" :valueFrom "b"}
                            {:position "${return null;}" :valueFrom "a"}]}
          ctx (t/evaluation-context tool {})]
      (is (= ["echo" "a" "1" "b" "c"] (:commandLine (t/build-command-line tool ctx)))))))

(deftest format-number-test
  (is (= "0.00001" (t/format-number 0.00001)))
  (is (= "0.0000123" (t/format-number 1.23e-05)))
  (is (= "123000" (t/format-number 1.23e5)))
  (is (= "4.2" (t/format-number 4.2)))
  (is (= "42" (t/format-number 42))))

(deftest shell-command-requirement-test
  (testing "tokens are quoted and joined into one /bin/sh -c script"
    (is (= ["/bin/sh" "-c" "echo 'a b' 'it'\"'\"'s' plain"]
           (:commandLine
            (t/build-command-line
             {:baseCommand "echo"
              :requirements [{:class "ShellCommandRequirement"}]
              :arguments ["a b" "it's" "plain"]
              :inputs {}})))))
  (testing "shellQuote: false emits a token raw"
    (is (= ["/bin/sh" "-c" "echo foo 1>&2"]
           (:commandLine
            (t/build-command-line
             {:requirements [{:class "ShellCommandRequirement"}]
              :arguments [{:valueFrom "echo foo 1>&2" :shellQuote false}]
              :inputs {}}
             {:inputs {} :runtime {}})))))
  (testing "the script runs through /bin/sh"
    (let [tool {:requirements [{:class "ShellCommandRequirement"}]
                :arguments [{:valueFrom "expr 1 + 2 > out.txt" :shellQuote false}]
                :inputs {}
                :outputs {:o {:type "File" :outputBinding {:glob "out.txt"}}}}
          out (:o (:boundOutputs (t/run tool {})))]
      (is (= "3" (str/trim (slurp (:path out))))))))

;;; ---------------------------------------------------------------------------
;;; Output collection
;;; ---------------------------------------------------------------------------

(deftest bind-outputs-file-metadata-test
  (testing "a globbed File carries location, size and sha1 checksum"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "hello.txt") "Hello world!\n")
        (let [tool {:outputs {:o {:type "File" :outputBinding {:glob "hello.txt"}}}}
              o (:o (:boundOutputs (t/bind-outputs tool {:runtime {:outdir (.getPath dir)}})))]
          (is (= 13 (:size o)))
          (is (= "sha1$47a013e660d408619d894b20806b1d5086aab03b" (:checksum o)))
          (is (str/starts-with? (:location o) "file:///"))
          (is (= ["hello" ".txt"] [(:nameroot o) (:nameext o)])))))))

(deftest bind-outputs-cwl-output-json-test
  (testing "cwl.output.json in the outdir is the output object"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "x.txt") "x")
        (spit (io/file dir "cwl.output.json")
              "{\"n\": 3, \"f\": {\"class\": \"File\", \"location\": \"x.txt\"}}")
        (let [tool {:outputs {:n {:type "int"} :f {:type "File"}}}
              out (:boundOutputs (t/bind-outputs tool {:runtime {:outdir (.getPath dir)}}))]
          (is (= 3 (:n out)))
          (is (= (str (io/file dir "x.txt")) (get-in out [:f :path])))
          (is (= 1 (get-in out [:f :size]))))))))

(deftest bind-outputs-directory-and-record-test
  (testing "a Directory glob and a record output collected field by field"
    (with-temp-dir
      (fn [dir]
        (.mkdirs (io/file dir "d"))
        (spit (io/file dir "d" "a.txt") "a")
        (spit (io/file dir "b.txt") "b")
        (let [tool {:outputs {:d {:type "Directory" :outputBinding {:glob "d"}}
                              :r {:type {:type "record"
                                         :fields [{:name "file:///t#r/b" :type "File"
                                                   :outputBinding {:glob "b.txt"}}]}}}}
              out (:boundOutputs (t/bind-outputs tool {:runtime {:outdir (.getPath dir)}}))]
          (is (= "Directory" (get-in out [:d :class])))
          (is (= "b.txt" (get-in out [:r :b :basename]))))))))

(deftest bind-outputs-exit-code-test
  (testing "outputEval can read runtime.exitCode"
    (let [tool {:outputs {:code {:type "int" :outputBinding {:outputEval "$(runtime.exitCode)"}}}
                :executionResult {:exit 7}}]
      (is (= 7 (:code (:boundOutputs (t/bind-outputs tool {:runtime {:outdir "/tmp"}}))))))))

(deftest expand-stdin-input-test
  (testing "an input of type stdin becomes a File read as the tool's stdin"
    (let [tool (t/expand-std-stream-outputs
                {:inputs {:file1 {:type "stdin"}} :outputs {}})]
      (is (= "File" (get-in tool [:inputs :file1 :type])))
      (is (= "$(inputs.file1.path)" (:stdin tool))))))
