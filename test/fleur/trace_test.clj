(ns fleur.trace-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.trace :as trace]))

(defn- rows
  "The rows of a trace as maps."
  [tsv]
  (let [[header & lines] (map #(str/split % #"\t" -1) (str/split-lines tsv))]
    (map #(zipmap header %) lines)))

(defn- evs [& es]
  (map-indexed (fn [i [t e d]] {:seq (inc i) :t (long (* 1000 t)) :event e :data d}) es))

(def start [10 "run-start" {:run-id "r" :name "brave_curie" :workdir "/w" :executor "slurm"}])

(deftest formats-test
  (is (= ["0ms" "350ms" "5s" "5.2s" "1m" "1m 30s" "1h 2m 3s" "1d 1h"]
         (map trace/format-duration [0 350 5000 5200 60000 90000 3723000 90000000])))
  (is (= ["0" "512 B" "1 KB" "29.8 MB" "4 GB"]
         (map trace/format-bytes [0 512 1024 31247565 4294967296]))))

(deftest rows-test
  (let [es (evs start
                [11 "task-start" {:workdir "/w/ab/cdef123456" :step "per/0/align" :path ["per" 0 "align"] :tag "a\tb"
                                  :attempt 1 :resources {:cores 4 :ram 2048 :time-limit 3600}}]
                [11 "task-submitted" {:workdir "/w/ab/cdef123456" :job-id 77}]
                ;; noticed late: it ran for 20s, so it began at 21
                [40 "task-running" {:workdir "/w/ab/cdef123456"}]
                [41 "task-done" {:workdir "/w/ab/cdef123456" :exit 0 :success? true
                                 :usage {:wall-secs 20 :user-secs 50 :sys-secs 10 :max-rss-kib 1536}}]
                [42 "task-start" {:workdir "/w/01/b" :step "call" :path ["call"] :attempt 1}]
                [43 "task-running" {:workdir "/w/01/b"}]
                [44 "task-done" {:workdir "/w/01/b" :exit 137 :success? false}]
                [44 "task-retry" {:workdir "/w/01/b" :reason "oom"}]
                [44 "task-start" {:workdir "/w/02/c" :step "call" :path ["call"] :attempt 2}]
                [45 "task-running" {:workdir "/w/02/c"}])
        columns ["name" "process" "tag" "status" "exit" "native_id" "hash" "duration" "realtime" "%cpu"
                 "peak_rss" "cpus" "memory" "time" "attempt"]
        cols (fn [r] (map r columns))]
    (testing "a finished, a retried and a running task"
      (let [[a b c] (rows (trace/tsv es {:live? true}))]
        (is (= ["per/0/align (a b)" "per/align" "a b" "COMPLETED" "0" "77" "ab/cdef12" "30s" "20s" "300.0%"
                "1.5 MB" "4" "2 GB" "1h" "1"] (cols a)))
        (is (re-matches #"\d{4}-\d\d-\d\d \d\d:\d\d:11\.000" (a "submit")))
        (is (= "-" (a "rchar")) "not measured")
        (is (= ["FAILED" "137" "2s" "1s" "-"] (map b ["status" "exit" "duration" "realtime" "%cpu"])))
        (is (= ["RUNNING" "-" "-" "-" "2"] (map c ["status" "exit" "complete" "realtime" "attempt"])))
        (is (= ["1" "2" "3"] (map #(get % "task_id") [a b c])))))
    (testing "raw numbers"
      (let [[a] (rows (trace/tsv es {:raw? true}))]
        (is (= ["11000" "21000" "41000" "30000" "20000" "300.0" "1572864" "2147483648" "3600000"]
               (map a ["submit" "start" "complete" "duration" "realtime" "%cpu" "peak_rss" "memory" "time"])))))
    (testing "in a run that was killed, nothing is running"
      (is (= "ABORTED" (get (last (rows (trace/tsv es {}))) "status"))))
    (testing "a run without tasks is only the header"
      (is (= (str (str/join "\t" trace/columns) "\n") (trace/tsv (evs start) {}))))))

(deftest real-run-test
  (let [wd (str (java.nio.file.Files/createTempDirectory "fleur-trace" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (str wd "/traces/t.txt")
        h (api/run! "workflows/read-qc/read-qc.cwl"
                    ["--samples" "workflows/test-data/short-reads/samplesheet.csv"]
                    {:workdir wd :no-config true})]
    (api/result h 120000)
    (is (= (.getAbsolutePath (io/file file)) (api/trace! h file)))
    (let [first-rows (rows (slurp file))]
      (is (= {"stats" 4 "report" 1} (frequencies (map #(get % "process") first-rows))))
      (is (every? #(= ["COMPLETED" "0"] (map % ["status" "exit"])) first-rows))
      (testing "reused tasks have no times now, but what they used when they ran"
        (let [h2 (api/rerun! h)]
          (api/result h2 120000)
          (api/trace! h2 file)
          (let [again (rows (slurp file))
                ;; tasks finish in any order
                used (fn [rs] (set (map #(map % ["hash" "%cpu" "peak_rss"]) rs)))]
            (is (every? #(= ["CACHED" "0" "-" "-"] (map % ["status" "exit" "submit" "duration"])) again))
            (is (= (used first-rows) (used again)))))))))
