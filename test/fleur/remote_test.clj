(ns fleur.remote-test
  "Remote `run:` references: tools and sub-workflows loaded from http(s)
   URLs, relative references inside them, the download cache, retries and
   offline fallback, and default input formats."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.capture :as capture]
            [fleur.log :as log]
            [fleur.process :as process]
            [fleur.remote :as remote]
            [fleur.workdir :as wd])
  (:import (com.sun.net.httpserver HttpServer HttpHandler HttpExchange)
           (java.net InetSocketAddress)))

(def files
  "The served tree: a sub-workflow that runs a tool by a relative reference."
  {"/repo/tools/shout.cwl"
   "cwlVersion: v1.2
class: CommandLineTool
$namespaces: {edam: http://edamontology.org/}
requirements: {InlineJavascriptRequirement: {}}
baseCommand: [tr, a-z, A-Z]
stdin: $(inputs.text.path)
stdout: shout.txt
inputs:
  text: {type: File, format: edam:format_2330}
outputs:
  out: {type: stdout, format: $(inputs.text.format)}
"
   "/repo/wf/sub.cwl"
   "cwlVersion: v1.2
class: Workflow
inputs: {text: File}
outputs:
  out: {type: File, outputSource: shout/out}
steps:
  shout:
    run: ../tools/shout.cwl
    in: {text: text}
    out: [out]
"})

(defn- serve!
  "Serve `files` on localhost; `fail` (an atom of path -> remaining failures)
   makes requests answer 503 first. Returns `[server base-url hits]`."
  ([] (serve! (atom {})))
  ([fail]
   (let [hits (atom [])
         srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
     (.createContext srv "/"
                     (reify HttpHandler
                       (handle [_ ex]
                         (let [^HttpExchange ex ex
                               p (.getPath (.getRequestURI ex))
                               body (get files p)
                               failing? (pos? (get @fail p 0))
                               status (cond failing? 503 body 200 :else 404)
                               bytes (.getBytes (if (= 200 status) body "no") "UTF-8")]
                           (swap! hits conj p)
                           (when failing? (swap! fail update p dec))
                           (.sendResponseHeaders ex status (alength bytes))
                           (with-open [o (.getResponseBody ex)] (.write o bytes))))))
     (.start srv)
     [srv (str "http://127.0.0.1:" (.getPort (.getAddress srv))) hits])))

(defn- write-main!
  "A local workflow whose step runs `url`."
  [dir url]
  (let [f (io/file dir "main.cwl")]
    (spit f (str "cwlVersion: v1.2
class: Workflow
$namespaces: {edam: http://edamontology.org/}
requirements: {SubworkflowFeatureRequirement: {}}
inputs:
  text: {type: File, format: edam:format_2330}
outputs:
  out: {type: File, outputSource: remote/out}
steps:
  remote:
    run: " url "
    in: {text: text}
    out: [out]
"))
    (str f)))

(defn- input-file [dir]
  (let [f (io/file dir "hello.txt")]
    (spit f "hello remote\n")
    {:class "File" :path (str f)}))

(defn- run! [doc dir workdir]
  (process/run-file doc {:text (input-file dir)} {:workdir workdir}))

(defn- out-text [r] (slurp (get-in r [:boundOutputs :out :path])))

(deftest remote-subworkflow-with-relative-tool-test
  (let [[srv base hits] (serve!)
        dir (wd/create-temp-workdir)
        workdir (str (io/file dir "work"))]
    (try
      (let [r (run! (write-main! dir (str base "/repo/wf/sub.cwl")) dir workdir)]
        (testing "the sub-workflow and the tool it names relatively are fetched"
          (is (= "HELLO REMOTE\n" (out-text r)))
          (is (= ["/repo/wf/sub.cwl" "/repo/tools/shout.cwl"] @hits)))
        (testing "the declared input format is filled in and flows to the output"
          (is (= "http://edamontology.org/format_2330"
                 (get-in r [:boundOutputs :out :format]))))
        (testing "copies are kept under .fleur/remote"
          (is (= #{"sub.cwl" "shout.cwl"}
                 (->> (file-seq (remote/cache-dir workdir))
                      (filter #(.isFile ^java.io.File %))
                      (map #(.getName ^java.io.File %))
                      set)))))
      (finally (.stop ^HttpServer srv 0)))))

(deftest offline-fallback-and-errors-test
  (let [[srv base] (serve!)
        dir (wd/create-temp-workdir)
        workdir (str (io/file dir "work"))
        doc (write-main! dir (str base "/repo/tools/shout.cwl"))]
    (is (= "HELLO REMOTE\n" (out-text (run! doc dir workdir))))
    (.stop ^HttpServer srv 0)
    (testing "with the server gone, a new run uses the earlier copy and warns"
      (let [{:keys [value signals]}
            (capture/with-signals (binding [remote/*get* (fn [_] (throw (java.net.ConnectException. "refused")))]
                                    (run! doc dir workdir)))]
        (is (= "HELLO REMOTE\n" (out-text value)))
        (is (some #(and (= ::log/remote-warning (:id %))
                        (str/includes? (get-in % [:data :message]) "using the copy from an earlier run"))
                  signals))))
    (testing "without a copy, a failed download is an error naming the URL"
      (let [other (str (io/file dir "work2"))
            e (binding [remote/*get* (fn [_] (throw (java.net.ConnectException. "refused")))]
                (try (run! doc dir other) nil (catch Exception e e)))]
        (is (some? e))
        (is (str/includes? (str (ex-message e) (some-> e ex-cause ex-message))
                           "could not download"))))))

(deftest retries-and-not-found-test
  (testing "a 503 is retried"
    (let [[srv base hits] (serve! (atom {"/repo/tools/shout.cwl" 1}))
          dir (wd/create-temp-workdir)]
      (try
        (is (= "HELLO REMOTE\n"
               (out-text (run! (write-main! dir (str base "/repo/tools/shout.cwl")) dir
                               (str (io/file dir "work"))))))
        (is (= 2 (count @hits)))
        (finally (.stop ^HttpServer srv 0)))))
  (testing "a 404 fails at once"
    (let [[srv base hits] (serve!)]
      (try
        (let [e (try (remote/fetch! (str base "/nope.cwl") {:workdir (str (wd/create-temp-workdir))})
                     nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= {:status 404 :permanent? true} (select-keys (ex-data e) [:status :permanent?])))
          (is (= 1 (count @hits))))
        (finally (.stop ^HttpServer srv 0))))))

(deftest default-formats-test
  (let [doc {:inputs {:ref {:type "File" :format "http://e/fa"}
                      :fq {:type {:type "array" :items "File"} :format ["http://e/fq"]}
                      :any {:type "File" :format ["http://e/a" "http://e/b"]}
                      :s {:type {:type "array"
                                 :items {:type "record"
                                         :fields {:r1 {:type "File" :format "http://e/fq"}
                                                  :id {:type "string"}}}}}}}
        f (fn [p & kv] (into {:class "File" :path p} (map vec (partition 2 kv))))]
    (is (= {:ref (f "a" :format "http://e/fa")
            :fq [(f "b" :format "x") (f "c" :format "http://e/fq")]
            :any (f "d")
            :s [{:id "s1" :r1 (f "e" :format "http://e/fq")}]}
           (process/default-formats
            doc {:ref (f "a")
                 :fq [(f "b" :format "x") (f "c")]
                 :any (f "d")
                 :s [{:id "s1" :r1 (f "e")}]})))))
