(ns fleur.source-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [fleur.remote :as remote]
            [fleur.source :as source]))

(defn- temp-dir []
  (str (.toRealPath (java.nio.file.Files/createTempDirectory "fleur-source" (make-array java.nio.file.attribute.FileAttribute 0))
                    (make-array java.nio.file.LinkOption 0))))

(defn- put! [dir name text]
  (let [f (io/file dir name)] (io/make-parents f) (spit f text) (str f)))

(deftest find-source-test
  (let [d (temp-dir)
        wf (put! d "wf.cwl" "class: Workflow\nsteps:\n  one: {run: tools/a.cwl}\n  sub: {run: sub.cwl}\n  inline: {run: {class: ExpressionTool}}\n")
        sub (put! d "sub.cwl" "class: Workflow\nsteps:\n  - {id: two, run: tools/a.cwl}\n")
        a (put! d "tools/a.cwl" "class: CommandLineTool\n")]
    (testing "steps as a map and as a list, scatter indices ignored"
      (is (= {:workflow wf :step {:run "tools/a.cwl"} :run a} (source/find-source wf ["one"] d)))
      (is (= {:workflow sub :step {:id "two" :run "tools/a.cwl"} :run a}
             (source/find-source wf ["sub" 3 "two" 0] d))))
    (testing "an inline tool is given as is"
      (is (= {:class "ExpressionTool"} (:run (source/find-source wf ["inline"] d)))))
    (testing "a tool run on its own"
      (is (= {:run a} (source/find-source a [] d))))
    (testing "an edited file is read again"
      (put! d "tools/b.cwl" "class: CommandLineTool\n")
      (put! d "wf.cwl" "class: Workflow\nsteps:\n  one: {run: tools/b.cwl}\n")
      (.setLastModified (io/file wf) (+ 5000 (System/currentTimeMillis)))
      (is (= "tools/b.cwl" (get-in (source/find-source wf ["one"] d) [:step :run]))))
    (testing "what cannot be found is nil"
      (is (nil? (source/find-source wf ["nope"] d)))
      (is (nil? (source/find-source wf ["one" "deeper"] d)))
      (is (nil? (source/find-source (str d "/gone.cwl") ["one"] d)))
      (is (nil? (source/find-source nil ["one"] d))))))

(deftest graph-and-remote-test
  (let [d (temp-dir)
        g (put! d "g.cwl" "$graph:\n- {id: main, class: Workflow, steps: {one: {run: '#tool'}}}\n- {id: tool, class: CommandLineTool, baseCommand: x}\n")]
    (testing "$graph documents"
      (is (= {:workflow g :step {:run "#tool"} :run (str g "#tool")} (source/find-source g ["one"] d)))
      (is (= {:workflow (str g "#main") :step {:run "#tool"} :run (str g "#tool")}
             (source/find-source (str g "#main") ["one"] d))))
    (testing "tools by URL come from the downloaded copy, with their relative references"
      (let [url "https://example.org/tools/wf.cwl"
            local (fn [u] (remote/cache-file (remote/cache-dir d) u))
            wf (put! d "r.cwl" (str "class: Workflow\nsteps:\n  far: {run: '" url "'}\n"))]
        (is (nil? (source/find-source wf ["far" "in"] d)) "not downloaded")
        (put! (.getParent (local url)) "wf.cwl" "class: Workflow\nsteps:\n  in: {run: t.cwl}\n")
        (put! (.getParent (local "https://example.org/tools/t.cwl")) "t.cwl" "class: CommandLineTool\n")
        (let [src (source/find-source wf ["far" "in"] d)]
          (is (= {:workflow url :step {:run "t.cwl"} :run "https://example.org/tools/t.cwl"} src))
          (is (= (str (local "https://example.org/tools/t.cwl")) (:run-file (meta src)))))))))
