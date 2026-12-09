(ns fleur.server
  "The run control server: a Unix socket per running run, speaking the
   protocol in `fleur.protocol` (JSON-RPC 2.0, one JSON object per line).

   The socket is `<workdir>/.fleur/runs/<run-id>/control.sock`, or (when that
   path is too long for a Unix socket address, ~100 bytes) a short path in the
   temp dir. Either way `control.json` in the run's directory says where it
   is, so a client finds a run's socket from its history: `{\"socket\": path,
   \"protocol\": 1, \"pid\": n}`. Both are removed when the run ends.

   Each connection has a reader (requests are handled in order) and a writer
   draining a bounded queue, so a slow client never blocks the run: event
   notifications are queued under the sink's lock, and a client that falls
   too far behind is disconnected (it can reconnect and `subscribe` with
   `since`)."
  (:require [clojure.data.json :as json]
            [clojure.datafy :as d]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.api :as api]
            [fleur.engine :as engine]
            [fleur.events :as events]
            [fleur.history :as hist]
            [fleur.protocol :as proto])
  (:import [java.io BufferedReader File InputStreamReader RandomAccessFile Writer OutputStreamWriter]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio ByteBuffer]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def max-queue
  "Messages queued for one client before it is considered stuck and dropped."
  100000)

(def ^:private max-socket-path 100)

(defn socket-path
  "Where run `run-id`'s socket goes: in its run directory, or in the temp
   dir when that path is too long for a Unix socket."
  [workdir run-id]
  (let [p (.getPath (io/file (hist/run-dir workdir run-id) "control.sock"))]
    (if (<= (count (.getBytes p "UTF-8")) max-socket-path)
      p
      (.getPath (io/file (System/getProperty "java.io.tmpdir")
                         (str "fleur-" (subs (str/replace run-id "-" "") 0 16) ".sock"))))))

(defn control-file
  "`runs/<run-id>/control.json`: where a running run's socket is."
  ^File [workdir run-id]
  (io/file (hist/run-dir workdir run-id) "control.json"))

(defn find-socket
  "The socket of run `run-id` in `workdir` if it is running (its
   `control.json` exists), else nil."
  [workdir run-id]
  (let [f (control-file workdir run-id)]
    (when (.exists f)
      (:socket (json/read-str (slurp f) :key-fn keyword)))))

;;; ---------------------------------------------------------------------------
;;; Methods
;;; ---------------------------------------------------------------------------

(defn- protocol-error [code message & [data]]
  (ex-info message {::code code ::data data}))

