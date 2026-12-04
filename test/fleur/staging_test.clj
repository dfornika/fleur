(ns fleur.staging-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [fleur.staging :as stg])
  (:import [java.nio.file Files LinkOption]))

(defn- with-temp-dir [f]
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "fleur-stg-" (System/nanoTime)))]
    (.mkdirs dir)
    (try (f dir)
         (finally (doseq [x (reverse (file-seq dir))] (.delete x))))))

;;; ---------------------------------------------------------------------------
;;; Path resolution and metadata
;;; ---------------------------------------------------------------------------

(deftest resolve-file-test
  (testing "relative paths become absolute with populated metadata"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "reads.fastq.gz") "data")
        (let [resolved (stg/resolve-file (.getPath dir)
                                         {:class "File" :path "reads.fastq.gz"})]
          (is (= (.getPath (io/file dir "reads.fastq.gz")) (:path resolved)))
          (is (= "reads.fastq.gz" (:basename resolved)))
          (is (= (.getPath dir) (:dirname resolved)))
          (is (= "reads.fastq" (:nameroot resolved)))
          (is (= ".gz" (:nameext resolved)))
          (is (= 4 (:size resolved)))))))

  (testing "a dotfile has no extension"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir ".bashrc") "")
        (let [r (stg/resolve-file (.getPath dir) {:class "File" :path ".bashrc"})]
          (is (= ".bashrc" (:nameroot r)))
          (is (= "" (:nameext r)))))))

  (testing "an already-absolute path is left absolute"
    (is (= "/etc/hosts"
           (:path (stg/resolve-file "/whatever" {:class "File" :path "/etc/hosts"})))))

  (testing "non-File values pass through"
    (is (= 42 (stg/resolve-file "/base" 42)))))

(deftest resolve-inputs-test
  (testing "File inputs (including arrays) are resolved against base-dir"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "a.txt") "")
        (let [tool {:inputs {:f {:type "File"
                                 :value {:class "File" :path "a.txt"}}
                             :n {:type "int" :value 5}}}
              resolved (stg/resolve-inputs tool (.getPath dir))]
          (is (= (.getPath (io/file dir "a.txt"))
                 (get-in resolved [:inputs :f :value :path])))
          (is (= 5 (get-in resolved [:inputs :n :value]))))))))

(deftest load-contents-inputs-test
  (testing "loadContents attaches file contents only to inputs that request it"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "read.txt") "hello\ncontents\n")
        (spit (io/file dir "skip.txt") "not loaded\n")
        (let [tool {:inputs {:loaded  {:type "File" :loadContents true
                                       :value {:class "File" :path "read.txt"}}
                             :plain   {:type "File"
                                       :value {:class "File" :path "skip.txt"}}}}
              out (-> tool (stg/resolve-inputs (.getPath dir)) stg/load-contents-inputs)]
          (is (= "hello\ncontents\n" (get-in out [:inputs :loaded :value :contents])))
          (is (nil? (get-in out [:inputs :plain :value :contents]))))))))

(deftest load-contents-size-limit-test
  (testing "a file 64 KiB or smaller loads"
    (with-temp-dir
      (fn [dir]
        (let [f (io/file dir "ok.txt")]
          (spit f (apply str (repeat stg/load-contents-limit \a)))
          (is (= stg/load-contents-limit (count (stg/load-contents (.getPath f)))))))))
  (testing "a file larger than 64 KiB raises a fatal error (no truncation)"
    (with-temp-dir
      (fn [dir]
        (let [f (io/file dir "big.txt")]
          (spit f (apply str (repeat (inc stg/load-contents-limit) \a)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"64 KiB"
                                (stg/load-contents (.getPath f)))))))))

;;; ---------------------------------------------------------------------------
;;; Staging into a working directory
;;; ---------------------------------------------------------------------------

(deftest stage-file-copy-test
  (testing "a file is copied into the target dir and its path updated"
    (with-temp-dir
      (fn [dir]
        (let [src-dir (io/file dir "src") tgt (io/file dir "work")]
          (.mkdirs src-dir) (.mkdirs tgt)
          (spit (io/file src-dir "in.txt") "payload")
          (let [staged (stg/stage-file! (.getPath tgt)
                                        {:class "File"
                                         :path (.getPath (io/file src-dir "in.txt"))
                                         :basename "in.txt"})]
            (is (= (.getPath (io/file tgt "in.txt")) (:path staged)))
            (is (.exists (io/file tgt "in.txt")))
            (is (= "payload" (slurp (io/file tgt "in.txt"))))))))))

