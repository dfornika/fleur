(ns fleur.command-line-tool
  (:require [clojure.string :as str]
            [clojure.java.shell :as shell]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [fleur.expression :as expr]
            [fleur.log :as log]
            [fleur.runtime :as rt]
            [fleur.staging :as stg]
            [fleur.types :as types]
            [fleur.docker :as docker]))

(defn assoc-input-with-value
  "Associate a value with a specific input in the tool. An explicit `null`
   for an input with a `default` keeps the default (as cwltool does)."
  [tool [input-key input]]
  (if (and (nil? input) (contains? (get-in tool [:inputs input-key]) :default))
    tool
    (assoc-in tool [:inputs input-key :value] input)))

(defn assoc-inputs-with-values
  "Associate provided input values with the tool's inputs."
  [command-line-tool provided-inputs]
  (reduce assoc-input-with-value command-line-tool provided-inputs))

(defn assoc-default-if-exists
  "If a :default is provided, assoc is as the :value. Otherwise return
   the input unmodified"
  [input]
  (if (contains? input :default)
    (assoc input :value (:default input))
    input))

(defn assoc-inputs-with-default-values
  "For each input, assoc any :default value as the :value"
  [command-line-tool]
  (let [tool-inputs (:inputs command-line-tool)]
    (update command-line-tool :inputs
            (fn [inputs]
              (into {} (mapv (fn [[input-key input]]
                               [input-key (assoc-default-if-exists input)]) inputs))))))

(defn input-sorter
  "Sort inputs by their :position in the :inputBinding."
  [[_ input]]
  (get-in input [:inputBinding :position] 0)) ; Default to 0 if no position is specified

(defn sort-inputs
  "Sort the tool's inputs by their :position."
  [inputs]
  (sort-by input-sorter inputs))

(defn input-type
  "Return the CWL type kind of an input/parameter as a keyword (`:File`,
   `:string`, `:array`, `:record`, `:union`, ...). Compound types (schema maps,
   unions) are handled; nil when there is no type."
  [spec]
  (some-> (types/kind (:type spec)) keyword))

(defn format-number
  "Render a number for the command line. Floating-point values never use
   scientific notation (CWL: very small/large floats are written out as
   decimals), and integral doubles drop the trailing `.0`."
  [n]
  (if (or (instance? Double n) (instance? Float n) (instance? BigDecimal n))
    (let [d (double n)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        (str d)
        (.toPlainString (.stripTrailingZeros (BigDecimal/valueOf d)))))
    (str n)))