(defn- resolve-key
  "The key in `coll` that a JSON path element `k` names: a string key, else
   a keyword, else (for a vector) an index."
  [coll k]
  (cond
    (and (sequential? coll) (int? k)) (if (< -1 k (count coll)) k ::missing)
    (map? coll) (let [ks (if (string? k) [k (keyword k)] [k])]
                  (or (first (filter #(contains? coll %) ks)) ::missing))
    :else ::missing))

(defn- summarize
  "`v` with collections deeper than `depth` replaced by a summary
   `{\"$coll\": \"map\"|\"vector\", \"count\": n}`, so clients load big
   subtrees one level at a time."
  [v depth]
  (cond
    (and (map? v) (pos? depth))
    (into {} (map (fn [[k x]] [k (summarize x (dec depth))])) v)
    (map? v) {"$coll" "map" "count" (count v)}
    (and (coll? v) (pos? depth)) (mapv #(summarize % (dec depth)) v)
    (coll? v) {"$coll" "vector" "count" (count v)}
    :else v))

(defn- nav-path [state path depth]
  (let [v (reduce (fn [coll k]
                    (let [rk (resolve-key coll k)]
                      (if (= rk ::missing)
                        (throw (protocol-error proto/not-found (str "no " (pr-str k) " at this path")
                                               {:path path}))
                        (d/nav coll rk (get coll rk)))))
                  (api/state-view state)
                  path)]
    {:path path :value (summarize v depth)}))

(defn- under? [^File f ^File dir]
  (let [p (.toPath (.getCanonicalFile f))]
    (.startsWith p (.toPath (.getCanonicalFile dir)))))

(defn- read-file [workdir {:keys [path offset limit] :or {offset 0 limit 65536}}]
  (let [f (io/file path)]
    (when-not (and (.isAbsolute f) (under? f (io/file workdir)))
      (throw (protocol-error proto/invalid-params (str "not inside the run's work dir: " path))))
    (when-not (.isFile f)
      (throw (protocol-error proto/not-found (str "no such file: " path))))
    (with-open [raf (RandomAccessFile. f "r")]
      (let [size (.length raf)
            start (max 0 (min size (if (neg? offset) (+ size offset) offset)))
            n (int (min limit (- size start)))
            buf (byte-array n)]
        (.seek raf start)
        (.readFully raf buf)
        {:path path :offset start :next (+ start n) :size size :eof (= (+ start n) size)
         :data (-> (.newDecoder StandardCharsets/UTF_8)
                   (.onMalformedInput CodingErrorAction/REPLACE)
                   (.onUnmappableCharacter CodingErrorAction/REPLACE)
                   (.decode (ByteBuffer/wrap buf))
                   str)}))))

(defn- handle
  "The result of request `req` on connection `conn` of server `srv`."
  [srv conn {:keys [method params]}]
  (let [{:keys [run snk workdir run-id]} srv
        st @(:state snk)]
    (case method
      "hello" (do
                (when (< (:version params) 1)
                  (throw (protocol-error proto/unsupported-version
                                         (str "protocol version " (:version params) " is not supported")
                                         {:supported [proto/version]})))
                {:protocol "fleur" :version proto/version
                 :server (str "fleur " (or (some-> (resolve 'fleur.main/version) deref) "dev"))
                 :capabilities proto/capabilities
                 :run {:run-id run-id :name (get-in st [:run :name]) :workdir workdir}})
      "snapshot" {:seq (:seq st) :state st}
      "subscribe" (let [q (:queue conn)]
                    {:seq (events/subscribe! snk (:id conn)
                                             (fn [ev]
                                               (when-not (.offer ^LinkedBlockingQueue q (proto/notification ev))
                                                 ;; stuck client: drop it
                                                 (events/unsubscribe! snk (:id conn))
                                                 ((:close! conn))))
                                             (or (:since params) Long/MAX_VALUE))})
      "unsubscribe" (do (events/unsubscribe! snk (:id conn)) {})
      "nav" (nav-path st (:path params) (or (:depth params) 1))
      "read" (read-file workdir params)
      "cancel" (do (engine/cancel-run! run "run cancelled by a client")
                   {:cancelled true}))))

(defn- respond [srv conn line]
  (let [req (try (proto/decode line)
                 (catch Exception e
                   ::bad-json))]
    (if (= req ::bad-json)
      (proto/error-response nil proto/parse-error "parse error: not a JSON object" nil)
      (if-let [[code msg data] (proto/check-request req)]
        (proto/error-response (when (map? req) (:id req)) code msg data)
        (try
          (proto/response (:id req) (handle srv conn req))
          (catch clojure.lang.ExceptionInfo e
            (if-let [code (::code (ex-data e))]
              (proto/error-response (:id req) code (ex-message e) (::data (ex-data e)))
              (proto/error-response (:id req) proto/internal-error (ex-message e) nil)))
          (catch Exception e
            (proto/error-response (:id req) proto/internal-error (str (.getMessage e)) nil)))))))

;;; ---------------------------------------------------------------------------
;;; Connections and the server
;;; ---------------------------------------------------------------------------

(defn- vthread [name f]
  (-> (Thread/ofVirtual) (.name name) (.start ^Runnable f)))

(defn- serve-connection [srv ^SocketChannel ch n]
  (let [q (LinkedBlockingQueue. (int max-queue))
        closed (promise)
        id (keyword "fleur.server" (str "conn-" n))
        close! (fn [] (deliver closed true) (.offer q ::close))
        conn {:id id :queue q :close! close!}
        ^Writer w (OutputStreamWriter. (Channels/newOutputStream ch) StandardCharsets/UTF_8)
        ^BufferedReader r (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))]
    (swap! (:conns srv) assoc id conn)
    ;; writer: drain the queue until ::close
    (vthread (str "fleur-control-w-" n)
             (fn []
               (try
                 (loop []
                   (let [msg (.poll q 1 TimeUnit/SECONDS)]
                     (cond
                       (= msg ::close) nil
                       (nil? msg) (when-not (realized? closed) (recur))
                       :else (do (.write w (str (proto/encode msg) "\n"))
                                 (when (.isEmpty q) (.flush w))
                                 (recur)))))
                 (try (.flush w) (catch Exception _ nil))
                 (catch Exception _ nil)
                 (finally
                   (events/unsubscribe! (:snk srv) id)
                   (swap! (:conns srv) dissoc id)
                   (try (.close ch) (catch Exception _ nil))))))
    ;; reader: one request per line, answered in order
    (vthread (str "fleur-control-r-" n)
             (fn []
               (try
                 (loop []
                   (when-let [line (.readLine r)]
                     (when-not (str/blank? line)
                       ;; counted, so `stop!` lets a request in flight (e.g.
                       ;; the `cancel` that ends the run) get its response out
                       (swap! (:busy srv) inc)
                       (try (.put q (respond srv conn line))
                            (finally (swap! (:busy srv) dec))))
                     (recur)))
                 (catch Exception _ nil)
                 (finally (close!)))))))

(defn start!
  "Start the control server of `run` (a `fleur.engine` run context) with
   event sink `snk`. Returns the server, for `stop!`."
  [run snk]
  (let [workdir (:workdir run)
        run-id (:session-id run)
        path (socket-path workdir run-id)
        f (io/file path)
        _ (io/make-parents f)
        _ (.delete f)
        ch (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
             (.bind (UnixDomainSocketAddress/of path)))
        srv {:run run :snk snk :workdir workdir :run-id run-id :path path
             :channel ch :conns (atom {}) :busy (atom 0)}]
    (hist/write-atomic! (control-file workdir run-id)
                        (json/write-str {:socket path :protocol proto/version
                                         :pid (.pid (java.lang.ProcessHandle/current))}))
    (vthread "fleur-control-accept"
             (fn []
               (loop [n 0]
                 (when-let [c (try (.accept ch) (catch Exception _ nil))]
                   (serve-connection srv c n)
                   (recur (inc n))))))
    srv))

(defn stop!
  "Stop accepting, let every connection's writer drain what is queued (the
   run's last events), then close; remove the socket and `control.json`."
  [srv]
  (when srv
    (try (.close ^ServerSocketChannel (:channel srv)) (catch Exception _ nil))
    (.delete (control-file (:workdir srv) (:run-id srv)))
    (.delete (io/file (:path srv)))
    (let [deadline (+ (System/currentTimeMillis) 2000)]
      (while (and (pos? @(:busy srv)) (< (System/currentTimeMillis) deadline))
        (Thread/sleep 5)))
    (doseq [{:keys [close!]} (vals @(:conns srv))] (close!))
    (let [deadline (+ (System/currentTimeMillis) 2000)]
      (while (and (seq @(:conns srv)) (< (System/currentTimeMillis) deadline))
        (Thread/sleep 10)))))
