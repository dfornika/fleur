(ns fleur.report-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.report :as report]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-report" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- evs [& es]
  (map-indexed (fn [i [t e d]] {:seq (inc i) :t (* 1000 t) :event e :data d}) es))

(def start [10 "run-start" {:run-id "r" :name "brave_curie" :workdir "/w" :executor "slurm"}])

(defn- task-start [t dir path & [m]]
  [t "task-start" (merge {:workdir dir :step (str/join "/" path) :path path :attempt 1
                          :resources {:cores 4 :ram 1000}} m)])

(deftest timing-test
  (testing "waiting and running are told apart; steps group scatter jobs"
    (let [d (report/report-data
             (evs start
                  [10 "workflow-start" {:path [] :name "wf" :n-steps 1 :steps ["s"]}]
                  [10 "step-start" {:path ["s"] :step "s" :class "CommandLineTool"}]
                  (task-start 11 "/w/a" ["s" 0] {:tag "A"})
                  (task-start 11 "/w/b" ["s" 1])
                  [21 "task-running" {:workdir "/w/a"}]
                  ;; the poll noticed b late: it ran for 20s, so it began at 25
                  [40 "task-running" {:workdir "/w/b"}]
                  [31 "task-done" {:workdir "/w/a" :exit 0 :success? true
                                   :usage {:wall-secs 10 :user-secs 19 :sys-secs 1 :max-rss-kib 512000}}]
                  [45 "task-done" {:workdir "/w/b" :exit 0 :success? true
                                   :usage {:wall-secs 20 :user-secs 20 :sys-secs 0 :max-rss-kib 1024}}]
                  [46 "run-summary" {:status "succeeded" :run-msecs 36000}])
             {})
          [a b] (:tasks d)
          [s] (:steps d)]
      (is (= {:submit 1000 :run 11000 :end 21000 :tag "A" :dir "a" :step "s"} (select-keys a [:submit :run :end :tag :dir :step])))
      (is (= [15000 35000] ((juxt :run :end) b)))
      (is (= {:key "s" :tasks 2 :wait 12.0 :median 15.0 :max 20.0 :total 30.0 :cores-used 1.5 :cores 4 :rss 500.0 :ram 1000}
             (dissoc s :counts :status)))
      (is (= 2 (:at-once d)))
      (is (= 40 (:cpu d)))
      (is (= 120.0 (:reserved d)))
      (is (= {:rss 500.0 :label "s/0" :tag "A"} (:peak d)))
      (is (= ["succeeded" 36000 "wf"] ((juxt :status :msecs :title) d))))))

(deftest outcomes-test
  (testing "a retried and a failed attempt, with the error output"
    (let [d (report/report-data
             (evs start
                  (task-start 11 "/w/a" ["s"])
                  [12 "task-running" {:workdir "/w/a"}]
                  [13 "task-done" {:workdir "/w/a" :exit 137 :success? false :reason "oom"}]
                  [13 "task-retry" {:workdir "/w/a" :reason "oom"}]
                  (task-start 13 "/w/b" ["s"] {:attempt 2})
                  [14 "task-running" {:workdir "/w/b"}]
                  [15 "task-done" {:workdir "/w/b" :exit 1 :success? false}]
                  [15 "tool-failed" {:workdir "/w/b" :exit 1 :stderr "boom"}]
                  [16 "run-summary" {:status "failed" :run-msecs 6000 :error "s failed"}])
             {})]
      (is (= [["retried" "oom" nil nil] ["failed" nil 2 "boom"]]
             (map (juxt :status :reason :attempt :error) (:tasks d))))
      (is (= "s failed" (:error d)))
      (is (= 1 (:at-once d)) "one ends as the next begins")))
  (testing "a run without an end: still going, or stopped"
    (let [es (evs start (task-start 11 "/w/a" ["s"]) [12 "task-running" {:workdir "/w/a"}] [20 "log" {}])]
      (is (= "running" (:status (report/report-data es {:live? true}))))
      (let [d (report/report-data es {})]
        (is (= ["stopped" 10000] ((juxt :status :msecs) d)))
        (is (= [2000 10000 true] ((juxt :run :end :open) (first (:tasks d))))))))
  (testing "a run that stopped before any task"
    (let [d (report/report-data (evs start [11 "run-summary" {:status "failed" :error "bad"}]) {})]
      (is (= [[] [] 0] ((juxt :tasks :steps :at-once) d))))))

(deftest html-test
  (testing "text from the run cannot break out of the page"
    (let [page (report/html {:name "a</title><b>&$1" :error "</script><script>alert(1)</script>" :tasks []})
          [_ data] (re-find #"(?s)<script type=\"application/json\" id=\"data\">(.*?)</script>" page)]
      (is (str/includes? page "<title>a&lt;/title>&lt;b>&amp;$1 · Fleur run report</title>"))
      (is (= "</script><script>alert(1)</script>" (:error (json/read-str data :key-fn keyword))))
      (is (not (str/includes? page "{{")))
      (is (not (re-find #"(src|href)=\"?http" page)) "nothing is loaded from the network"))))

(deftest real-run-test
  (let [wd (temp-dir)
        h (api/run! "workflows/read-qc/read-qc.cwl"
                    ["--samples" "workflows/test-data/short-reads/samplesheet.csv"]
                    {:workdir wd :no-config true})
        _ (api/result h 120000)
        file (str wd "/reports/r.html")
        data (fn [f] (-> (re-find #"(?s)id=\"data\">(.*?)</script>" (slurp f)) second (json/read-str :key-fn keyword)))]
    (testing "report! writes the page, making its directory"
      (is (= (.getAbsolutePath (io/file file)) (api/report! h file)))
      (let [d (data file)]
        (is (= "succeeded" (:status d)))
        (is (= {"stats" 4 "report" 1} (into {} (map (juxt :key :tasks)) (:steps d))))
        (is (= 5 (count (:tasks d)) (get-in d [:counts :tasks-executed])))
        (is (= #{"report" "sample_stats"} (set (map :output (:outputs d)))))
        (is (every? #(<= (:submit %) (:run %) (:end %)) (:tasks d)))))
    (testing "a resumed run: reused tasks have no running time"
      (let [h2 (api/rerun! h)]
        (api/result h2 120000)
        (let [d (data (api/report! h2 file))]
          (is (= #{"cached"} (set (map :status (:tasks d)))))
          (is (not-any? :run (:tasks d)))
          (is (some? (:resumed-from d))))))))