(defn- tostr
  "Represent a single value as a command-line string: Files/Directories by
   their `path`, numbers without scientific notation."
  [v]
  (cond
    (and (map? v) (#{"File" "Directory"} (some-> (:class v) name)))
    (str (or (:path v) (stg/location->path (:location v))))
    (number? v) (format-number v)
    :else       (str v)))

(defn shell-quote
  "Quote `s` for a POSIX shell, like Python's `shlex.quote`: safe strings are
   left as they are, anything else is wrapped in single quotes."
  [s]
  (cond
    (= "" s) "''"
    (re-matches #"[\w@%+=:,./-]+" s) s
    :else (str "'" (str/replace s "'" "'\"'\"'") "'")))

(defn inline-javascript?
  "True if the tool enables InlineJavascriptRequirement via requirements or
   hints (supporting both the list-of-maps and map-keyed-by-class shapes)."
  [tool]
  (let [names (mapcat (fn [reqs]
                        (cond
                          (map? reqs)        (map name (keys reqs))
                          (sequential? reqs) (keep #(some-> (:class %) name) reqs)
                          :else              nil))
                      [(:requirements tool) (:hints tool)])]
    (boolean (some #{"InlineJavascriptRequirement"} names))))

(defn- requirement
  "The spec for requirement/hint `class-name` (a string), searching
   `:requirements` first then `:hints`, and supporting both the list-of-maps and
   map-keyed-by-class shapes. Returns nil when absent."
  [tool class-name]
  (some (fn [reqs]
          (cond
            (map? reqs)        (get reqs (keyword class-name))
            (sequential? reqs) (some #(when (= class-name (some-> (:class %) name))
                                        (dissoc % :class))
                                     reqs)
            :else              nil))
        [(:requirements tool) (:hints tool)]))

(defn env-vars
  "Environment variables defined by an `EnvVarRequirement`, evaluated against
   `context` (values may be CWL expressions). `envDef` may be a map
   `{VAR value}` or a list `[{:envName VAR :envValue value}]`. Returns
   `{\"VAR\" \"value\"}` (string keys/values), or nil when the requirement is absent."
  [tool context js?]
  (when-let [req (requirement tool "EnvVarRequirement")]
    (let [envdef (:envDef req)
          ev     (fn [v] (str (if context (expr/evaluate v context {:js? js?}) v)))]
      (cond
        (map? envdef)        (into {} (map (fn [[k v]] [(name k) (ev v)]) envdef))
        (sequential? envdef) (into {} (map (fn [m] [(name (:envName m)) (ev (:envValue m))]) envdef))
        :else                {}))))

(defn cwl-env
  "The environment CWL defines for a tool run: HOME = runtime.outdir and
   TMPDIR = runtime.tmpdir (when known)."
  [runtime]
  (cond-> {}
    (:outdir runtime) (assoc "HOME" (str (:outdir runtime)))
    (:tmpdir runtime) (assoc "TMPDIR" (str (:tmpdir runtime)))))

(defn evaluation-context
  "Build an expression-evaluation context from a tool and a `runtime` map.
   `:inputs` maps each input id to its current value; `:runtime` carries
   runtime.* values (outdir, tmpdir, cores, ram, ...)."
  [tool runtime]
  (let [lib (:expressionLib (requirement tool "InlineJavascriptRequirement"))]
    (cond-> {:inputs (into {} (map (fn [[k input]] [k (:value input)]) (:inputs tool)))
             :runtime (or runtime {})}
      (seq lib) (assoc :fleur/expression-lib (vec lib)))))

(defn- eval-when-context
  "Evaluate `v` against `context` when a context is supplied; otherwise return
   `v` unchanged (expressions are emitted literally without a context)."
  [v context js?]
  (if context (expr/evaluate v context {:js? js?}) v))

;;; ---------------------------------------------------------------------------
;;; Command-line bindings (a port of cwltool's Builder.bind_input /
;;; generate_arg). Each binding is a map with a `:position` sort key (a vector
;;; of ints and strings), an optional `:datum`, and the CommandLineBinding
;;; fields (`:prefix`, `:separate`, `:itemSeparator`, `:valueFrom`,
;;; `:shellQuote`).
;;; ---------------------------------------------------------------------------

(defn- eval-position
  "A binding's `position`, evaluating an expression (with `self` = datum).
   With `allow-nil?` (used for `arguments`) a null result means 0."
  [{:keys [context js?]} position datum & [allow-nil?]]
  (if (string? position)
    (if context
      (let [r (expr/evaluate position (assoc context :self datum) {:js? js?})
            r (if (and allow-nil? (nil? r)) 0 r)]
        (if (integer? r)
          r
          (throw (ex-info (str "'position' expressions must evaluate to an int, not "
                               (pr-str r) " (from " position ")")
                          {:position position :result r}))))
      0)
    (or position 0)))

(defn- as-vec [x] (cond (nil? x) [] (sequential? x) (vec x) :else [x]))

(defn- wrap-binding
  "Prefix each nested binding's position with this level's, then append this
   level's binding itself (when there is one)."
  [binding nested]
  (if binding
    (conj (mapv #(update % :position (fn [p] (vec (concat (:position binding) p)))) nested)
          binding)
    (vec nested)))

(defn- any-kind
  "The concrete kind of a value bound against type Any."
  [datum]
  (cond
    (and (map? datum) (= "File" (some-> (:class datum) name)))      "File"
    (and (map? datum) (= "Directory" (some-> (:class datum) name))) "Directory"
    (map? datum)                                                     "record"
    (sequential? datum)                                              "array"
    :else                                                            "Any"))

(defn- bind-input
  "Bindings contributed by `datum` bound against `schema` (a map with `:type`
   and optionally `:inputBinding`), following CWL's recursive rules for
   unions, arrays, records and nested input bindings (a port of cwltool's
   `bind_input`). `lead-pos`/`tail-pos` are spliced around this level's
   position in the sort key."
  [env schema datum lead-pos tail-pos]
  (let [defs (:defs env)
        ib (:inputBinding schema)
        binding (when (map? ib)
                  (let [p (if (contains? ib :position)
                            (as-vec (eval-position env (:position ib) datum))
                            [0])]
                    (assoc ib
                           :position (vec (concat (as-vec lead-pos) p (as-vec tail-pos)))
                           :datum datum)))
        value-from? (contains? binding :valueFrom)
        t (let [t (:type schema)
                t (if (keyword? t) (name t) t)]
            (cond
              (and (string? t) (or (str/ends-with? t "?") (str/ends-with? t "[]")))
              (types/resolve-type t)
              ;; a bare "array" type (no items) binds like {type: array, items: Any}
              (and (= "array" t) (not (contains? schema :items)))
              {:type "array" :items "Any"}
              :else t))
        carry (select-keys schema [:secondaryFiles :format :streamable :loadContents])]
    (cond
      ;; union: bind against the first member the datum matches
      (sequential? t)
      (let [member (or (types/select-member t datum defs)
                       (throw (ex-info (str (pr-str datum) " is not a valid value for union type "
                                            (pr-str (mapv types/kind t)))
                                       {:datum datum :type t})))
            inner (bind-input env (assoc schema :type member) datum lead-pos tail-pos)]
        ;; with a valueFrom only this level's binding is emitted
        (if value-from? (if binding [binding] []) inner))

      ;; a schema map (array/record/enum): its own inputBinding nests inside
      (map? t)
      (let [st (merge (if (and binding
                               (not (contains? t :inputBinding))
                               (= "array" (types/kind (:type t) defs))
                               (not (contains? binding :itemSeparator)))
                        (assoc t :inputBinding {})
                        t)
                      carry)
            inner (bind-input env st datum lead-pos tail-pos)]
        (wrap-binding binding (if value-from? [] inner)))

      :else
      (let [named (when (and (string? t) (not (contains? types/primitive-names t)))
                    (get defs (types/fragment t)))
            sch (or named schema)
            k (let [k (if named (types/kind (:type named) defs) (types/kind t defs))]
                (if (= "Any" k) (any-kind datum) k))
            nested (case k
                     "record"
                     (let [fields (if (and (= "Any" (types/kind t defs)) (map? datum))
                                    (map (fn [fk] {:name (name fk) :type "Any"}) (keys datum))
                                    (types/record-fields (assoc sch :type "record") defs))]
                       (mapcat (fn [f]
                                 (let [fname (:name f)
                                       fv (get datum (keyword fname) (get datum fname))]
                                   (when (some? fv)
                                     (bind-input env f fv lead-pos fname))))
                               fields))

                     "array"
                     (let [items (or (:items sch) "Any")]
                       (mapcat (fn [n item]
                                 (bind-input env
                                             (merge {:type items
                                                     :inputBinding (when binding (assoc binding :datum item))}
                                                    carry)
                                             item n tail-pos))
                               (range) datum))
                     [])]
        ;; an array passes its binding down to each item instead
        (wrap-binding (when-not (= "array" k) binding) nested)))))

(defn- generate-arg
  "Render one binding to its command-line tokens."
  [{:keys [context js?]} binding]
  (let [value (if (contains? binding :valueFrom)
                (eval-when-context (:valueFrom binding)
                                   (when context (assoc context :self (:datum binding)))
                                   js?)
                (:datum binding))
        prefix (:prefix binding)
        sep (get binding :separate true)
        item-sep (:itemSeparator binding)
        argl (cond
               (sequential? value)
               (cond
                 (and item-sep (seq value)) [(str/join item-sep (map tostr value))]
                 (contains? binding :valueFrom) ::list
                 (and prefix (seq value)) ::prefix-only
                 :else ::none)

               (and (map? value) (#{"File" "Directory"} (some-> (:class value) name))) [value]
               (map? value)      (if prefix ::prefix-only ::none)
               (true? value)     (if prefix ::prefix-only ::none)
               (or (false? value) (nil? value)) ::none
               :else             [value])]
    (case argl
      ::none        []
      ::prefix-only [prefix]
      ::list        (into (if prefix [prefix] []) (map tostr value))
      (vec (mapcat (fn [j]
                     (cond
                       (nil? prefix) [(tostr j)]
                       sep           [prefix (tostr j)]
                       :else         [(str prefix (tostr j))]))
                   argl)))))

(defn- compare-position
  "Compare two binding sort keys like cwltool (Python 2 style): element-wise,
   a shorter key first on a common prefix, and an int/string pair compared as
   strings."
  [a b]
  (loop [a (seq a) b (seq b)]
    (cond
      (and (nil? a) (nil? b)) 0
      (nil? a) -1
      (nil? b) 1
      :else
      (let [i (first a) j (first b)]
        (if (= i j)
          (recur (next a) (next b))
          (if (or (string? i) (string? j))
            (compare (str i) (str j))
            (compare i j)))))))

(defn shell-command?
  "True if the tool declares ShellCommandRequirement."
  [tool]
  (boolean (requirement tool "ShellCommandRequirement")))

(defn command-line-bindings
  "All command-line bindings for `tool` (baseCommand, arguments and inputs),
   sorted by position."
  [tool env]
  (let [base (:baseCommand tool)
        base-bindings (map-indexed (fn [i c] {:position [-1000000 i] :datum c})
                                   (as-vec base))
        arg-bindings (map-indexed
                      (fn [i arg]
                        (cond
                          (map? arg)
                          (let [p (:position arg)
                                p (if (string? p)
                                    (eval-position env p nil true)
                                    (or p 0))]
                            (assoc arg :position [p i]))

                          (expr/contains-expression? arg)
                          {:position [0 i] :valueFrom arg}

                          :else {:position [0 i] :datum arg}))
                      (:arguments tool))
        input-bindings (mapcat (fn [[k input]]
                                 (let [v (:value input)]
                                   (when (some? v)
                                     (bind-input env (assoc input :name (name k)) v [] (name k)))))
                               (:inputs tool))]
    (sort-by :position compare-position
             (concat input-bindings base-bindings arg-bindings))))

(defn build-command-line
  "Build the command line for a tool per the CWL algorithm (CommandLineTool
   §4.1): collect bindings from `baseCommand`, `arguments` and the inputs
   (recursing into records, arrays and unions), sort them by position, and
   render each to tokens.

   Under ShellCommandRequirement the tokens are joined into a single shell
   script (each quoted unless its binding has `shellQuote: false`) and the
   command line becomes `[\"/bin/sh\" \"-c\" script]`.

   With the 2-arity form, `context` (see `evaluation-context`) enables
   evaluation of parameter references / expressions in `arguments`,
   `valueFrom` and `position`; JavaScript is used when the tool declares
   InlineJavascriptRequirement. The 1-arity form emits expressions literally."
  ([tool] (build-command-line tool nil))
  ([tool context]
   (let [env {:context context
              :js? (inline-javascript? tool)
              :defs (types/schema-defs tool)}
         bindings (command-line-bindings tool env)
         command-line
         (if (shell-command? tool)
           ["/bin/sh" "-c"
            (str/join " " (mapcat (fn [b]
                                    (let [toks (generate-arg env b)]
                                      (if (get b :shellQuote true)
                                        (map shell-quote toks)
                                        toks)))
                                  bindings))]
           (vec (mapcat #(generate-arg env %) bindings)))]
     (assoc tool :commandLine command-line))))

(defn- as-path
  "A File/Directory value's :path, or the value itself if already a path string."
  [v]
  (if (map? v) (:path v) v))

(defn- tool-label
  "A short human label for a tool's command-level log events, from its
   `baseCommand` (e.g. \"blastn\", \"makeblastdb\", \"python3\"), falling back to
   its class."
  [tool]
  (let [bc (:baseCommand tool)]
    (cond
      (string? bc)     bc
      (sequential? bc) (str (first bc))
      :else            (or (some-> (:class tool) name) "tool"))))

(defn- success-exit?
  "Whether `exit` counts as success for `tool`: any code in `successCodes` if
   declared, otherwise exit 0 (the CWL default)."
  [tool exit]
  (let [codes (:successCodes tool)]
    (if (seq codes)
      (contains? (set codes) exit)
      (= 0 exit))))

(defn- check-result!
  "Inspect a `clojure.java.shell/sh` result: on a non-success exit, log a
   `tool-failed!` event and throw; otherwise surface any captured stderr as a
   debug `tool-stderr!` event. Returns `result` on success."
  [tool label result]
  (let [exit (:exit result)]
    (if (and (integer? exit) (not (success-exit? tool exit)))
      (do (log/tool-failed! {:step label :exit exit :stderr (:err result)})
          (throw (ex-info (str label " failed (exit " exit ")")
                          {:exit exit :stderr (:err result) :tool label})))
      (do (when (seq (:err result))
            (log/tool-stderr! {:step label :stderr (:err result)}))
          result))))

(defn execute
  "Run the tool's `:commandLine`. With a `context`, `stdin`/`stdout`/`stderr`
   are evaluated as expressions; the process runs in `runtime.outdir` (when
   present) with stdin redirected from the named file, and captured stdout/stderr
   written to the named files under outdir. The result is stored under
   `:executionResult`."
  ([tool] (execute tool nil))
  ([tool context]
   (let [js? (inline-javascript? tool)
         cmd (:commandLine tool)
         outdir (get-in context [:runtime :outdir])
         ev (fn [v] (when v (expr/evaluate v context {:js? js?})))
         stdin (some-> (ev (:stdin tool)) as-path)
         stdout-name (ev (:stdout tool))
         stderr-name (ev (:stderr tool))
         ;; CWL: HOME is the output dir and TMPDIR the temp dir; then the
         ;; EnvVarRequirement vars. shell/sh's :env REPLACES the environment, so
         ;; merge over the inherited parent environment.
         env (merge (cwl-env (:runtime context)) (env-vars tool context js?))
         sh-args (cond-> (vec cmd)
                   stdin     (conj :in (io/file stdin))
                   (seq env) (conj :env (merge (into {} (System/getenv)) env))
                   outdir    (conj :dir outdir))
         label (tool-label tool)
         _ (log/command! {:step label :argv cmd})
         result (check-result! tool label (apply shell/sh sh-args))]
     (when (and stdout-name outdir)
       (spit (io/file outdir stdout-name) (:out result)))
     (when (and stderr-name outdir)
       (spit (io/file outdir stderr-name) (:err result)))
     (assoc tool :executionResult result))))

;;; ---------------------------------------------------------------------------
;;; Output collection (a port of cwltool's collect_output_ports /
;;; collect_output)
;;; ---------------------------------------------------------------------------

(defn glob-pattern-to-regex
  "Convert a simple glob pattern to a regex pattern."
  [pattern]
  (-> pattern
      (str/replace "." "\\.")
      (str/replace "*" ".*")
      (str/replace "?" ".")
      re-pattern))

(defn- glob-meta? [s] (boolean (re-find #"[*?\[]" s)))

(defn- glob-matcher [pat]
  (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" pat)))

(defn glob-paths
  "Paths (absolute strings) under `dir` matching the glob `pattern`, sorted.
   Like Python's glob: `*`/`?`/`[...]` match within one path component,
   wildcards do not match a leading dot, and a pattern without wildcards
   matches the named file or directory if it exists. `.` is `dir` itself."
  [dir pattern]
  (let [root (io/file dir)]
    (cond
      (or (= "." pattern) (= "./" pattern) (= "" pattern))
      [(.getPath root)]

      (not (glob-meta? pattern))
      (let [f (io/file root pattern)]
        (if (.exists f) [(str (.normalize (.toPath f)))] []))

      :else
      (let [parts (remove #(or (= "" %) (= "." %)) (str/split pattern #"/"))]
        (->> (reduce (fn [paths part]
                       (if (glob-meta? part)
                         (let [m (glob-matcher part)
                               hidden-ok? (str/starts-with? part ".")]
                           (for [^java.io.File p paths
                                 :when (.isDirectory p)
                                 ^java.io.File c (sort-by #(.getName ^java.io.File %) (.listFiles p))
                                 :when (and (or hidden-ok? (not (str/starts-with? (.getName c) ".")))
                                            (.matches m (.toPath (io/file (.getName c)))))]
                             c))
                         (for [^java.io.File p paths
                               :let [c (io/file p part)]
                               :when (.exists c)]
                           c)))
                     [root]
                     parts)
             (map #(.getPath ^java.io.File %))
             sort
             vec)))))

(defn glob-files
  "Find files (not directories) matching a glob pattern in the given directory."
  [directory pattern]
  (filter #(.isFile (io/file %)) (glob-paths directory pattern)))

(defn- load-listing-mode
  "The effective loadListing for a Directory output: the outputBinding's, else
   the tool's LoadListingRequirement, else no_listing."
  [tool binding]
  (or (some-> (:loadListing binding) name)
      (some-> (requirement tool "LoadListingRequirement") :loadListing name)
      "no_listing"))

(defn- fs-object
  "A CWL File/Directory object for an existing path on disk, with location,
   basename/nameroot/nameext and (for Files) size and checksum."
  [path]
  (let [f (io/file path)
        bn (.getName f)
        i (.lastIndexOf bn ".")
        [nr ne] (if (pos? i) [(subs bn 0 i) (subs bn i)] [bn ""])]
    (if (.isDirectory f)
      {:class "Directory" :location (stg/path->location path) :path path :basename bn}
      {:class "File" :location (stg/path->location path) :path path :basename bn
       :nameroot nr :nameext ne
       :size (.length f) :checksum (stg/sha1-checksum path)})))

(defn- listing
  "Directory listing entries (File/Directory objects) for `path`; `deep?`
   recurses into subdirectories."
  [path deep?]
  (->> (.listFiles (io/file path))
       (sort-by #(.getName ^java.io.File %))
       (mapv (fn [^java.io.File c]
               (let [o (fs-object (.getPath c))]
                 (if (and deep? (.isDirectory c))
                   (assoc o :listing (listing (.getPath c) true))
                   o))))))

(defn- substitute-suffix
  "Apply a secondaryFiles suffix pattern to a basename: each leading `^`
   removes one extension before the remainder is appended."
  [value pattern]
  (if (str/starts-with? pattern "^")
    (let [i (.lastIndexOf ^String value ".")]
      (if (neg? i)
        (str value (str/replace pattern #"^\^+" ""))
        (recur (subs value 0 i) (subs pattern 1))))
    (str value pattern)))

(defn- secondary-files-for
  "Collect the secondaryFiles of an output `primary` File per `patterns`."
  [primary patterns context js?]
  (let [path (:path primary)
        prefix (subs path 0 (inc (.lastIndexOf ^String path "/")))]
    (reduce
     (fn [acc sf]
       (let [sf (if (map? sf) sf {:pattern sf})
             pattern (:pattern sf)
             [pattern optional?] (if (and (string? pattern) (str/ends-with? pattern "?")
                                          (not (expr/contains-expression? pattern)))
                                   [(subs pattern 0 (dec (count pattern))) true]
                                   [pattern false])
             required (let [r (:required sf)]
                        (cond
                          (string? r) (eval-when-context r (when context (assoc context :self primary)) js?)
                          (some? r)   r
                          :else       false))
             required (and required (not optional?))
             items (if (expr/contains-expression? pattern)
                     (eval-when-context pattern (when context (assoc context :self primary)) js?)
                     (substitute-suffix (:basename primary) pattern))]
         (reduce (fn [acc item]
                   (cond
                     (or (nil? item) (= "" item)) acc
                     :else
                     (let [p (if (string? item)
                               (str prefix item)
                               (or (:path item) (stg/location->path (:location item))))
                           p (if (.isAbsolute (io/file p)) p (str prefix p))
                           f (io/file p)]
                       (cond
                         (.exists f) (conj acc (cond-> (fs-object p)
                                                 (and (map? item) (:basename item))
                                                 (assoc :basename (:basename item))))
                         required (throw (ex-info (str "Missing required secondary file '" p "'")
                                                  {:path p}))
                         :else acc))))
                 acc
                 (if (sequential? items) items [items]))))
     []
     (if (sequential? patterns) patterns [patterns]))))

(defn- falsy?
  "Python truthiness, as cwltool uses it for output results."
  [v]
  (or (nil? v) (false? v) (and (number? v) (zero? v)) (= "" v)
      (and (coll? v) (empty? v))))

(declare collect-output)

(defn- glob-strings
  "Evaluate an outputBinding :glob into a seq of pattern strings."
  [glob context js?]
  (->> (if (sequential? glob) glob [glob])
       (map #(eval-when-context % context js?))
       (mapcat #(if (sequential? %) % [%]))
       (remove falsy?)
       (map (fn [g]
              (when-not (string? g)
                (throw (ex-info (str "Resolved glob patterns must be strings, not " (pr-str g))
                                {:glob glob})))
              g))))

(defn- collect-output
  "Collect one output parameter `schema` from `outdir`."
  [tool schema outdir context js?]
  (let [defs (types/schema-defs tool)
        t (types/resolve-type (:type schema) defs)
        binding (:outputBinding schema)
        result
        (when binding
          (let [runtime-outdir (get-in context [:runtime :outdir])
                patterns (when (contains? binding :glob)
                           (map (fn [g]
                                  (cond
                                    (and runtime-outdir (str/starts-with? g (str runtime-outdir "/")))
                                    (subs g (inc (count runtime-outdir)))
                                    (= g runtime-outdir) "."
                                    (str/starts-with? g "/")
                                    (throw (ex-info "glob patterns must not start with '/'" {:glob g}))
                                    :else g))
                                (glob-strings (:glob binding) context js?)))
                ll (load-listing-mode tool binding)
                r (->> patterns
                       (mapcat #(glob-paths outdir %))
                       (mapv (fn [p]
                               (let [o (fs-object p)]
                                 (cond
                                   (= "Directory" (:class o))
                                   (if (not= "no_listing" ll)
                                     (assoc o :listing (listing p (= "deep_listing" ll)))
                                     o)

                                   (:loadContents binding)
                                   (assoc o :contents (stg/load-contents p))

                                   :else o)))))
                members (types/union-members t)
                optional? (types/optional? t)
                single? (types/file-like? t)
                result (if (contains? binding :outputEval)
                         (eval-when-context (:outputEval binding)
                                            (when context (assoc context :self r))
                                            js?)
                         r)
                result (if single?
                         (cond
                           (and (falsy? result) (not optional?))
                           (throw (ex-info (str "Did not find output file with glob pattern: "
                                                (pr-str (vec patterns)))
                                           {:glob (vec patterns)}))
                           (falsy? result) result
                           (sequential? result)
                           (if (> (count result) 1)
                             (throw (ex-info "Multiple matches for output item that is a single file."
                                             {:matches result}))
                             (first result))
                           :else result)
                         result)
                decorate (fn [primary]
                           (if (map? primary)
                             (cond-> primary
                               (:secondaryFiles schema)
                               (assoc :secondaryFiles
                                      (secondary-files-for primary (:secondaryFiles schema) context js?))
                               (:format schema)
                               (assoc :format (eval-when-context
                                               (:format schema)
                                               (when context (assoc context :self primary))
                                               js?)))
                             primary))
                result (cond
                         (not (or (:secondaryFiles schema) (:format schema))) result
                         (sequential? result) (mapv decorate result)
                         :else (decorate result))]
            (if (and (falsy? result) optional?)
              (if (or (= 0 result) (= "" result)) result nil)
              result)))]
    (if (and (falsy? result)
             (= "record" (types/kind t defs))
             (seq (types/record-fields t defs)))
      (into {}
            (for [f (types/record-fields t defs)]
              [(keyword (:name f)) (collect-output tool f outdir context js?)]))
      result)))

(defn- revmap-file
  "Make a File/Directory from cwl.output.json point at the host: resolve a
   relative `location`/`path` against `outdir` and translate a container path
   (under `container-outdir`) back to the host outdir."
  [outdir container-outdir obj]
  (let [p (or (:path obj) (stg/location->path (:location obj)))
        p (cond
            (nil? p) nil
            (and container-outdir (or (= p container-outdir)
                                      (str/starts-with? p (str container-outdir "/"))))
            (str outdir (subs p (count container-outdir)))
            (.isAbsolute (io/file p)) p
            :else (str (io/file outdir p)))]
    (cond-> obj
      p (assoc :path p :location (stg/path->location p))
      (:secondaryFiles obj) (update :secondaryFiles
                                    #(mapv (partial revmap-file outdir container-outdir) %))
      (:listing obj) (update :listing #(mapv (partial revmap-file outdir container-outdir) %)))))

(defn- walk-fs-objects
  "Apply `f` to every File/Directory object in an output value."
  [f v]
  (cond
    (and (map? v) (#{"File" "Directory"} (some-> (:class v) name))) (f v)
    (map? v)        (into {} (map (fn [[k x]] [k (walk-fs-objects f x)]) v))
    (sequential? v) (mapv #(walk-fs-objects f %) v)
    :else           v))

(defn- read-cwl-output-json
  "The output object from a tool-written `cwl.output.json` in `outdir`, with
   File/Directory paths made absolute and their metadata populated."
  [f outdir context]
  (let [data (json/read-str (slurp f) :key-fn keyword)
        container-outdir (:container-outdir context)]
    (walk-fs-objects
     (fn [o]
       (let [o (revmap-file outdir container-outdir o)]
         (if (and (:path o) (.exists (io/file (:path o))))
           (merge o (dissoc (fs-object (:path o)) :basename) (select-keys o [:basename]))
           o)))
     data)))

(defn bind-outputs
  "Collect the tool's outputs into `:boundOutputs`. If the tool wrote
   `cwl.output.json` in its output directory, that is the output object.
   Otherwise each output is collected from its `outputBinding`: `glob`
   patterns (expressions allowed) are matched in `runtime.outdir` (or the
   current directory without a context) into File/Directory objects carrying
   location, basename, nameroot/nameext, size and checksum; `loadContents`,
   `loadListing`, `outputEval` (with `runtime.exitCode` available),
   `secondaryFiles` and `format` are applied, single File/Directory outputs
   are unwrapped, and record-typed outputs are collected field by field."
  ([tool] (bind-outputs tool nil))
  ([tool context]
   (let [outputs (:outputs tool)
         js? (inline-javascript? tool)
         working-dir (or (get-in context [:runtime :outdir])
                         (System/getProperty "user.dir"))
         exit (get-in tool [:executionResult :exit])
         context (cond-> context
                   (and context (some? exit)) (assoc-in [:runtime :exitCode] exit))
         custom (io/file working-dir "cwl.output.json")]
     (cond
       (and context (.isFile custom))
       (assoc tool :boundOutputs (read-cwl-output-json custom working-dir context))

       outputs
       (assoc tool :boundOutputs
              (into {}
                    (for [[output-key output-spec] outputs]
                      [output-key (collect-output tool output-spec working-dir context js?)])))

       :else tool))))
;;; ---------------------------------------------------------------------------
;;; Input secondaryFiles discovery
;;; ---------------------------------------------------------------------------

(defn- discover-file-secondaries
  "Add the secondaryFiles of input File `f` per `patterns` (unless it already
   lists some): suffix/caret patterns or expressions (with `self` = f),
   resolved next to the primary. A missing required (the default for inputs)
   secondary file is an error. Without `discover?` (a nested process in a
   workflow, as in cwltool) files are not looked for on disk: a File without
   a secondaryFiles listing is missing all of them."
  [f patterns context js? discover?]
  (if (contains? f :secondaryFiles)
    f
    (let [path (:path f)
          dir (when path (.getParent (io/file path)))
          found
          (vec
           (for [sf (if (sequential? patterns) patterns [patterns])
                 :let [sf (if (map? sf) sf {:pattern sf})
                       pattern (:pattern sf)
                       [pattern optional?] (if (and (string? pattern) (str/ends-with? pattern "?")
                                                    (not (expr/contains-expression? pattern)))
                                             [(subs pattern 0 (dec (count pattern))) true]
                                             [pattern false])
                       required (let [r (:required sf)]
                                  (cond
                                    (string? r) (eval-when-context r (when context (assoc context :self f)) js?)
                                    (some? r)   r
                                    :else       (not optional?)))
                       items (if (expr/contains-expression? pattern)
                               (eval-when-context pattern (when context (assoc context :self f)) js?)
                               (substitute-suffix (:basename f) pattern))]
                 item (if (sequential? items) items [items])
                 :when (not (or (nil? item) (= "" item)))
                 :let [obj (if (map? item)
                             (stg/resolve-file dir item)
                             (stg/resolve-file dir {:class (if (.isDirectory (io/file dir item)) "Directory" "File")
                                                    :path item}))
                       exists? (and discover? (.exists (io/file (:path obj))))]
                 :when (or exists?
                           (when required
                             (throw (ex-info (str "Missing required secondary file '" (:path obj)
                                                  "' for " (:path f))
                                             {:primary (:path f) :secondary (:path obj)}))))]
             obj))]
      (assoc f :secondaryFiles found))))

(defn- discover-secondaries
  "Walk `value` against `schema` (a parameter or record field: `:type`, maybe
   `:secondaryFiles`), discovering secondaryFiles of every File that the
   schema asks for."
  [schema value defs context js? discover?]
  (let [t (types/resolve-type (:type schema) defs)
        t (if (sequential? t) (or (types/select-member t value defs) t) t)
        sf (:secondaryFiles schema)]
    (cond
      (nil? value) value

      (and (map? value) (= "File" (some-> (:class value) name)))
      (if sf (discover-file-secondaries value sf context js? discover?) value)

      (sequential? value)
      (let [items (types/array-items t defs)]
        (mapv #(discover-secondaries (cond-> {:type items} sf (assoc :secondaryFiles sf))
                                     % defs context js? discover?)
              value))

      (and (map? value) (= "record" (types/kind t defs)))
      (reduce (fn [v f]
                (let [k (keyword (:name f))]
                  (if (contains? v k)
                    (update v k #(discover-secondaries f % defs context js? discover?))
                    v)))
              value
              (types/record-fields t defs))

      :else value)))

(defn param-secondary-files
  "Discover the secondaryFiles of the Files in `value` of parameter `spec` of
   `process` (used for a top-level workflow's inputs)."
  [process spec value]
  (discover-secondaries spec value (types/schema-defs process) {:inputs {} :runtime {}}
                        (inline-javascript? process) true))

(defn add-input-secondary-files
  "Discover the secondaryFiles of the tool's File inputs (including Files in
   arrays and records) as declared by the input parameters' `secondaryFiles`.
   `discover?` false (a workflow step) only checks for required ones."
  [tool context discover?]
  (let [defs (types/schema-defs tool)
        js? (inline-javascript? tool)]
    (update tool :inputs
            (fn [inputs]
              (into (empty inputs)
                    (map (fn [[k input]]
                           [k (update input :value #(discover-secondaries input % defs context js? discover?))])
                         inputs))))))

;;; ---------------------------------------------------------------------------
;;; Input Directory listings (loadListing)
;;; ---------------------------------------------------------------------------

(defn- listing-entries
  "Listing (File/Directory objects) of the directory at `path`; `deep?`
   recurses."
  [path deep?]
  (->> (.listFiles (io/file path))
       (sort-by #(.getName ^java.io.File %))
       (mapv (fn [^java.io.File c]
               (let [o (stg/resolve-file "/" {:class (if (.isDirectory c) "Directory" "File")
                                              :path (.getPath c)})]
                 (if (and deep? (.isDirectory c))
                   (assoc o :listing (listing-entries (.getPath c) true))
                   o))))))

(defn- default-load-listing
  "The process-wide loadListing: LoadListingRequirement, else deep_listing
   for CWL v1.0 documents (as cwltool upgrades them), else no_listing."
  [tool]
  (or (some-> (requirement tool "LoadListingRequirement") :loadListing name)
      (when (= "v1.0" (some-> (:cwlVersion tool) name)) "deep_listing")
      "no_listing"))

(defn- with-listings
  "Add listings to the Directories in `value` per `mode` (a parameter's
   `loadListing` overrides it)."
  [value mode]
  (cond
    (and (map? value) (= "Directory" (some-> (:class value) name)))
    (if (or (= "no_listing" mode) (contains? value :listing) (nil? (:path value))
            (not (.isDirectory (io/file (:path value)))))
      value
      (assoc value :listing (listing-entries (:path value) (= "deep_listing" mode))))
    (sequential? value) (mapv #(with-listings % mode) value)
    (and (map? value) (not (= "File" (some-> (:class value) name))))
    (into (empty value) (map (fn [[k v]] [k (with-listings v mode)]) value))
    :else value))

(defn load-input-listings
  "Populate `listing` on the tool's Directory inputs per loadListing (the
   input parameter's, else the process default; see `default-load-listing`)."
  [tool]
  (let [default (default-load-listing tool)]
    (update tool :inputs
            (fn [inputs]
              (into (empty inputs)
                    (map (fn [[k input]]
                           [k (update input :value with-listings
                                      (or (some-> (:loadListing input) name) default))])
                         inputs))))))

(defn- run-docker
  "Run a dockerized tool: mount inputs read-only and outdir/tmpdir read-write,
   remap input paths to their container locations, build the command line with a
   container-relative runtime, and wrap it in `docker run`. stdout/stderr are
   captured and written to the host outdir (which is the mounted container
   outdir), so `bind-outputs` collects results from the host side."
  [tool req runtime {:keys [match-user? docker-user] :or {match-user? true} :as opts}]
  (let [js? (inline-javascript? tool)
        host-outdir (:outdir runtime)
        c-outdir (docker/container-outdir req)
        c-tmpdir docker/default-container-tmpdir
        {:keys [mounts path-map]} (docker/plan-mounts tool host-outdir (:tmpdir runtime)
                                                      c-outdir c-tmpdir)
        host-context (evaluation-context tool runtime)
        c-tool (docker/remap-tool-paths tool path-map)
        c-context (evaluation-context c-tool (assoc runtime :outdir c-outdir :tmpdir c-tmpdir))
        ;; stdin is piped into `docker run` from the host, so keep the host path
        stdin (some-> (when (:stdin tool) (expr/evaluate (:stdin tool) host-context {:js? js?}))
                      as-path)
        stdout-name (when (:stdout tool) (expr/evaluate (:stdout tool) c-context {:js? js?}))
        stderr-name (when (:stderr tool) (expr/evaluate (:stderr tool) c-context {:js? js?}))
        user (or docker-user (when match-user? (docker/current-user)))
        network (docker/network-arg tool c-context js?)
        image (docker/ensure-image! req)
        ;; InitialWorkDirRequirement stages onto the HOST outdir, so File/input
        ;; sources must resolve to host paths; runtime.* references, however, are
        ;; consumed inside the container, so use the container runtime there.
        iwdr-context (assoc host-context :runtime (:runtime c-context))]
    (stg/initial-work-dir! tool host-outdir iwdr-context js?)
    (let [built (build-command-line c-tool c-context)
          argv (docker/docker-run-argv image mounts c-outdir (:commandLine built)
                                       {:user user :network network
                                        :env (merge (cwl-env (:runtime c-context))
                                                    (env-vars tool c-context js?))})
          label (tool-label tool)
          _ (log/command! {:step label :argv argv})
          result (check-result! tool label
                                (apply shell/sh (cond-> argv stdin (conj :in (io/file stdin)))))]
      (when stdout-name (spit (io/file host-outdir stdout-name) (:out result)))
      (when stderr-name (spit (io/file host-outdir stderr-name) (:err result)))
      (-> built
          (assoc :commandLine argv :executionResult result)
          (bind-outputs (assoc host-context :container-outdir c-outdir))))))

(defn- expand-stdin-input
  "Expand the CWL `stdin` input type shorthand: an input declared `type: stdin`
   becomes a `File` input and the tool reads it as standard input
   (`stdin: $(inputs.<id>.path)`)."
  [tool]
  (reduce
   (fn [tool [in-id spec]]
     (let [t (let [t (:type spec)] (cond (keyword? t) (name t) (string? t) (types/fragment t)))]
       (if (= "stdin" t)
         (-> tool
             (assoc-in [:inputs in-id :type] "File")
             (assoc :stdin (str "$(inputs." (name in-id) ".path)")))
         tool)))
   tool
   (:inputs tool)))

(defn expand-std-stream-outputs
  "Expand the CWL `stdout`/`stderr` output type shorthands (and the `stdin`
   input shorthand, see `expand-stdin-input`). An output declared
   `type: stdout` (or `stderr`) is collected from the tool's captured
   stdout/stderr as a File; if the tool has no `:stdout`/`:stderr` filename, one
   is generated. Rewrites such outputs to `type: File`, adding the stream glob
   while preserving the output's other fields (`:format`, `:secondaryFiles`,
   `:doc`, ...) and any existing `:outputBinding` options (`:loadContents`,
   `:outputEval`), and sets the stream filename on the tool."
  [tool]
  (reduce
   (fn [tool [out-id spec]]
     (let [t (let [t (:type spec)] (cond (keyword? t) (name t) (string? t) (types/fragment t)))]
       (if (#{"stdout" "stderr"} t)
         (let [stream (keyword t)
               fname  (or (get tool stream) (str (name out-id) "." t))]
           (-> tool
               (assoc stream fname)
               (update-in [:outputs out-id]
                          (fn [s]
                            (-> s
                                (assoc :type "File")
                                ;; keep existing outputBinding keys; supply the
                                ;; glob only if the user didn't set one.
                                (update :outputBinding #(merge {:glob fname} %)))))))
         tool)))
   (expand-stdin-input tool)
   (:outputs tool)))

(defn run
  "End-to-end convenience: apply defaults and `provided-inputs`, resolve input
   File paths, build the `runtime` object and evaluation context, stage inputs,
   then build the command line, execute, and bind outputs. Tools declaring a
   `DockerRequirement` run inside a container (see `run-docker`).

   `opts` are passed to `fleur.runtime/make-runtime` (e.g. `{:outdir \"...\"}`)
   plus staging controls:
   - `:basedir`       document base directory, for resolving relative `File`
                      `default:` values (default: the current working directory)
   - `:job-basedir`   base directory for resolving relative paths in
                      `provided-inputs` (job values); defaults to `:basedir`.
                      cwltool resolves job paths relative to the job file, so the
                      CLI sets this to the job file's directory.
   - `:stage-inputs?` copy every input File/Directory into `runtime.outdir`
                      before running (default: false; paths stay absolute).
                      Ignored for dockerized tools, which mount inputs instead.
   - `:match-user?`   for dockerized tools, run the container as the invoking
                      user so outputs are owned by the caller (default: true).
   - `:docker-user`   explicit `docker run --user` value (overrides
                      `:match-user?`), e.g. \"0:0\" to run as root."
  ([tool provided-inputs] (run tool provided-inputs {}))
  ([tool provided-inputs {:keys [basedir job-basedir stage-inputs?] :as opts}]
   (let [doc-basedir (or basedir (System/getProperty "user.dir"))
         job-basedir (or job-basedir doc-basedir)
         ;; Job values resolve against the job base; declared `default:` values
         ;; against the document base (they may differ under the CLI).
         provided (stg/resolve-provided provided-inputs job-basedir)
         tool (-> tool
                  expand-std-stream-outputs
                  assoc-inputs-with-default-values
                  (stg/resolve-inputs doc-basedir)
                  (assoc-inputs-with-values provided)
                  stg/load-contents-inputs)
         runtime (rt/make-runtime tool opts)
         tool (add-input-secondary-files tool (evaluation-context tool runtime)
                                         (not (:fleur/nested? opts)))
         tool (load-input-listings tool)
         req (docker/docker-requirement tool)]
     (if req
       (run-docker tool req runtime opts)
       (let [tool (cond-> tool
                    stage-inputs? (stg/stage-inputs! (:outdir runtime)))
             js? (inline-javascript? tool)
             ;; InitialWorkDir entries staged from inputs: inputs now refer to
             ;; the staged copies (as in cwltool)
             staged (stg/initial-work-dir! tool (:outdir runtime)
                                           (evaluation-context tool runtime) js?)
             tool (update tool :inputs stg/remap-paths staged)
             context (evaluation-context tool runtime)]
         (-> tool
             (build-command-line context)
             (execute context)
             (bind-outputs context)))))))


