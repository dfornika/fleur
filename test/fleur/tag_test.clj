(ns fleur.tag-test
  "Task tags (`fleur:tag`, Nextflow's `tag`): a per-task name such as a sample
   id, from a step (inherited by sub-workflow tasks), the tool, or the config;
   shown in events/logs, matched by lookups and step globs; never part of the
   cache key."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.config :as config]
            [fleur.log :as log]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-tag" (make-array java.nio.file.attribute.FileAttribute 0))))

(def ^:private ns-decl "$namespaces: {fleur: https://github.com/fleur-cwl/fleur#}\n")

(defn- workflow [step-tag]
  (str "cwlVersion: v1.2
class: Workflow
" ns-decl "requirements: {ScatterFeatureRequirement: {}, SubworkflowFeatureRequirement: {}}
inputs:
  samples: {type: {type: array, items: Any}}
  one: Any
outputs:
  per: {type: 'File[]', outputSource: per/out}
  solo: {type: File, outputSource: solo/out}
steps:
  per:
    run: sub.cwl
    scatter: sample
" (when step-tag (str "    fleur:tag: " step-tag "\n")) "    in: {sample: samples}
    out: [out]
  solo:
    run: hello.cwl
    in: {s: one}
    out: [out]
"))

(def ^:private sub-wf
  (str "cwlVersion: v1.2
class: Workflow
inputs:
  sample: Any
outputs:
  out: {type: File, outputSource: say/out}
steps:
  say:
    run: hello.cwl
    in: {s: sample}
    out: [out]
"))

(def ^:private hello
  (str "cwlVersion: v1.2
class: CommandLineTool
" ns-decl "fleur:tag: n$(inputs.s.n)
baseCommand: [echo]
inputs:
  s: {type: Any, inputBinding: {valueFrom: $(self.id)}}
stdout: o.txt
outputs:
  out: {type: File, outputBinding: {glob: o.txt}}
"))

(def ^:private inputs
  {:samples [{:id "sampleA" :n 1} {:id "sampleB" :n 2}] :one {:id "x" :n 9}})

(defn- setup [dir step-tag]
  (spit (io/file dir "wf.cwl") (workflow step-tag))
  (spit (io/file dir "sub.cwl") sub-wf)
  (spit (io/file dir "hello.cwl") hello)
  (str (io/file dir "wf.cwl")))

(defn- tags [h]
  (->> (vals (:tasks @h)) (map (juxt :label :tag)) sort vec))

(deftest step-tool-and-config-tags
  (let [dir (temp-dir)
        doc (setup dir "$(inputs.sample.id)")
        cfg (io/file dir "fleur.yml")]
    (spit cfg "steps:\n  \"say:sampleB\": {cpus: 2}\n")
    (let [h (api/run! doc inputs {:workdir (str dir "/work") :config-files [(str cfg)]})]
      (api/result h)
      (testing "a step tag reaches the tasks of its scattered sub-workflow; a tool's own tag applies elsewhere"
        (is (= [["per/0/say" "sampleA"] ["per/1/say" "sampleB"] ["solo" "n9"]] (tags h))))
      (testing "tasks are found by tag and by step:tag"
        (is (= 2 (count (api/tasks h "sample*"))))
        (is (= "per/1/say" (:label (api/task h "say:sampleB"))))
        (is (= "solo" (:label (api/task h "n9")))))
      (testing "step settings can match a tag"
        (is (= 2 (get-in (api/task h "sampleB") [:resources :cores])))
        (is (= 1 (get-in (api/task h "sampleA") [:resources :cores]))))
      (testing "the tag is in the event log"
        (is (str/includes? (slurp (io/file (str dir "/work/.fleur/runs/" (:run-id (:run @h)) "/events.jsonl")))
                           "\"tag\":\"sampleA\""))))
    (testing "a config `tag` wins over the document"
      (spit cfg "steps:\n  solo: {tag: \"cfg-$(inputs.s.id)\"}\n")
      (let [h (api/run! doc inputs {:workdir (str dir "/work2") :config-files [(str cfg)]})]
        (api/result h)
        (is (= "cfg-x" (:tag (api/task h "solo"))))))))

(deftest the-earlier-namespace-uri-still-works
  (let [dir (temp-dir)
        doc (setup dir "$(inputs.sample.id)")]
    (doseq [f ["wf.cwl" "hello.cwl"] :let [f (io/file dir f)]]
      (spit f (str/replace (slurp f) "github.com/fleur-cwl/fleur#" "github.com/dfornika/fleur#")))
    (let [h (api/run! doc inputs {:workdir (str dir "/work")})]
      (api/result h)
      (is (= [["per/0/say" "sampleA"] ["per/1/say" "sampleB"] ["solo" "n9"]] (tags h))))))

(deftest tags-are-not-part-of-the-cache-key
  (let [dir (temp-dir)
        doc (setup dir "$(inputs.sample.id)")
        h1 (api/run! doc inputs {:workdir (str dir "/work")})]
    (api/result h1)
    (setup dir "s-$(inputs.sample.n)")
    (spit (io/file dir "hello.cwl") (str/replace hello "n$(inputs.s.n)" "other"))
    (let [h2 (api/run! doc inputs {:workdir (str dir "/work") :resume true})]
      (api/result h2)
      (is (every? #{:cached} (map :status (vals (:tasks @h2)))))
      (is (= [["per/0/say" "s-1"] ["per/1/say" "s-2"] ["solo" "other"]] (tags h2))))))

(deftest a-bad-tag-never-fails-the-run
  (let [dir (temp-dir)
        doc (setup dir "$(inputs.sample.missing.id)")
        h (api/run! doc inputs {:workdir (str dir "/work")})]
    (is (some? (api/result h)))
    (testing "the step tag is dropped (with a warning); the tool tag applies"
      (is (= [["per/0/say" "n1"] ["per/1/say" "n2"] ["solo" "n9"]] (tags h)))
      (is (some #(str/includes? (str (:message %)) "tag") (:warnings @h))))))

(deftest failures-name-the-tag
  (let [dir (temp-dir)
        doc (setup dir "$(inputs.sample.id)")]
    (spit (io/file dir "hello.cwl")
          (str/replace hello "baseCommand: [echo]" "baseCommand: [sh, -c, 'exit 3']"))
    (let [h (api/run! doc {:samples [{:id "sampleA" :n 1}] :one {:id "x" :n 9}}
                      {:workdir (str dir "/work")})
          e (try (api/result h) nil (catch Exception e e))]
      (is (re-find #"\((sampleA|n9)\)" (str (ex-message e) (some-> e ex-cause ex-message)))))))

(deftest step-candidates-with-a-tag
  (is (= ["outer/inner" "inner" "outer/0/inner" "s1" "outer/inner:s1" "inner:s1"]
         (config/step-candidates "outer/0/inner" ["outer" 0 "inner"] "s1")))
  (is (= ["a" "a/1"] (config/step-candidates "a/1" ["a" 1] nil)))
  (is (config/step-matches? ["inner:s*"] "outer/0/inner" ["outer" 0 "inner"] "s1")))

(deftest task-names
  (is (= "stats/2 (sampleC)" (log/task-name "stats/2" "sampleC")))
  (is (= "report" (log/task-name "report" nil))))
