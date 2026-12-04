(ns fleur.types-test
  (:require [clojure.test :refer [deftest testing is]]
            [fleur.types :as types]))

(deftest kind-test
  (testing "primitive names (strings or keywords) and DSL strings"
    (is (= "File" (types/kind "File")))
    (is (= "int" (types/kind :int)))
    (is (= "union" (types/kind "int?")))
    (is (= "array" (types/kind "File[]"))))
  (testing "schema maps and unions"
    (is (= "array" (types/kind {:type "array" :items "string"})))
    (is (= "record" (types/kind {:type "record" :fields []})))
    (is (= "union" (types/kind ["null" "File"]))))
  (testing "named types resolve through SchemaDefRequirement"
    (let [tool {:requirements [{:class "SchemaDefRequirement"
                                :types [{:name "file:///x.yml#Hello" :type "record"
                                         :fields [{:name "file:///x.yml#Hello/a" :type "string"}]}]}]}
          defs (types/schema-defs tool)]
      (is (= "record" (types/kind "file:///x.yml#Hello" defs)))
      (is (= ["a"] (map :name (types/record-fields "file:///x.yml#Hello" defs)))))))

(deftest matches-test
  (is (types/matches? "int" 3))
  (is (not (types/matches? "int" "3")))
  (is (types/matches? "float" 3))
  (is (types/matches? ["null" "File"] nil))
  (is (types/matches? {:type "array" :items "string"} ["a" "b"]))
  (is (not (types/matches? {:type "array" :items "string"} ["a" 1])))
  (is (types/matches? {:type "enum" :symbols ["file:///t.cwl#e/a" "file:///t.cwl#e/b"]} "b"))
  (is (types/matches? "Directory" {:class "Directory" :path "/x"}))
  (testing "select-member picks the first matching union member"
    (is (= "int" (types/select-member ["null" "string" "int"] 5)))
    (is (= {:type "array" :items "int"}
           (types/select-member ["null" {:type "array" :items "int"}] [1 2])))))

(deftest shortname-test
  (is (= "x" (types/shortname "file:///a/b.cwl#rec/x")))
  (is (= "x" (types/shortname "x")))
  (is (= "HelloType" (types/fragment "file:///a/b.yml#HelloType"))))
