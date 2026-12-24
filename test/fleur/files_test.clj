(ns fleur.files-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.files :as files])
  (:import [java.util.zip GZIPOutputStream]))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "fleur-files" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- view-of [name content]
  (let [f (io/file (temp-dir) name)]
    (spit f content)
    (files/view (str f))))

(deftest data-test
  (testing "data files open as data"
    (is (= {:a [1 2]} (view-of "x.json" "{\"a\": [1, 2]}")))
    (is (= [{:a 1} {:a 2}] (view-of "x.jsonl" "{\"a\": 1}\n\n{\"a\": 2}\n")))
    (is (= {:a #{1}} (view-of "x.edn" "{:a #{1}}")))
    (is (= {:class "Workflow"} (view-of "x.cwl" "class: Workflow\n")))
    (is (tagged-literal? (:x (view-of "x.edn" "{:x #object[foo 1]}"))) "unknown EDN tags are kept"))
  (testing "a scalar, an empty file"
    (is (= 3 (view-of "x.json" "3")))
    (is (= "" (view-of "x.log" ""))))
  (testing "what does not parse is shown as text"
    (is (= "{oops" (view-of "x.json" "{oops")))))

(deftest table-test
  (testing "a header row gives maps, with the columns in order"
    (is (= [{"id" "a" "n" "1"} {"id" "b" "n" "2"}] (view-of "x.csv" "id,n\na,1\nb,2\n")))
    (let [cols (map #(str "c" %) (range 20))]
      (is (= cols (keys (first (view-of "x.tsv" (str (str/join "\t" cols) "\n" (str/join "\t" (range 20))))))))))
  (testing "no header: rows of cells"
    (is (= [["chr1" "10" "20"] ["chr1" "30" "40"]] (view-of "x.tsv" "chr1\t10\t20\nchr1\t30\t40\n")))
    (is (= [["a" "b"] ["c"]] (view-of "x.tsv" "a\tb\nc\n")) "ragged rows"))
  (testing "comment lines are dropped, unless one is the header"
    (is (= [{"id" "a" "n" "1"}] (view-of "x.tsv" "# title\nid\tn\na\t1\n")))
    (is (= [{"id" "a" "n" "1"}] (view-of "x.tsv" "# title\n#id\tn\na\t1\n")))))

(deftest text-test
  (testing "gzipped text, also when longer than one read returns"
    (let [f (io/file (temp-dir) "x.txt.gz")
          s (apply str (repeat 20000 "line\n"))]
      (with-open [w (io/writer (GZIPOutputStream. (io/output-stream f)))] (.write w ^String s))
      (is (= s (files/view (str f))))))
  (testing "long text is cut, and data beyond the cap is text"
    (let [v (view-of "x.log" (apply str (repeat (inc files/max-text-chars) "x")))]
      (is (str/ends-with? v "characters)")))
    (with-redefs [files/max-data-bytes 3]
      (is (= "[1, 2]" (view-of "x.json" "[1, 2]")))))
  (testing "binary files are described"
    (is (= {:size 3 :binary? true} (dissoc (view-of "x.bam" "a\u0000b") :path))))
  (testing "file URIs, directories and missing files"
    (let [d (io/file (temp-dir) "a b")]
      (.mkdirs d)
      (spit (io/file d "x.json") "1")
      (is (= 1 (files/view (str (.toURI (io/file d "x.json"))))))
      (is (= ["x.json"] (keys (files/view d))))
      (is (nil? (files/view (io/file d "nope")))))))
