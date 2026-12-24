(ns fleur.main-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [fleur.main :as main]))

(deftest subcommands-test
  (testing "fleur rerun: the run may come before or after the options"
    (is (= ["--rerun" "last"] (main/rerun-command [])))
    (is (= ["--rerun" "brave" "--from" "align" "-w" "/w"]
           (main/rerun-command ["brave" "--from" "align" "-w" "/w"])
           (main/rerun-command ["--from" "align" "brave" "-w" "/w"])))
    (is (= ["--rerun" "last" "--from=align" "-q"] (main/rerun-command ["--from=align" "-q"])))
    (is (thrown-with-msg? Exception #"one run at a time" (main/rerun-command ["a" "b"]))))
  (testing "fleur inputs"
    (is (= ["w.cwl" "--help"] (main/inputs-command ["w.cwl"])))
    (is (= ["--make-template" "w.cwl"] (main/inputs-command ["w.cwl" "--template"])))
    (is (= ["--backend" "clojure" "--make-samplesheet" "samples" "w.cwl"]
           (main/inputs-command ["--samplesheet" "samples" "w.cwl" "--backend" "clojure"])))
    (is (thrown-with-msg? Exception #"which workflow" (main/inputs-command [])))
    (is (thrown-with-msg? Exception #"Unknown option" (main/inputs-command ["w.cwl" "--nope"])))
    (is (thrown-with-msg? Exception #"unexpected argument \"b\"" (main/inputs-command ["a" "b"])))))

(defn- with-temp-job [content f]
  (let [file (io/file (System/getProperty "java.io.tmpdir")
                      (str "fleur-job-" (System/nanoTime) ".json"))]
    (spit file content)
    (try (f (.getPath file)) (finally (.delete file)))))

(deftest load-job-test
  (testing "a nil job file yields an empty map (defaults are used)"
    (is (= {} (main/load-job nil))))
  (testing "a JSON job file loads as a keyword-keyed map"
    (with-temp-job "{\"x\": 5}" (fn [p] (is (= {:x 5} (main/load-job p)))))))

(deftest run-document-workflow-test
  (testing "run a Workflow file with a job file, returning bound outputs"
    (with-temp-job "{\"x\": 5}"
      (fn [p] (is (= 11 (:result (main/run-document "resources/linear_math.cwl" p))))))))

(deftest run-document-file-input-test
  (testing "run a CommandLineTool with a File input"
    (let [out (main/run-document "resources/tar_extract.cwl" "resources/tar_extract-job.json")]
      (is (= "hello.txt" (get-in out [:example_out :basename]))))))

(deftest progress-default-test
  (let [enabled? #'fleur.main/progress-enabled?
        on-tty (fn [env-map opts] (with-redefs [fleur.main/env #(get env-map %)] (enabled? opts)))]
    (testing "on by default when bin/cwl-runner saw a terminal on stderr"
      (is (true? (on-tty {"FLEUR_TTY" "1"} {})))
      (is (false? (on-tty {"FLEUR_TTY" "1" "TERM" "dumb"} {})) "not on a dumb terminal"))
    (testing "off when stderr is not a terminal (redirected, java -jar), unless forced"
      (is (false? (on-tty {} {})))
      (is (true? (on-tty {} {:progress true}))))
    (testing "--no-progress, -q and -v use the plain lines"
      (is (false? (on-tty {"FLEUR_TTY" "1"} {:no-progress true})))
      (is (false? (on-tty {"FLEUR_TTY" "1"} {:quiet true})))
      (is (false? (on-tty {"FLEUR_TTY" "1"} {:verbose true}))))))

(deftest outputs-destination-test
  (let [dest (fn [env-map opts]
               (with-redefs [fleur.main/env #(get env-map %)]
                 (some-> (main/outputs-destination opts) .getPath)))]
    (testing "stdout redirected or piped (scripts, cwltest): stdout, as cwl-runners do"
      (is (nil? (dest {} {})))
      (is (nil? (dest {} {:outdir "res"}))))
    (testing "stdout a terminal: outputs.json, in --outdir if given"
      (is (= "./outputs.json" (dest {"FLEUR_STDOUT_TTY" "1"} {})))
      (is (= "res/outputs.json" (dest {"FLEUR_STDOUT_TTY" "1"} {:outdir "res"}))))
    (testing "--outputs wins either way"
      (is (= "o.json" (dest {} {:outputs "o.json"})))
      (is (= "o.json" (dest {"FLEUR_STDOUT_TTY" "1"} {:outputs "o.json"}))))))

(deftest output-json-is-pretty-test
  (is (= "{\n  \"n\": 1\n}" (main/output-json {:n 1}))))

(deftest rerun-args-test
  (testing "the current options, then resuming the run, then its own command line without --resume"
    (is (= ["-w" "/w" "--from" "per/align" "--resume=abc" "-c" "f.yml" "doc.cwl" "--n" "5"]
           (main/rerun-args ["-w" "/w" "--rerun" "x" "--from" "per/align"]
                            {:run-id "abc" :command-line ["-c" "f.yml" "--resume" "old" "doc.cwl" "--n" "5"]})))
    (is (= ["--resume=abc" "resources/linear_math.cwl"]
           (main/rerun-args ["--rerun=last"] {:run-id "abc" :command-line ["--resume" "resources/linear_math.cwl"]})))))
