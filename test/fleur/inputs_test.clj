(ns fleur.inputs-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.inputs :as in]
            [fleur.preprocess :as pre]
            [fleur.process :as process]))

(def data-dir (.getCanonicalPath (io/file "workflows/test-data/short-reads")))
(defn- fq [n] (str data-dir "/fastq/" n))

(def read-qc (delay (pre/preprocess-file "workflows/read-qc/read-qc.cwl" {})))

(defn- temp-dir []
  (doto (io/file (System/getProperty "java.io.tmpdir") (str "fleur-inputs-" (System/nanoTime)))
    (.mkdirs)))

(defn- error-msgs [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (is (= :input (:fleur/error (ex-data e))))
         (:errors (ex-data e)))))

;; A small process exercising every flag kind, without preprocessing.
(def doc
  {:class "CommandLineTool"
   :inputs {:ref {:type "File"}
            :threads {:type "int" :default 4}
            :ratio {:type ["null" "double"]}
            :verbose {:type "boolean" :default false}
            :mode {:type {:type "enum" :symbols ["fast" "slow"]}}
            :label {:type ["null" "string"]}
            :reads {:type {:type "array" :items "File"}}
            :tags {:type ["null" {:type "array" :items "string"}]}
            :opts {:type ["null" {:type "array" :items {:type "array" :items "int"}}]}}})

(defn- build [args & [opts]]
  (in/build-job doc {} (merge {:args args :cwd data-dir} opts)))

(deftest flags-test
  (testing "values are parsed by declared type"
    (let [{:keys [job]} (build ["--ref" "reference.fasta" "--threads" "8" "--ratio=0.5"
                                "--verbose" "--mode" "slow" "--label" "a b"
                                "--reads" "fastq/sampleA_R1.fastq.gz" "fastq/sampleA_R2.fastq.gz"
                                "--tags" "x" "--tags" "y" "--opts" "[[1, 2], [3]]"])]
      (is (= {:class "File" :path (str data-dir "/reference.fasta")} (:ref job)))
      (is (= 8 (:threads job)))
      (is (= 0.5 (:ratio job)))
      (is (true? (:verbose job)))
      (is (= "slow" (:mode job)))
      (is (= "a b" (:label job)))
      (is (= [(fq "sampleA_R1.fastq.gz") (fq "sampleA_R2.fastq.gz")] (map :path (:reads job))))
      (is (= ["x" "y"] (:tags job)))
      (is (= [[1 2] [3]] (:opts job)))))
  (testing "booleans: --no-x and --x=false; dashes and underscores are interchangeable"
    (is (false? (:verbose (:job (build ["--no-verbose"]))))))
  (testing "a quoted glob expands to its sorted matches"
    (is (= (map fq ["sampleA_R1.fastq.gz" "sampleB_R1.fastq.gz" "sampleC_R1.fastq.gz" "sampleD_R1.fastq.gz"])
           (map :path (:reads (:job (build ["--reads" "fastq/*_R1.fastq.gz"]))))))
    (is (= (map fq ["sampleA_R1.fastq.gz" "sampleA_R2.fastq.gz"])
           (map :path (:reads (:job (build ["--reads" "fastq/sampleA_R{1,2}.fastq.gz"])))))))
  (testing "flags override the job file"
    (is (= {:threads 2 :mode "fast"}
           (:job (in/build-job doc {:threads 1 :mode "fast"} {:args ["--threads" "2"] :cwd data-dir})))))
  (testing "--help asks for the input help"
    (is (:help? (build ["--threads" "2" "--help"])))))

