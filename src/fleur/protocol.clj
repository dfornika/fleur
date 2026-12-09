(ns fleur.protocol
  "The run control protocol: messages between a running Fleur process and
   its clients (the cockpit TUI, scripts, editors), as Malli schemas.

   Transport: JSON-RPC 2.0, one JSON object per line (UTF-8, `\\n`), over the
   run's Unix socket (see `fleur.server`). Clients send requests; the server
   answers each with a response carrying the same `id`, and pushes run events
   to subscribed clients as `event` notifications (no `id`).

   The schemas are the protocol's single source of truth: requests are
   validated against them (failures become JSON-RPC `invalid params` errors
   with readable messages), the tests check responses and notifications
   against them, and `json-schema` renders them for `docs/protocol.md` and
   non-Clojure clients."
  (:require [clojure.data.json :as json]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as mjs]))

(def version
  "The protocol version, sent in the `hello` response. Bumped on
   incompatible changes; additions (new methods, new optional fields) keep
   it."
  1)

(def capabilities
  "What this server supports, sent in the `hello` response."
  ["snapshot" "subscribe" "nav" "read" "cancel"])

;;; ---------------------------------------------------------------------------
;;; Schemas
;;; ---------------------------------------------------------------------------

(def Id [:or :int :string])

(def NodePath
  "A path into the navigable run state (`fleur.api/state-view`): map keys as
   strings, vector indices as integers, e.g.
   `[\"steps\", \"align\", \"tasks\", \"/w/ab/cd…\", \"files\", \"command.err\"]`."
  [:vector [:or :string :int]])

(def params
  "The `params` schema of each request method."
  {"hello"       [:map {:closed false}
                  [:version {:doc "the newest protocol version the client speaks"} :int]
                  [:client {:optional true :doc "client name and version, for logs"} :string]]
   "snapshot"    [:map]
   "subscribe"   [:map
                  [:since {:optional true
                           :doc "send recorded events after this seq first (0 = the whole run)"}
                   [:int {:min 0}]]]
   "unsubscribe" [:map]
   "nav"         [:map
                  [:path NodePath]
                  [:depth {:optional true :doc "levels of nested collections to include (default 1)"}
                   [:int {:min 0 :max 8}]]]
   "read"        [:map
                  [:path {:doc "an absolute path inside the run's work dir"} :string]
                  [:offset {:optional true :doc "byte offset; negative = from the end"} :int]
                  [:limit {:optional true :doc "bytes to return (default 65536, at most 1 MiB)"}
                   [:int {:min 0 :max 1048576}]]]
   "cancel"      [:map]})

(def Request
  [:map
   [:jsonrpc [:= "2.0"]]
   [:id Id]
   [:method (into [:enum] (sort (keys params)))]
   [:params {:optional true} [:map-of :keyword :any]]])

(def Event
  "A recorded run event (`fleur.events`): `data` depends on `event`."
  [:map
   [:seq :int]
   [:t {:doc "epoch milliseconds"} :int]
   [:event :string]
   [:data [:map-of :keyword :any]]])

(def results
  "The `result` schema of each method's successful response."
  {"hello"       [:map
                  [:protocol [:= "fleur"]]
                  [:version :int]
                  [:server :string]
                  [:capabilities [:vector :string]]
                  [:run [:map [:run-id :string] [:name {:optional true} [:maybe :string]] [:workdir :string]]]]
   "snapshot"    [:map
                  [:seq {:doc "the last event folded into state"} :int]
                  [:state {:doc "the run state (fleur.events), as JSON"} [:map-of :keyword :any]]]
   "subscribe"   [:map [:seq {:doc "the last event sent before live events follow"} :int]]
   "unsubscribe" [:map]
   "nav"         [:map [:path NodePath] [:value :any]]
   "read"        [:map
                  [:path :string]
                  [:offset :int]
                  [:next {:doc "offset to continue from"} :int]
                  [:size :int]
                  [:eof :boolean]
                  [:data {:doc "UTF-8 text (invalid bytes replaced)"} :string]]
   "cancel"      [:map [:cancelled :boolean]]})