(deftest stage-file-symlink-test
  (testing "symlink method creates a symbolic link"
    (with-temp-dir
      (fn [dir]
        (let [src (io/file dir "orig.txt") tgt (io/file dir "work")]
          (.mkdirs tgt)
          (spit src "x")
          (stg/stage-file! (.getPath tgt)
                           {:class "File" :path (.getPath src) :basename "orig.txt"}
                           {:method :symlink})
          (is (Files/isSymbolicLink (.toPath (io/file tgt "orig.txt")))))))))

(deftest stage-inputs-test
  (testing "all File inputs are staged into the target dir"
    (with-temp-dir
      (fn [dir]
        (let [tgt (io/file dir "work")]
          (.mkdirs tgt)
          (spit (io/file dir "data.bam") "bam")
          (let [tool {:inputs {:bam {:type "File"
                                     :value {:class "File"
                                             :path (.getPath (io/file dir "data.bam"))
                                             :basename "data.bam"}}}}
                staged (stg/stage-inputs! tool (.getPath tgt))]
            (is (= (.getPath (io/file tgt "data.bam"))
                   (get-in staged [:inputs :bam :value :path])))
            (is (.exists (io/file tgt "data.bam")))))))))

;;; ---------------------------------------------------------------------------
;;; InitialWorkDirRequirement
;;; ---------------------------------------------------------------------------

(deftest initial-work-dir-literal-content-test
  (testing "a Dirent with literal string content writes a file"
    (with-temp-dir
      (fn [dir]
        (let [tool {:requirements [{:class "InitialWorkDirRequirement"
                                    :listing [{:entryname "config.txt"
                                               :entry "hello config"}]}]}]
          (stg/initial-work-dir! tool (.getPath dir))
          (is (= "hello config" (slurp (io/file dir "config.txt")))))))))

(deftest initial-work-dir-expression-content-test
  (testing "a Dirent :entry expression is evaluated for its content"
    (with-temp-dir
      (fn [dir]
        (let [tool {:requirements [{:class "InitialWorkDirRequirement"
                                    :listing [{:entryname "greeting.txt"
                                               :entry "$(inputs.msg)"}]}]}
              ctx {:inputs {:msg "hi there"}}]
          (stg/initial-work-dir! tool (.getPath dir) ctx false)
          (is (= "hi there" (slurp (io/file dir "greeting.txt")))))))))

(deftest initial-work-dir-file-entry-test
  (testing "a File listing entry is copied into the working directory"
    (with-temp-dir
      (fn [dir]
        (let [src (io/file dir "template.txt") work (io/file dir "work")]
          (.mkdirs work)
          (spit src "template body")
          (let [tool {:requirements [{:class "InitialWorkDirRequirement"
                                      :listing [{:class "File"
                                                 :path (.getPath src)
                                                 :basename "template.txt"}]}]}]
            (stg/initial-work-dir! tool (.getPath work))
            (is (= "template body" (slurp (io/file work "template.txt"))))))))))

(deftest location-test
  (testing "file URIs and relative locations are percent-decoded"
    (is (= "/a b/c#d" (stg/location->path "file:///a%20b/c%23d")))
    (is (= "A:Gln2Cys" (stg/location->path "A%3AGln2Cys"))))
  (testing "paths become file:// URIs with unsafe characters escaped"
    (is (= "file:///tmp/a%20b/c%23d" (stg/path->location "/tmp/a b/c#d")))))

(deftest file-literal-test
  (testing "a File literal (contents, no location) is materialized"
    (let [f (stg/resolve-file "/" {:class "File" :basename "x.txt" :contents "hi"})]
      (is (= "hi" (slurp (:path f))))
      (is (= "x.txt" (:basename f)))
      (is (= 2 (:size f)))))
  (testing "a Directory literal is created with its listing"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "a.txt") "a")
        (let [d (stg/resolve-file (.getPath dir)
                                  {:class "Directory" :basename "d"
                                   :listing [{:class "File" :path "a.txt"}
                                             {:class "File" :basename "b.txt" :contents "b"}]})]
          (is (= "d" (:basename d)))
          (is (= #{"a.txt" "b.txt"} (set (map :basename (:listing d)))))
          (is (= "a" (slurp (io/file (:path d) "a.txt")))))))))

(deftest resolve-value-record-test
  (testing "Files nested in record values are resolved"
    (with-temp-dir
      (fn [dir]
        (spit (io/file dir "a.txt") "a")
        (let [v (stg/resolve-value (.getPath dir) {:f1 {:class "File" :location "a.txt"}})]
          (is (= (str (io/file dir "a.txt")) (get-in v [:f1 :path]))))))))