(deftest flag-errors-test
  (testing "every problem is reported at once, with readable messages"
    (let [errs (error-msgs #(build ["--ref" "nope.fa" "--threads" "many" "--mode" "fats" "--reads" "fastq/*.bam"]))]
      (is (some #(str/includes? % "--ref: file not found: nope.fa") errs))
      (is (some #(str/includes? % "--threads: expected an integer, got \"many\"") errs))
      (is (some #(str/includes? % "--mode: expected one of fast, slow, got \"fats\" (did you mean fast?)") errs))
      (is (some #(str/includes? % "--reads: no files match fastq/*.bam") errs))))
  (testing "unknown flags get a did-you-mean"
    (is (some #(str/includes? % "unknown input --thread (did you mean --threads?)")
              (error-msgs #(build ["--thread" "2"])))))
  (testing "a missing value and a repeated scalar"
    (is (some #(str/includes? % "--mode: missing value") (error-msgs #(build ["--mode"]))))
    (is (some #(str/includes? % "--threads given more than once")
              (error-msgs #(build ["--threads" "1" "--threads" "2"]))))))

(deftest fleur-options-after-document-test
  (let [arity {"outdir" 1 "o" 1 "quiet" 0 "q" 0}]
    (is (= {:raw {:threads ["2"]} :fleur-args ["--outdir" "out" "-q"] :help? false}
           (in/parse-args (in/declared-inputs doc) ["--outdir" "out" "--threads" "2" "-q"] arity)))))

(deftest missing-required-test
  (is (= ["ref" "mode" "reads"]
         (map :id (in/missing-required (in/declared-inputs doc) {})))))

(deftest samplesheet-test
  (testing "a CSV sheet fills an array of records; empty optional cells are null"
    (let [{:keys [job warnings]} (in/build-job @read-qc {} {:args ["--samples" "samplesheet-full.csv"] :cwd data-dir})
          samples (:samples job)]
      (is (= ["sampleA" "sampleB" "sampleC" "sampleD"] (map :id samples)))
      (is (= (fq "sampleA_R2.fastq.gz") (get-in samples [0 :r2 :path])))
      (is (contains? (nth samples 3) :r2))
      (is (nil? (:r2 (nth samples 3))))
      (is (= ["samplesheet-full.csv: ignoring columns group, paired (not a field of record{id: string, r1: File, r2: File?})"]
             warnings))))
  (testing "sheet paths resolve against the sheet's directory, from any cwd"
    (is (= (fq "sampleB_R1.fastq.gz")
           (get-in (:job (in/build-job @read-qc {} {:args ["--samples" (str data-dir "/samplesheet.csv")]
                                                    :cwd (System/getProperty "java.io.tmpdir")}))
                   [:samples 1 :r1 :path]))))
  (testing "TSV, JSON-lines and YAML sheets"
    (let [d (temp-dir)]
      (spit (io/file d "s.tsv") (str "ID\tR1\n" "x\t" (fq "sampleA_R1.fastq.gz") "\n"))
      (spit (io/file d "s.jsonl") (str "{\"id\": \"y\", \"r1\": \"" (fq "sampleB_R1.fastq.gz") "\"}\n"))
      (spit (io/file d "s.yml") (str "- id: z\n  r1: {class: File, path: " (fq "sampleC_R1.fastq.gz") "}\n"))
      (doseq [[f id] [["s.tsv" "x"] ["s.jsonl" "y"] ["s.yml" "z"]]]
        (let [s (first (:samples (:job (in/build-job @read-qc {} {:args ["--samples" f] :cwd (str d)}))))]
          (is (= id (:id s)) f)
          (is (str/ends-with? (get-in s [:r1 :path]) ".fastq.gz") f)))))
  (testing "errors name the line, sample and column"
    (let [d (temp-dir)]
      (spit (io/file d "bad.csv")
            (str "id,r1,r2\n"
                 "a," (fq "sampleA_R1.fastq.gz") ",missing_R2.fq.gz\n"
                 "b,,\n"
                 "\"c, quoted\"," (fq "sampleC_R1.fastq.gz") ",\n"))
      (let [errs (error-msgs #(in/build-job @read-qc {} {:args ["--samples" "bad.csv"] :cwd (str d)}))]
        (is (= 2 (count errs)))
        (is (some #(str/includes? % "bad.csv line 2 (a), column r2: file not found: missing_R2.fq.gz") errs))
        (is (some #(str/includes? % "bad.csv line 3 (b), column r1: a value is required (File)") errs))))
    (let [d (temp-dir)]
      (spit (io/file d "nocol.csv") "sample_id,read1\nx,y\n")
      (is (some #(str/includes? % "no column for required field 'r1'")
                (error-msgs #(in/build-job @read-qc {} {:args ["--samples" "nocol.csv"] :cwd (str d)}))))
      (spit (io/file d "dup.csv") (str "id,r1\na," (fq "sampleA_R1.fastq.gz") "\na," (fq "sampleB_R1.fastq.gz") "\n"))
      (is (some #(str/includes? % "sample id 'a' appears more than once")
                (error-msgs #(in/build-job @read-qc {} {:args ["--samples" "dup.csv"] :cwd (str d)})))))))

(deftest parse-delimited-test
  (is (= [[1 ["a" "b,c" "say \"hi\""]] [3 ["d" "e" ""]]]
         (in/parse-delimited "a,\"b,c\",\"say \"\"hi\"\"\"\r\n\r\nd,e,\n" \,))))

(deftest discovery-test
  (testing "file pairs group into one record per sample; a missing mate is null"
    (let [samples (:samples (:job (in/build-job @read-qc {} {:args ["--samples" "fastq/*_R{1,2}.fastq.gz"]
                                                             :cwd data-dir})))]
      (is (= ["sampleA" "sampleB" "sampleC" "sampleD"] (map :id samples)))
      (is (= [(fq "sampleA_R1.fastq.gz") (fq "sampleA_R2.fastq.gz")]
             ((juxt #(get-in % [:r1 :path]) #(get-in % [:r2 :path])) (first samples))))
      (is (nil? (:r2 (last samples))))))
  (testing "a single pattern fills the first File field"
    (is (= ["sampleA" "sampleB" "sampleC" "sampleD"]
           (map :id (:samples (:job (in/build-job @read-qc {} {:args ["--samples" "fastq/*_R1.fastq.gz"]
                                                               :cwd data-dir})))))))
  (testing "no matches, a required mate missing, and unquoted shell expansion"
    (is (some #(str/includes? % "no files match fastq/*.bam")
              (error-msgs #(in/build-job @read-qc {} {:args ["--samples" "fastq/*.bam"] :cwd data-dir}))))
    (let [rec {:type "record" :name "P" :fields [{:name "id" :type "string"}
                                                 {:name "r1" :type "File"} {:name "r2" :type "File"}]}]
      (is (some #(str/includes? % "sample 'sampleD' has no file for required field 'r2'")
                (error-msgs #(in/discover-records "fastq/*_R{1,2}.fastq.gz" rec nil data-dir)))))
    (is (some #(str/includes? % "quote it")
              (error-msgs #(in/build-job @read-qc {} {:args ["--samples" (fq "sampleA_R1.fastq.gz")
                                                             (fq "sampleA_R2.fastq.gz")]
                                                      :cwd data-dir}))))))

(deftest sheet-columns-test
  (let [doc {:inputs {:ids {:type {:type "array" :items "string"}}
                      :r1s {:type {:type "array" :items "File"}}
                      :r2s {:type {:type "array" :items ["null" "File"]}}}}]
    (testing "--map fills parallel arrays from columns"
      (let [{:keys [job]} (in/build-job doc {} {:sheet "samplesheet.csv"
                                                :mapping (in/parse-mapping ["id=ids,r1=r1s" "r2=r2s"])
                                                :cwd data-dir})]
        (is (= ["sampleA" "sampleB" "sampleC" "sampleD"] (:ids job)))
        (is (= (fq "sampleC_R1.fastq.gz") (get-in job [:r1s 2 :path])))
        (is (nil? (get-in job [:r2s 3])))))
    (testing "unknown columns and inputs are reported"
      (is (some #(str/includes? % "--map: no input 'idz' (did you mean ids?)")
                (error-msgs #(in/build-job doc {} {:sheet "samplesheet.csv" :mapping {"id" "idz"} :cwd data-dir})))))))

(deftest templates-and-help-test
  (testing "the template lists every input with a placeholder, default or null"
    (let [t (in/template-yaml @read-qc "read-qc.cwl")]
      (is (str/includes? t "samples:\n- id: a_string"))
      (is (str/includes? t "# type: float (default)\nmin_mean_quality: 30.0"))
      (is (str/includes? t "title: null"))))
  (testing "a samplesheet header for a record-array input"
    (is (= "id,r1,r2" (in/sheet-header @read-qc "samples")))
    (is (some #(str/includes? % "not a record") (error-msgs #(in/sheet-header @read-qc "min_reads")))))
  (testing "help lists flags with types, defaults and the samplesheet columns"
    (let [h (in/help-text @read-qc "read-qc.cwl")]
      (is (str/includes? h "--samples SHEET|PATTERN"))
      (is (str/includes? h "--report_format tsv|json"))
      (is (str/includes? h "(default: 1000)"))
      (is (str/includes? h "columns id,r1,r2")))))

(deftest samplesheet-run-records-inputs-test
  (testing "a run built from a samplesheet records its input object as a reusable job file"
    (let [wd (temp-dir)
          {:keys [job]} (in/build-job @read-qc {} {:args ["--samples" "samplesheet.csv" "--min_reads" "10"]
                                                   :cwd data-dir})
          out (process/run-loaded @read-qc job {:workdir (str wd)})
          [run-dir] (.listFiles (io/file wd ".fleur" "runs"))
          recorded (json/read-str (slurp (io/file run-dir "inputs.json")) :key-fn keyword)]
      (is (= ["sampleA" "sampleB" "sampleD"] (get-in out [:boundOutputs :passed_samples])))
      (is (= 10 (:min_reads recorded)))
      (is (= (fq "sampleD_R1.fastq.gz") (get-in recorded [:samples 3 :r1 :path])))
      (is (nil? (get-in recorded [:samples 3 :r2]))))))
