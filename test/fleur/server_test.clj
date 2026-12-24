(ns fleur.server-test
  "The run control protocol end to end: a client on the run's Unix socket."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.process]
            [fleur.protocol :as proto]
            [fleur.server :as server]
            [malli.core :as m])
  (:import [java.io BufferedReader InputStreamReader OutputStreamWriter]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-srv" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- wait-for [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) deadline) false
                   :else (do (Thread/sleep 20) (recur))))))

(defn- connect
  "A test client: `:send!` a request map (id added), `:take!` the next
   message (or nil after `ms`), and `:close!`."
  [path]
  (let [ch (SocketChannel/open StandardProtocolFamily/UNIX)
        _ (.connect ch (UnixDomainSocketAddress/of ^String path))
        w (OutputStreamWriter. (Channels/newOutputStream ch) StandardCharsets/UTF_8)
        r (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))
        q (LinkedBlockingQueue.)
        ids (atom 0)]
    (future (try (loop [] (when-let [l (.readLine r)] (.put q (proto/decode l)) (recur)))
                 (catch Exception _ nil)
                 (finally (.put q ::eof))))
    {:raw! (fn [line] (.write w (str line "\n")) (.flush w))
     :send! (fn [method params]
              (let [id (swap! ids inc)]
                (.write w (str (proto/encode {:jsonrpc "2.0" :id id :method method :params params}) "\n"))
                (.flush w)
                id))
     :take! (fn ([] (.poll q 10 TimeUnit/SECONDS)) ([ms] (.poll q ms TimeUnit/MILLISECONDS)))
     :close! #(.close ch)}))

(defn- call
  "Send a request and return its response, collecting notifications that
   arrive meanwhile into `events`."
  [{:keys [send! take!]} events method params]
  (let [id (send! method params)]
    (loop []
      (let [msg (take!)]
        (cond
          (nil? msg) (throw (ex-info "no response" {:method method}))
          (= (:method msg) "event") (do (swap! events conj (:params msg)) (recur))
          (= id (:id msg)) msg
          :else (recur))))))

(def ^:private slow-tool
  {:class "CommandLineTool"
   :baseCommand ["sh" "-c" "echo started >&2; sleep 3; echo done > out.txt"]
   :inputs {} :outputs {:out {:type "File" :outputBinding {:glob "out.txt"}}}})

(deftest protocol-test
  (let [wd (temp-dir)
        h (api/run! slow-tool {} {:workdir wd :no-config true})
        id (api/run-id h)
        _ (is (wait-for #(server/find-socket wd id) 20000) "control.json appears")
        path (server/find-socket wd id)
        c (connect path)
        events (atom [])
        valid-response? (m/validator proto/Response)]
    (try
      (testing "hello"
        (let [r (call c events "hello" {:version 1 :client "test"})]
          (is (valid-response? r))
          (is (m/validate (proto/results "hello") (:result r)))
          (is (= {:protocol "fleur" :version 1} (select-keys (:result r) [:protocol :version])))
          (is (= id (get-in r [:result :run :run-id])))))
      (testing "subscribe from 0 replays what happened so far, then live events follow"
        (let [r (call c events "subscribe" {:since 0})]
          (is (pos? (get-in r [:result :seq])))))
      (testing "snapshot: the live state"
        ;; the socket comes up before the task is built: wait for its
        ;; task-start, so the snapshot isn't racing it
        (is (wait-for #(seq (:tasks (api/state h))) 20000) "the task starts")
        (let [{:keys [result]} (call c events "snapshot" {})]
          (is (= "running" (get-in result [:state :run :status])))
          (is (= 1 (count (get-in result [:state :tasks]))))))
      (testing "nav: one level at a time, with summaries below"
        (let [{:keys [result]} (call c events "nav" {:path ["tasks"]})
              [k v] (first (:value result))
              ;; JSON object keys come back as keywords; a work dir path has '/'
              dir (if k (subs (str k) 1) "")]
          (is (some? k) "nav lists the task")
          (is (= {:$coll "map" :count 1}
                 (get-in (call c events "nav" {:path [] :depth 1}) [:result :value :tasks]))
              "below depth, collections are summarized")
          (is (str/starts-with? dir wd))
          (is (map? v))
          (let [files (:result (call c events "nav" {:path ["tasks" dir "files"]}))]
            (is (contains? (:value files) :command.sh)))
          (is (str/includes? (:value (:result (call c events "nav" {:path ["tasks" dir "files" "command.sh"]})))
                             "sleep 3"))
          (testing "nav: run history and data files"
            (is (= "map" (get-in (call c events "nav" {:path ["run"]}) [:result :value :inputs :$coll])))
            (is (= "sh" (get-in (call c events "nav" {:path ["tasks" dir "files" "task.edn" "argv" 0]})
                                [:result :value]))))
          (testing "read: page/tail a work-dir file"
            (is (wait-for #(.exists (io/file dir ".command.err")) 5000))
            (let [{:keys [result]} (call c events "read" {:path (str dir "/.command.err") :offset -100})]
              (is (m/validate (proto/results "read") result))
              (is (str/includes? (:data result) "started"))))))
      (testing "errors: bad JSON, unknown method, invalid params, paths outside the work dir, missing nodes"
        ((:raw! c) "{not json")
        (is (= proto/parse-error (get-in ((:take! c)) [:error :code])))
        (is (= proto/method-not-found (get-in (call c events "frobnicate" {}) [:error :code])))
        (let [r (call c events "read" {:path 42})]
          (is (= proto/invalid-params (get-in r [:error :code])))
          (is (= {:path ["should be a string"]} (get-in r [:error :data]))))
        (is (= proto/invalid-params (get-in (call c events "read" {:path "/etc/passwd"}) [:error :code])))
        (is (= proto/not-found (get-in (call c events "nav" {:path ["steps" "nope"]}) [:error :code])))
        (is (= proto/unsupported-version (get-in (call c events "hello" {:version 0}) [:error :code]))))
      (testing "the event stream carries the whole run, in order, ending with the summary"
        (api/result h 30000)
        (is (wait-for #(some (fn [e] (= "run-summary" (:event e))) @events)
                      (do (future (loop [] (when-let [m ((:take! c) 200)]
                                             (when (= "event" (:method m)) (swap! events conj (:params m)))
                                             (when-not (= ::eof m) (recur)))))
                          10000)))
        (let [evs @events]
          (is (every? (m/validator proto/Event) evs))
          (is (= (range 1 (inc (count evs))) (map :seq evs)) "no gap, no duplicate")
          (is (= "run-start" (:event (first evs))))
          (is (= (api/events h) evs) "the same events as events.jsonl")))
      (testing "the socket and control.json are gone after the run"
        (is (wait-for #(nil? (server/find-socket wd id)) 5000))
        (is (not (.exists (io/file path)))))
      (finally ((:close! c))))))

(deftest cancel-test
  (let [wd (temp-dir)
        h (api/run! {:class "CommandLineTool" :baseCommand ["sleep" "30"] :inputs {} :outputs {}}
                    {} {:workdir wd :no-config true})
        _ (wait-for #(and (server/find-socket wd (api/run-id h)) (seq (:tasks (api/state h)))) 20000)
        c (connect (server/find-socket wd (api/run-id h)))
        t0 (System/currentTimeMillis)]
    (try
      (is (= {:cancelled true} (:result (call c (atom []) "cancel" {}))))
      (is (thrown? Exception (api/result h 20000)))
      (is (< (- (System/currentTimeMillis) t0) 20000))
      (is (= :cancelled (api/status h)))
      (finally ((:close! c))))))

(deftest long-socket-path-test
  (testing "a work dir too deep for a socket address falls back to the temp dir"
    (let [deep (str (temp-dir) "/" (apply str (repeat 120 "d")))]
      (is (str/starts-with? (server/socket-path deep "0123456789abcdef-x")
                            (System/getProperty "java.io.tmpdir"))))))

(deftest json-schema-test
  (let [js (proto/json-schema)]
    (is (= #{"hello" "snapshot" "subscribe" "unsubscribe" "nav" "read" "cancel"} (set (keys (:methods js)))))
    (is (= "object" (get-in js [:methods "read" :params :type])))))

(deftest no-socket-by-default-for-the-library-test
  (let [wd (temp-dir)]
    (fleur.process/run {:class "CommandLineTool" :baseCommand ["true"] :inputs {} :outputs {}} {} {:workdir wd})
    (is (empty? (filter #(= "control.json" (.getName ^java.io.File %)) (file-seq (io/file wd)))))))

(deftest committed-json-schema-test
  (testing "docs/protocol.schema.json matches the Malli schemas (regenerate: (fleur.protocol/write-json-schema!))"
    (is (= (proto/json-schema-text) (slurp proto/schema-file)))))