(deftest finalize-output-test
  (testing "final Files get checksum/size; Directories a deep listing; contents dropped"
    (with-temp-dir
      (fn [dir]
        (.mkdirs (io/file dir "sub"))
        (spit (io/file dir "sub" "x.txt") "x")
        (let [out (stg/finalize-output
                   {:d {:class "Directory" :path (.getPath dir)}
                    :f {:class "File" :path (str (io/file dir "sub" "x.txt")) :contents "x"}})]
          (is (= "sha1$11f6ad8ec52a2984abaafd7c3b516503785c2072" (get-in out [:f :checksum])))
          (is (not (contains? (:f out) :contents)))
          (is (= "x.txt" (get-in out [:d :listing 0 :listing 0 :basename]))))))))

(deftest expand-formats-test
  (is (= {:class "File" :path "/x" :format "http://edamontology.org/format_1929"}
         (stg/expand-formats {:class "File" :path "/x" :format "edam:format_1929"}
                             {"edam" "http://edamontology.org/"}))))

;;; ---------------------------------------------------------------------------
;;; Renamed inputs, secondaryFiles layout, InplaceUpdate, absolute entrynames
;;; ---------------------------------------------------------------------------

(deftest explicit-basename-kept-test
  (with-temp-dir
    (fn [dir]
      (spit (io/file dir "whale.txt") "x")
      (let [f (stg/resolve-file (str dir) {:class "File" :location "whale.txt" :basename "badger.txt"})]
        (is (= "badger.txt" (:basename f)))
        (is (= ["badger" ".txt"] [(:nameroot f) (:nameext f)]))
        (is (= (.getPath (io/file dir "whale.txt")) (:path f)))))))

(deftest stage-renamed-inputs-test
  (with-temp-dir
    (fn [dir]
      (spit (io/file dir "a.txt") "a")
      (.mkdirs (io/file dir "sub" "testdir"))
      (spit (io/file dir "sub" "idx") "i")
      (let [res #(stg/resolve-file (str dir) %)
            plain (res {:class "File" :location "a.txt"})
            renamed (res {:class "File" :location "a.txt" :basename "b.txt"})
            with-sf (res {:class "File" :location "a.txt"
                          :secondaryFiles [{:class "File" :location "sub/idx"}
                                           {:class "Directory" :location "sub/testdir" :basename "xdir"}]})
            in-dir (io/file dir "in")]
        (is (not (stg/needs-staging? plain)))
        (is (stg/needs-staging? renamed))
        (is (stg/needs-staging? with-sf))
        (let [tool (stg/stage-renamed-inputs! {:inputs {:p {:value plain}
                                                        :r {:value renamed}
                                                        :s {:value [with-sf]}}}
                                              (str in-dir))
              r (get-in tool [:inputs :r :value])
              s (get-in tool [:inputs :s :value 0])]
          (is (= plain (get-in tool [:inputs :p :value])) "in-place inputs are untouched")
          (is (= "b.txt" (.getName (io/file (:path r)))))
          (is (= "a" (slurp (:path r))))
          (is (= (:dirname s) (.getParent (io/file (:path (first (:secondaryFiles s)))))))
          (is (= ["idx" "xdir"] (mapv #(.getName (io/file (:path %))) (:secondaryFiles s))))
          (is (.isDirectory (io/file (:dirname s) "xdir"))))))))

(deftest iwd-inplace-and-absolute-test
  (with-temp-dir
    (fn [dir]
      (let [src (io/file dir "data.txt")
            out (doto (io/file dir "out") .mkdirs)
            abs (io/file dir "abs")
            f {:class "File" :path (.getPath src)}]
        (spit src "1")
        (testing "InplaceUpdate: a writable entry is a symlink to the original"
          (let [tool {:requirements {:InitialWorkDirRequirement {:listing [{:entry f :writable true}]}
                                     :InplaceUpdateRequirement {:inplaceUpdate true}}}]
            (stg/initial-work-dir! tool (str out))
            (is (Files/isSymbolicLink (.toPath (io/file out "data.txt"))))
            (spit (io/file out "data.txt") "2")
            (is (= "2" (slurp src)))))
        (testing "an absolute entryname is staged under the absolute root and reported"
          (let [tool {:requirements {:InitialWorkDirRequirement
                                     {:listing [{:entry f :entryname "/mnt/x/in.txt"}]}}}
                staged (stg/initial-work-dir! tool (str out) nil false (str abs))]
            (is (= [{:host (.getPath (io/file abs "mnt/x/in.txt")) :container "/mnt/x/in.txt" :writable false}]
                   (:fleur/absolute-entries (meta staged))))
            (is (= "2" (slurp (io/file abs "mnt/x/in.txt"))))))))))
