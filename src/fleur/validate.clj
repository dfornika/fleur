(ns fleur.validate
  "Validation of CWL parameter values and documents, with readable errors.

   - `check-value`: why a value does not match a CWL type (nil when it does),
     naming the parameter path, the expected type and the actual value.
   - `validate-inputs!`: the bound input object of a process (after defaults
     and job values are applied) against the declared input types, plus
     File `format` checks (also inside records and arrays). Runs before
     anything is executed, so a bad job fails with a clear message instead of
     a confusing tool error.
   - `validate-outputs!`: a process's bound outputs against the declared
     output types (e.g. a glob for `File[]` that matched a directory).
   - `validate-requirements!`: requirement values the schema constrains
     (`ToolTimeLimit.timelimit` must be non-negative).
   - `check-versions!`: reject CWL v1.2 features in documents that declare an
     older `cwlVersion` (cwltool validates each document against the schema of
     its declared version), recursing into `run:` references.

   Validation failures are `ex-info`s with `{:fleur/error :validation}` in
   their data."
  (:require [clj-yaml.core :as yaml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.expression :as expr]
            [fleur.types :as types]))

(defn- fail! [msg data]
  (throw (ex-info msg (assoc data :fleur/error :validation))))

;;; ---------------------------------------------------------------------------
;;; Describing types and values
;;; ---------------------------------------------------------------------------

(defn- unwrap
  "Strip `{:type T}` wrappers whose T is itself a complete type (a union, a
   primitive name or a named reference), leaving array/record/enum schemas."
  [t defs]
  (let [t (types/resolve-type t defs)]
    (if (and (map? t) (contains? t :type)
             (not (#{"array" "record" "enum"} (let [k (:type t)]
                                                (when (or (string? k) (keyword? k)) (name k))))))
      (recur (:type t) defs)
      t)))

