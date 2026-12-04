(ns fleur.expression
  "Evaluation of CWL parameter references and expressions.

   CWL defines two flavours of expression, both introduced by `$`:

   - **Parameter references** — `$(...)` whose body is a restricted grammar:
     a root symbol (`inputs`, `self`, `runtime`, ...) followed by `.field`,
     `['field']`, `[\"field\"]`, or `[index]` accessors. These are evaluated by
     a small pure-Clojure walker and require no JavaScript engine.

   - **JavaScript expressions** — `$(...)` (an expression) and `${...}` (a
     function body) evaluated as ECMAScript 5.1. Per the spec these are only
     allowed when `InlineJavascriptRequirement` is in effect. We evaluate them
     with Mozilla Rhino, a pure-Java engine.

   A string may contain several expressions mixed with literal text. If the
   whole string is a single expression the evaluated value keeps its type;
   otherwise each result is coerced to a string and concatenated. `\\$(` and
   `\\${` are literal escapes."
  (:require [clojure.string :as str])
  (:import [org.mozilla.javascript Context Scriptable ScriptableObject
            NativeArray Undefined]))

;;; ---------------------------------------------------------------------------
;;; Parameter references (pure Clojure, no JS engine)
;;; ---------------------------------------------------------------------------

(def ^:private parameter-reference-re
  #"\w+(?:\.\w+|\['(?:[^'\\]|\\.)*'\]|\[\"(?:[^\"\\]|\\.)*\"\]|\[[0-9]+\])*")

(def ^:private segment-re
  #"\.(\w+)|\[([0-9]+)\]|\['((?:[^'\\]|\\.)*)'\]|\[\"((?:[^\"\\]|\\.)*)\"\]")

(defn- unescape-quotes [s]
  (-> s (str/replace "\\'" "'") (str/replace "\\\"" "\"")))

(defn parse-parameter-reference
  "If `body` is a CWL parameter reference, return `[root & accessors]` where
   accessors are field-name strings or integer indices. Otherwise return nil."
  [body]
  (let [body (str/trim body)]
    (when (re-matches parameter-reference-re body)
      (let [root (re-find #"^\w+" body)
            accessors (map (fn [[_ dot idx sq dq]]
                             (cond
                               dot dot
                               idx (Long/parseLong idx)
                               sq  (unescape-quotes sq)
                               dq  (unescape-quotes dq)))
                           (re-seq segment-re body))]
        (into [root] accessors)))))

(defn- type-name [v]
  (cond
    (nil? v)        "null"
    (map? v)        "object"
    (sequential? v) "array"
    (string? v)     "string"
    (boolean? v)    "boolean"
    (number? v)     "number"
    :else           (.getSimpleName (class v))))

(defn- access
  "Follow one accessor into a value, as cwltool does for parameter references:
   a field name into a map (string or keyword key), `length` of an array, or
   an integer index into an array. Anything else — a field of a non-object
   (including null), a missing field, an index out of range — is an error.
   `parsed` is the reference so far, for the message."
  [[parsed node] key]
  (let [seg (if (integer? key) (str "[" key "]") (str "." key))
        fail #(throw (ex-info (str "Invalid parameter reference " parsed seg ": " %)
                              {:reference (str parsed seg) :fleur/error :expression}))]
    [(str parsed seg)
     (cond
       (integer? key)
       (cond
         (not (sequential? node)) (fail (str parsed " is " (type-name node) ", cannot index on int " key))
         (>= key (count node))    (fail (str "index " key " out of range (length " (count node) ")"))
         :else                    (nth (vec node) key))

       (and (= "length" key) (sequential? node)) (count node)

       (not (map? node))
       (fail (str parsed " is " (type-name node) ", cannot access field '" key "'"))

       :else
       (let [k (keyword key)]
         (cond
           (contains? node k)   (get node k)
           (contains? node key) (get node key)
           :else (fail (str parsed " does not contain key '" key "'")))))]))

(defn eval-parameter-reference
  "Evaluate `[root & accessors]` against `context` (a map keyed by keyword,
   e.g. {:inputs .. :self .. :runtime ..}). As in cwltool, a reference to an
   unknown root, a missing field, a field of a non-object (e.g. of null) or an
   out-of-range index is an error; the bare root `null` is null."
  [context accessors]
  (let [[root & more] accessors]
    (if (and (= "null" root) (empty? more))
      nil
      (let [k (keyword root)]
        (when-not (or (contains? context k) (#{"inputs" "self" "runtime"} root))
          (throw (ex-info (str "Invalid parameter reference: " root " is not defined")
                          {:reference root :fleur/error :expression})))
        (second (reduce access [root (get context k)] more))))))

;;; ---------------------------------------------------------------------------
;;; JavaScript evaluation (Mozilla Rhino, ECMAScript 5.1+)
;;; ---------------------------------------------------------------------------

(defn- clj->js
  "Convert a Clojure value into something Rhino can hold in `scope`."
  [^Context ctx ^Scriptable scope v]
  (cond
    (map? v)        (let [o (.newObject ctx scope)]
                      (doseq [[k val] v]
                        (ScriptableObject/putProperty o (name k) (clj->js ctx scope val)))
                      o)
    (sequential? v) (let [arr (.newArray ctx scope (int (count v)))]
                      (doseq [[i val] (map-indexed vector v)]
                        (ScriptableObject/putProperty arr (int i) (clj->js ctx scope val)))
                      arr)
    (keyword? v)    (name v)
    ;; JS numbers are IEEE doubles; integer-valued doubles print without a
    ;; decimal point, and js->clj re-integerizes on the way out.
    (number? v)     (double v)
    :else           v))                 ; String, Boolean, or nil (JS null)

(defn- js->clj
  "Convert a Rhino result back into Clojure data."
  [v]
  (cond
    (nil? v)                     nil
    (instance? Undefined v)      nil
    (instance? CharSequence v)   (str v)
    (instance? Boolean v)        v
    (instance? Number v)         (let [d (double v)]
                                   (if (and (Double/isFinite d) (== d (Math/floor d)))
                                     (long d)
                                     d))
    (instance? NativeArray v)    (let [^NativeArray a v]
                                   (mapv #(js->clj (ScriptableObject/getProperty a (int %)))
                                         (range (.getLength a))))
    (instance? Scriptable v)     (let [^Scriptable o v]
                                   (into {}
                                         (for [id (.getIds o)]
                                           [(keyword (str id))
                                            (js->clj (ScriptableObject/getProperty o (str id)))])))
    :else                        v))

(defn eval-js
  "Evaluate a CWL JavaScript expression `body` against `context`. When
   `function-body?` (the `${...}` form) the body is wrapped and invoked;
   otherwise (`$(...)`) it is evaluated as a parenthesized expression, so an
   object literal like `$({'a': 1})` is not mistaken for a block. Strings under
   the context key `:fleur/expression-lib` (InlineJavascriptRequirement's
   `expressionLib`) are evaluated first in the same scope. Qualified-keyword
   context keys are not exposed to JavaScript."
  [context body function-body?]
  (let [ctx (Context/enter)]
    (try
      (.setOptimizationLevel ctx -1)    ; interpreter mode: portable, no bytecode
      ;; 1.7, not ES6: Rhino 1.7.15 in 1.8+/ES6 mode breaks e.g.
      ;; `Array.apply(null, {length: n}).map(...)` ("Cannot find default value")
      (.setLanguageVersion ctx Context/VERSION_1_7)
      (let [scope (.initStandardObjects ctx)]
        (doseq [[k v] context
                :when (not (qualified-keyword? k))]
          (ScriptableObject/putProperty scope (name k) (clj->js ctx scope v)))
        ;; InlineJavascriptRequirement.expressionLib: definitions evaluated in
        ;; the same scope before the expression itself.
        (doseq [[i lib] (map-indexed vector (:fleur/expression-lib context))]
          (.evaluateString ctx scope (str lib) (str "expressionLib#" i) 1 nil))
        (let [src (if function-body?
                    (str "(function() {" body "\n})();")
                    (str "(" body "\n)"))]
          (js->clj (.evaluateString ctx scope src "cwl-expression" 1 nil))))
      (catch org.mozilla.javascript.RhinoException e
        (throw (ex-info (str "Error evaluating CWL expression: " (.getMessage e))
                        {:body body :function-body? function-body?} e)))
      (finally
        (Context/exit)))))

;;; ---------------------------------------------------------------------------
;;; Top-level evaluation / interpolation (a port of cwl-utils' scanner and
;;; interpolate, which cwltool uses)
;;; ---------------------------------------------------------------------------

(defn- py-json-string [^String s]
  (let [sb (StringBuilder. "\"")]
    (doseq [c s]
      (case c
        \" (.append sb "\\\"")
        \\ (.append sb "\\\\")
        \newline (.append sb "\\n")
        \return (.append sb "\\r")
        \tab (.append sb "\\t")
        \backspace (.append sb "\\b")
        \formfeed (.append sb "\\f")
        (if (or (< (int c) 0x20) (> (int c) 0x7e))
          (.append sb (format "\\u%04x" (int c)))
          (.append sb c))))
    (.append sb "\"")
    (str sb)))

(defn- py-float [d]
  (let [d (double d)]
    (cond
      (Double/isNaN d) "NaN"
      (Double/isInfinite d) (if (pos? d) "Infinity" "-Infinity")
      :else (let [s (str d)]
              ;; Python repr: 1e-05, 1e+16
              (if (str/includes? s "E")
                (let [[m e] (str/split s #"E")
                      m (str/replace m #"\.0$" "")
                      e (Long/parseLong e)]
                  (str m "e" (if (neg? e) "-" "+") (format "%02d" (Math/abs e))))
                s)))))

(defn py-json-dumps
  "Serialize `v` like Python's `json.dumps(v, sort_keys=True)`, as cwltool does
   when interpolating a non-string into a string: `, `/`: ` separators, sorted
   keys, ASCII-escaped strings."
  [v]
  (cond
    (nil? v)        "null"
    (true? v)       "true"
    (false? v)      "false"
    (string? v)     (py-json-string v)
    (keyword? v)    (py-json-string (name v))
    (integer? v)    (str v)
    (number? v)     (py-float v)
    (map? v)        (str "{"
                         (str/join ", " (for [[k x] (sort-by (fn [[k _]] (if (keyword? k) (name k) (str k))) v)
                                              :when (not (qualified-keyword? k))]
                                          (str (py-json-string (if (keyword? k) (name k) (str k)))
                                               ": " (py-json-dumps x))))
                         "}")
    (sequential? v) (str "[" (str/join ", " (map py-json-dumps v)) "]")
    :else           (py-json-string (str v))))

(defn- scanner
  "Find the next CWL-relevant segment of `s`: an expression `$(...)`/`${...}`
   (respecting nesting and quoted strings) or a backslash escape. Returns
   `[start end]` (end exclusive) or nil."
  [^String s]
  (let [n (count s)]
    (loop [i 0, stack [:default], start 0]
      (if (>= i n)
        (if (and (> (count stack) 1)
                 (not (and (= 2 (count stack)) (#{:backslash :dollar} (peek stack)))))
          (throw (ex-info (str "Substitution error, unfinished block starting at position "
                               start ": '" (subs s start) "'")
                          {:string s :start start}))
          nil)
        (let [c (.charAt s i)
              state (peek stack)]
          (case state
            :default
            (cond
              (= c \$)  (recur (inc i) (conj stack :dollar) start)
              (= c \\)  (recur (inc i) (conj stack :backslash) start)
              :else     (recur (inc i) stack start))

            :backslash
            (let [stack (pop stack)]
              (if (= :default (peek stack))
                [(dec i) (inc i)]
                (recur (inc i) stack start)))

            :dollar
            (cond
              (= c \() (recur (inc i) (conj stack :paren) (dec i))
              (= c \{) (recur (inc i) (conj stack :brace) (dec i))
              ;; not an expression: re-scan this character in the outer state
              :else    (recur i (pop stack) start))

            (:paren :brace)
            (let [[open close] (if (= state :paren) [\( \)] [\{ \}])]
              (cond
                (= c open)  (recur (inc i) (conj stack state) start)
                (= c close) (let [stack (pop stack)]
                              (if (= :dollar (peek stack))
                                [start (inc i)]
                                (recur (inc i) stack start)))
                (= c \')    (recur (inc i) (conj stack :single-quote) start)
                (= c \")    (recur (inc i) (conj stack :double-quote) start)
                :else       (recur (inc i) stack start)))

            :single-quote
            (cond
              (= c \') (recur (inc i) (pop stack) start)
              (= c \\) (recur (inc i) (conj stack :backslash) start)
              :else    (recur (inc i) stack start))

            :double-quote
            (cond
              (= c \") (recur (inc i) (pop stack) start)
              (= c \\) (recur (inc i) (conj stack :backslash) start)
              :else    (recur (inc i) stack start))))))))

(defn- eval-segment
  "Evaluate one `$(...)`/`${...}` segment (including the `$`)."
  [^String seg context js?]
  (let [brace? (= \{ (.charAt seg 1))
        body (subs seg 2 (dec (count seg)))]
    (if js?
      (eval-js context body brace?)
      (if brace?
        (throw (ex-info "${...} requires InlineJavascriptRequirement" {:body body}))
        (if-let [accessors (parse-parameter-reference body)]
          (eval-parameter-reference context accessors)
          (throw (ex-info "Non-trivial $(...) expression requires InlineJavascriptRequirement"
                          {:body body})))))))

(defn needs-parsing?
  "True if `s` is a string containing `$(` or `${` (cwltool's test for
   whether a value is evaluated at all)."
  [s]
  (and (string? s) (or (str/includes? s "$(") (str/includes? s "${"))))

(defn evaluate
  "Evaluate a CWL value `v` against `context` ({:inputs .. :self .. :runtime ..}),
   following cwltool/cwl-utils `interpolate`.

   Non-strings, and strings without `$(`/`${`, are returned unchanged.
   Otherwise the string is (by default) whitespace-trimmed; a string that is
   exactly one expression returns the raw value (type preserved); otherwise
   each expression result is spliced in (strings as-is, anything else as
   Python-style JSON) and backslash escapes apply: `\\$(` and `\\${` produce
   a literal `$(`/`${`, and `\\\\` a single backslash.

   opts: `:js?` true enables full JavaScript (InlineJavascriptRequirement);
   `:strip-whitespace?` (default true) false keeps surrounding whitespace (as
   for InitialWorkDir entries)."
  ([v context] (evaluate v context nil))
  ([v context {:keys [js? strip-whitespace?] :or {js? false strip-whitespace? true}}]
   (if-not (needs-parsing? v)
     v
     (let [scan0 (if strip-whitespace? (str/trim v) v)]
       (loop [^String scan scan0, parts [], first? true]
         (if-let [[s e] (scanner scan)]
           (let [prefix (subs scan 0 s)]
             (if (= \$ (.charAt scan (int s)))
               (let [r (eval-segment (subs scan s e) context js?)]
                 (if (and (zero? s) (= e (count scan)) first?)
                   r
                   (recur (subs scan e)
                          (conj parts prefix (if (string? r) r (py-json-dumps r)))
                          false)))
               ;; a backslash escape (three-character lookahead)
               (let [la (subs scan s (min (count scan) (inc e)))]
                 (cond
                   (or (= la "\\$(") (= la "\\${"))
                   (recur (subs scan (inc e)) (conj parts prefix (subs la 1)) false)

                   (= \\ (.charAt ^String la 1))
                   (recur (subs scan e) (conj parts prefix "\\") false)

                   :else
                   (recur (subs scan e) (conj parts prefix (subs la 0 2)) false)))))
           (apply str (conj parts scan))))))))

(defn contains-expression?
  "True if `s` is a string that contains an unescaped CWL expression."
  [s]
  (and (needs-parsing? s)
       (boolean
        (loop [^String scan s]
          (when-let [[st e] (scanner scan)]
            (if (= \$ (.charAt scan (int st)))
              true
              (let [la (subs scan st (min (count scan) (inc e)))]
                (recur (subs scan (if (or (= la "\\$(") (= la "\\${")) (inc e) e))))))))))