(def ErrorObject
  [:map
   [:code :int]
   [:message :string]
   [:data {:optional true} :any]])

(def Response
  [:or
   [:map [:jsonrpc [:= "2.0"]] [:id Id] [:result :any]]
   [:map [:jsonrpc [:= "2.0"]] [:id [:maybe Id]] [:error ErrorObject]]])

(def Notification
  [:map
   [:jsonrpc [:= "2.0"]]
   [:method [:enum "event"]]
   [:params Event]])

;;; Error codes (JSON-RPC 2.0 reserves -32768..-32000)
(def parse-error -32700)
(def invalid-request -32600)
(def method-not-found -32601)
(def invalid-params -32602)
(def internal-error -32603)
(def not-found -32001)
(def unsupported-version -32002)

;;; ---------------------------------------------------------------------------
;;; Validation and codec
;;; ---------------------------------------------------------------------------

(def ^:private request-validator (m/validator Request))
(def ^:private param-validators (update-vals params m/validator))

(defn- explain-msg [schema value]
  (me/humanize (m/explain schema value)))

(defn check-request
  "Validate a parsed request. Returns nil if valid, else `[code message
   data]` for a JSON-RPC error."
  [req]
  (cond
    (not (map? req)) [invalid-request "a request must be a JSON object" nil]
    (and (contains? req :method) (string? (:method req))
         (not (contains? params (:method req))))
    [method-not-found (str "unknown method " (pr-str (:method req))) {:methods (sort (keys params))}]
    (not (request-validator req)) [invalid-request "invalid request" (explain-msg Request req)]
    (not ((param-validators (:method req)) (or (:params req) {})))
    [invalid-params (str "invalid params for " (:method req))
     (explain-msg (params (:method req)) (or (:params req) {}))]))

(defn- json-value [_k v]
  (cond
    (keyword? v) (if-let [ns (namespace v)] (str ns "/" (name v)) (name v))
    (symbol? v) (str v)
    (instance? java.io.File v) (str v)
    (instance? Throwable v) (str (.getMessage ^Throwable v))
    (or (map? v) (sequential? v) (set? v) (string? v) (number? v) (boolean? v) (nil? v)) v
    :else (str v)))

(defn encode
  "A message as one JSON line (no newline). Keywords become strings."
  [msg]
  (json/write-str msg :value-fn json-value :escape-slash false :escape-unicode false
                  :key-fn (fn [k] (if (keyword? k) (if-let [ns (namespace k)] (str ns "/" (name k)) (name k)) (str k)))))

(defn decode
  "Parse one JSON line (keyword keys). Throws on malformed JSON."
  [line]
  (json/read-str line :key-fn keyword))

(defn response [id result] {:jsonrpc "2.0" :id id :result result})

(defn error-response [id code message data]
  {:jsonrpc "2.0" :id id :error (cond-> {:code code :message message} (some? data) (assoc :data data))})

(defn notification [event] {:jsonrpc "2.0" :method "event" :params event})

;;; ---------------------------------------------------------------------------
;;; JSON Schema
;;; ---------------------------------------------------------------------------

(defn json-schema
  "The protocol as JSON Schema: the envelope schemas plus each method's
   params and result."
  []
  {:request (mjs/transform Request)
   :response (mjs/transform Response)
   :notification (mjs/transform Notification)
   :error (mjs/transform ErrorObject)
   :methods (into (sorted-map)
                  (for [k (keys params)]
                    [k {:params (mjs/transform (params k)) :result (mjs/transform (results k))}]))})

(def schema-file "docs/protocol.schema.json")

(defn json-schema-text
  "The protocol's JSON Schema, pretty-printed, as committed in
   `docs/protocol.schema.json` (a test keeps them in sync)."
  []
  (str (with-out-str (json/pprint (json-schema) :escape-slash false)) ))

(defn write-json-schema!
  "Regenerate `docs/protocol.schema.json` (run after changing a schema)."
  []
  (spit schema-file (json-schema-text)))