(defn describe-type
  "A compact human-readable rendering of a CWL type: `File`, `int[]`,
   `string?`, `record{a: int, b: File}`, `enum{x|y}`, `int | string`."
  ([t] (describe-type t nil))
  ([t defs]
   (let [t (unwrap t defs)]
     (cond
       (string? t) (types/shortname t)
       (sequential? t)
       (let [nn (types/non-null-members t)]
         (cond
           (and (= 1 (count nn)) (< (count nn) (count t))) (str (describe-type (first nn) defs) "?")
           (< (count nn) (count t)) (str (str/join " | " (map #(describe-type % defs) nn)) " | null")
           :else (str/join " | " (map #(describe-type % defs) nn))))
       (map? t)
       (case (types/kind t defs)
         "array"  (let [s (describe-type (types/array-items t defs) defs)]
                    (str (if (str/includes? s " ") (str "(" s ")") s) "[]"))
         "record" (str "record{"
                       (str/join ", " (map #(str (:name %) ": " (describe-type (:type %) defs))
                                           (types/record-fields t defs)))
                       "}")
         "enum"   (str "enum{" (str/join "|" (types/enum-symbols t defs)) "}")
         (pr-str t))
       :else (pr-str t)))))

(defn describe-value
  "A short rendering of a value for error messages."
  [v]
  (let [s (cond
            (nil? v) "null"
            (and (map? v) (#{"File" "Directory"} (some-> (:class v) name)))
            (str (name (:class v)) " " (or (:path v) (:location v) (:basename v) "(literal)"))
            :else (pr-str v))]
    (if (> (count s) 200) (str (subs s 0 197) "...") s)))

;;; ---------------------------------------------------------------------------
;;; Value checking
;;; ---------------------------------------------------------------------------

(defn check-value
  "Why `v` does not match CWL type `t` (named types resolved through `defs`,
   from `fleur.types/schema-defs`), as a message naming `path`; nil when it
   matches. Lenient where CWL allows coercion (an int for a long/float/double).
   Unresolvable named types accept anything."
  ([t v] (check-value t v nil "value"))
  ([t v defs path]
   (let [t (unwrap t defs)
         mismatch #(str path ": expected " (describe-type t defs) ", got " (describe-value v))]
     (case (types/kind t defs)
       "union"
       (let [members (vec t)]
         (when-not (some #(nil? (check-value % v defs path)) members)
           ;; one non-null member: report the more precise nested reason
           (let [nn (types/non-null-members members)]
             (if (and (= 1 (count nn)) (some? v))
               (check-value (first nn) v defs path)
               (mismatch)))))

       "array"
       (if (sequential? v)
         (let [items (types/array-items t defs)]
           (first (keep-indexed (fn [i x] (check-value items x defs (str path "[" i "]"))) v)))
         (mismatch))

       "record"
       (if (and (map? v) (nil? (:class v)))
         (first (keep (fn [f]
                        (let [k (:name f)
                              fv (get v (keyword k) (get v k))]
                          (check-value (:type f) fv defs (str path "." k))))
                      (types/record-fields t defs)))
         (mismatch))

       "Any"
       (when (nil? v) (str path ": expected a value of type Any (not null), got null"))

       (when-not (types/matches? t v defs) (mismatch))))))

;;; ---------------------------------------------------------------------------
;;; File formats
;;; ---------------------------------------------------------------------------

(defn- format-list [fmt context js?]
  (let [f (if (and context (string? fmt) (expr/needs-parsing? fmt))
            (expr/evaluate fmt context {:js? js?})
            fmt)]
    (cond (nil? f) nil (sequential? f) (vec f) :else [f])))

(defn check-formats
  "Why the File `format`s in `v` (bound to type `t` with parameter-level
   `format` `fmt`) are not among the allowed formats; nil when they are.
   `format` applies to a File and to the Files of an array; record fields
   carry their own. A File without a `format`, or one whose format differs
   when the document loads ontologies (`ontology?`: formats may then be
   subclasses/equivalents that we do not reason about), is accepted."
  [t v fmt defs path {:keys [context js? ontology?] :as opts}]
  (let [t (unwrap t defs)
        allowed (format-list fmt context js?)]
    (cond
      (nil? v) nil

      (and (map? v) (= "File" (some-> (:class v) name)))
      (when (and (seq allowed) (:format v) (not ontology?)
                 (not (some #(= (str (:format v)) (str %)) allowed)))
        (str path ": expected a File with format "
             (if (= 1 (count allowed)) (first allowed) (str "one of " (str/join ", " allowed)))
             ", got format " (:format v) " (" (describe-value v) ")"))

      (sequential? v)
      (let [items (when (= "array" (types/kind t defs)) (types/array-items t defs))
            items (or items (first (filter #(= "array" (types/kind % defs))
                                           (when (sequential? t) t))))
            items (if (and (map? items) (= "array" (types/kind items defs)))
                    (types/array-items items defs)
                    items)]
        (first (keep-indexed (fn [i x] (check-formats (or items "Any") x fmt defs
                                                      (str path "[" i "]") opts))
                             v)))

      (and (map? v) (nil? (:class v)))
      (let [rec (if (= "record" (types/kind t defs))
                  t
                  (first (filter #(= "record" (types/kind % defs)) (when (sequential? t) t))))]
        (when rec
          (first (keep (fn [f]
                         (let [k (:name f)
                               fv (get v (keyword k) (get v k))]
                           (check-formats (:type f) fv (:format f) defs (str path "." k) opts)))
                       (types/record-fields rec defs)))))

      :else nil)))

;;; ---------------------------------------------------------------------------
;;; Inputs / outputs
;;; ---------------------------------------------------------------------------

(defn- process-label [tool]
  (let [id (some-> (:id tool) str)]
    (or (some-> (:label tool) str)
        (when (and id (not (str/starts-with? id "_:"))) (types/shortname id))
        (some-> (:class tool) name)
        "process")))

(defn normalize-inputs
  "`tool` with each input's bound `:value` normalized as cwltool's input
   validation does: absent optional record fields become null
   (`fleur.types/fill-record-nulls`)."
  [tool]
  (let [defs (types/schema-defs tool)]
    (update tool :inputs
            (fn [inputs]
              (into (empty inputs)
                    (map (fn [[k input]]
                           [k (if (and (:type input) (some? (:value input)))
                                (update input :value #(types/fill-record-nulls (:type input) % defs))
                                input)]))
                    inputs)))))

(defn validate-inputs!
  "Check every declared input's bound `:value` (defaults and job values
   applied) against its type and `format`; throw a validation error naming
   the process, the parameter, the expected type and the actual value.
   `opts`: `:context` (an evaluation context, for `format` expressions) and
   `:js?`. Returns `tool`."
  ([tool] (validate-inputs! tool nil))
  ([tool {:keys [context js?]}]
   (let [defs (types/schema-defs tool)
         fopts {:context context :js? js? :ontology? (boolean (:fleur/schemas tool))}]
     (doseq [[k input] (:inputs tool)
             :let [v (:value input)
                   t (:type input)
                   path (str "input " (name k))]
             :when (some? t)]
       (when-let [err (or (check-value t v defs path)
                          (check-formats t v (:format input) defs path fopts))]
         (fail! (str "Invalid job for " (process-label tool) ": " err)
                {:input (name k) :type t :value v})))
     tool)))

(defn validate-outputs!
  "Check `outputs` (output id -> value) against the declared output types of
   `tool`; throw a validation error naming the output, expected type and
   actual value. Returns `outputs`."
  [tool outputs]
  (let [defs (types/schema-defs tool)
        specs (let [o (:outputs tool)]
                (if (map? o)
                  o
                  (into {} (map (fn [s] [(keyword (types/shortname (:id s))) s]) o))))]
    (doseq [[k spec] specs
            :let [t (:type spec)]
            :when (some? t)]
      (when-let [err (check-value t (get outputs k) defs (str "output " (name k)))]
        (fail! (str (process-label tool) " produced an invalid output: " err)
               {:output (name k) :type t :value (get outputs k)})))
    outputs))

(defn validate-requirements!
  "Check requirement values the CWL schema constrains: `ToolTimeLimit`'s
   `timelimit` must be a non-negative number (or an expression). Returns
   `tool`."
  [tool]
  (doseq [reqs [(:requirements tool) (:hints tool)]
          [cls req] (cond
                      (map? reqs) (map (fn [[k v]] [(name k) v]) reqs)
                      (sequential? reqs) (map (fn [r] [(some-> (:class r) name) r]) reqs)
                      :else nil)]
    (when (= "ToolTimeLimit" cls)
      (let [t (:timelimit req)]
        (when (and (number? t) (neg? t))
          (fail! (str "ToolTimeLimit.timelimit must be a non-negative number of seconds, got " t)
                 {:timelimit t})))))
  tool)

;;; ---------------------------------------------------------------------------
;;; cwlVersion features
;;; ---------------------------------------------------------------------------

(def ^:private version-order {"draft-2" 0 "draft-3" 1 "v1.0" 2 "v1.1" 3 "v1.2" 4})

(def ^:private requirement-since
  "The CWL version introducing each requirement class (newer than v1.0)."
  {"LoadListingRequirement" "v1.1"
   "ToolTimeLimit" "v1.1"
   "WorkReuse" "v1.1"
   "NetworkAccess" "v1.1"
   "InplaceUpdateRequirement" "v1.1"})

(defn- version< [a b]
  (< (get version-order a 4) (get version-order b 4)))

(defn- as-entries
  "Requirement entries `[class spec]` of a raw requirements list or map."
  [reqs]
  (cond
    (map? reqs) (map (fn [[k v]] [(name k) v]) reqs)
    (sequential? reqs) (keep (fn [r] (when (map? r) [(some-> (:class r) str) r])) reqs)
    :else nil))

(defn- params [ps]
  (cond (map? ps) (vals ps) (sequential? ps) ps :else nil))

(defn version-feature-errors
  "The v1.2-only (or v1.1-only) features used by the raw (YAML-parsed)
   process `doc` that its declared `version` does not allow, as messages.
   Checks: requirement classes newer than the version (in `requirements`;
   hints may carry unknown classes), non-integer `ResourceRequirement`
   values (v1.2), `SecondaryFileSchema` maps (v1.1), step `when`/`pickValue`
   (v1.2), workflow output `pickValue` (v1.2) and `class: Operation` (v1.2)."
  [doc version]
  (when (and (map? doc) (version< version "v1.2"))
    (let [cls (some-> (:class doc) str)
          sf-schema? (fn [sf] (some map? (if (sequential? sf) sf [sf])))
          errs (transient [])]
      (when (= "Operation" cls)
        (conj! errs "class Operation requires cwlVersion v1.2"))
      (doseq [[rc spec] (as-entries (:requirements doc))]
        (when-let [since (requirement-since rc)]
          (when (version< version since)
            (conj! errs (str rc " requires cwlVersion " since " or later"))))
        (when (= "ResourceRequirement" rc)
          (doseq [[k v] (when (map? spec) spec)
                  :when (and (number? v) (not (integer? v)))]
            (conj! errs (str "ResourceRequirement." (name k) " must be an integer before cwlVersion v1.2, got " v)))))
      (when (version< version "v1.1")
        (doseq [p (concat (params (:inputs doc)) (params (:outputs doc)))
                :when (and (map? p) (sf-schema? (:secondaryFiles p)))]
          (conj! errs "secondaryFiles with pattern/required (SecondaryFileSchema) requires cwlVersion v1.1 or later")))
      (doseq [s (params (:steps doc)) :when (map? s)]
        (when (contains? s :when)
          (conj! errs "conditional step execution (when) requires cwlVersion v1.2"))
        (doseq [i (params (:in s)) :when (and (map? i) (contains? i :pickValue))]
          (conj! errs "pickValue requires cwlVersion v1.2")))
      (doseq [o (params (:outputs doc)) :when (and (map? o) (contains? o :pickValue))]
        (conj! errs "pickValue requires cwlVersion v1.2"))
      (distinct (persistent! errs)))))

(defn- read-yaml [f]
  (yaml/parse-string (slurp f) :keywords true))

(defn check-versions!
  "Read the CWL document at `f` (raw YAML) and throw a validation error if it,
   or a process it references through `run:` (files or inline, recursively;
   an inline process inherits its parent's version), uses features its
   declared `cwlVersion` does not have. Documents without a version, or that
   cannot be read, are left to the loader. Returns nil."
  [f]
  (let [seen (atom #{})]
    (letfn [(check-file [path parent-version]
              (let [file (.getCanonicalFile (io/file path))]
                (when (and (.isFile file) (not (contains? @seen (.getPath file))))
                  (swap! seen conj (.getPath file))
                  (when-let [doc (try (read-yaml file) (catch Exception _ nil))]
                    (let [version (some-> (:cwlVersion doc) str)]
                      (if (map? doc)
                        (if (sequential? (:$graph doc))
                          (doseq [d (:$graph doc)] (check-doc d (or version parent-version) file))
                          (check-doc doc (or version parent-version) file))
                        nil))))))
            (check-doc [doc version file]
              (when (map? doc)
                (let [version (or (some-> (:cwlVersion doc) str) version)]
                  (when version
                    (when-let [errs (seq (version-feature-errors doc version))]
                      (fail! (str (.getName ^java.io.File file) " declares cwlVersion " version
                                  " but uses newer features: " (str/join "; " errs))
                             {:file (.getPath ^java.io.File file) :cwlVersion version :errors (vec errs)})))
                  (doseq [s (params (:steps doc)) :when (map? s)]
                    (let [run (:run s)]
                      (cond
                        (map? run) (check-doc run version file)
                        (and (string? run) (not (str/starts-with? run "#")))
                        (let [p (-> run (str/replace #"^file://" "") (str/split #"#" 2) first)]
                          (check-file (if (.isAbsolute (io/file p)) p (io/file (.getParentFile ^java.io.File file) p))
                                      version))))))))]
      (check-file f nil)
      nil)))
