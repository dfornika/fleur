(ns fleur.types
  "Helpers for working with CWL type definitions as they appear in a
   preprocessed document.

   A CWL type may be:
   - a primitive or special name: `\"null\"`, `\"boolean\"`, `\"int\"`, `\"long\"`,
     `\"float\"`, `\"double\"`, `\"string\"`, `\"File\"`, `\"Directory\"`, `\"Any\"`,
     `\"stdout\"`, `\"stderr\"` (as a string or a keyword),
   - an unexpanded type-DSL string (`\"int?\"`, `\"File[]\"`),
   - a reference to a named schema (`\"file:///...#MyRecord\"`, `\"#MyRecord\"`), resolved
     through `SchemaDefRequirement` types,
   - a schema map: `{:type \"array\" :items T}`, `{:type \"record\" :fields [...]}`,
     `{:type \"enum\" :symbols [...]}`,
   - a union: a vector of the above.

   Nothing here assumes a type is a string; callers should go through these
   helpers rather than calling `name` on a type."
  (:require [clojure.string :as str]))

(defn shortname
  "The leaf name of a (possibly URI-qualified) identifier: the part after the
   last `#`, then after the last `/`. `file:...#rec/field` -> `field`."
  [s]
  (when (some? s)
    (let [s (if (keyword? s) (name s) (str s))
          frag (last (str/split s #"#" -1))]
      (last (str/split frag #"/" -1)))))

(defn fragment
  "The part of a (possibly URI-qualified) identifier after the last `#` (the
   whole string when there is none)."
  [s]
  (when (some? s)
    (let [s (if (keyword? s) (name s) (str s))]
      (last (str/split s #"#" -1)))))

(defn- expand-dsl
  "Expand an unexpanded type-DSL string (`int?`, `File[]`)."
  [s]
  (cond
    (str/ends-with? s "?")  ["null" (expand-dsl (subs s 0 (dec (count s))))]
    (str/ends-with? s "[]") {:type "array" :items (expand-dsl (subs s 0 (- (count s) 2)))}
    :else                   s))

(def primitive-names
  #{"null" "boolean" "int" "long" "float" "double" "string" "File" "Directory"
    "Any" "stdout" "stderr" "array" "record" "enum" "map"})

(defn schema-defs
  "Index the named types of a process's `SchemaDefRequirement` (in
   requirements or hints) by their fragment (`HelloType`), so that a type
   reference like `file:///x.yml#HelloType` can be resolved."
  [tool]
  (let [reqs (concat (let [r (:requirements tool)] (if (map? r) (map (fn [[k v]] (assoc v :class (name k))) r) r))
                     (let [h (:hints tool)] (if (map? h) (map (fn [[k v]] (assoc v :class (name k))) h) h)))]
    (into {}
          (for [req reqs
                :when (= "SchemaDefRequirement" (some-> (:class req) name))
                t (:types req)
                :when (map? t)
                :let [n (:name t)]
                :when n]
            [(fragment n) t]))))

(defn resolve-type
  "Normalize a type one level: keywords become strings, DSL strings are
   expanded, and named-type references are looked up in `defs` (from
   `schema-defs`). Maps and vectors are returned as they are."
  ([t] (resolve-type t nil))
  ([t defs]
   (let [t (if (keyword? t) (name t) t)]
     (cond
       (string? t)
       (cond
         (contains? primitive-names t) t
         (or (str/ends-with? t "?") (str/ends-with? t "[]")) (expand-dsl t)
         :else (or (get defs (fragment t))
                   (let [f (fragment t)]
                     (if (contains? primitive-names f) f t))))

       :else t))))

(defn kind
  "The kind of a (resolved) type as a string: a primitive name, \"array\",
   \"record\", \"enum\", \"union\", or the type string itself for an unresolved
   reference."
  ([t] (kind t nil))
  ([t defs]
   (let [t (resolve-type t defs)]
     (cond
       (string? t)     t
       (sequential? t) "union"
       (map? t)        (let [k (resolve-type (:type t) defs)]
                         (if (string? k) k (kind k defs)))
       :else           nil))))

(defn union-members
  "The members of a union type (a non-union type is a one-member union)."
  [t]
  (let [t (resolve-type t)]
    (if (sequential? t) (vec t) [t])))

(defn optional?
  "True if `t` admits null."
  [t]
  (boolean (some #(= "null" (kind %)) (union-members t))))

(defn non-null-members
  "The members of `t` other than null."
  [t]
  (vec (remove #(= "null" (kind %)) (union-members t))))

(defn file-like?
  "True if `t` is File or Directory, or a union containing one of them."
  [t]
  (boolean (some #(#{"File" "Directory"} (kind %)) (union-members t))))

(defn array-items
  "The items type of an array type (Any for a bare \"array\")."
  [t defs]
  (let [t (resolve-type t defs)]
    (if (map? t)
      (if (= "array" (resolve-type (:type t) defs))
        (or (:items t) "Any")
        ;; {:type {:type "array" ...}} nesting
        (array-items (:type t) defs))
      "Any")))

(defn record-fields
  "The fields of a record type, as a seq of field maps with a short `:name`."
  [t defs]
  (let [t (resolve-type t defs)
        t (if (and (map? t) (map? (:type t))) (resolve-type (:type t) defs) t)
        fields (:fields t)]
    (cond
      (map? fields)        (map (fn [[k v]] (assoc (if (map? v) v {:type v}) :name (name k))) fields)
      (sequential? fields) (map #(update % :name shortname) fields)
      :else                [])))

(defn enum-symbols
  "The (short) symbols of an enum type."
  [t defs]
  (let [t (resolve-type t defs)]
    (mapv shortname (:symbols t))))

(defn- file-class [v]
  (when (map? v) (some-> (or (:class v) (get v "class")) name)))

(defn matches?
  "Does value `v` validate against type `t`? (Lenient where the spec allows
   coercion: ints are acceptable for long/float/double.)"
  ([t v] (matches? t v nil))
  ([t v defs]
   (let [rt (resolve-type t defs)]
     (case (kind rt defs)
       "null"      (nil? v)
       "Any"       (some? v)
       "boolean"   (boolean? v)
       ("int" "long") (integer? v)
       ("float" "double") (number? v)
       "string"    (string? v)
       "File"      (= "File" (file-class v))
       "Directory" (= "Directory" (file-class v))
       ("stdout" "stderr") (= "File" (file-class v))
       "array"     (and (sequential? v)
                        (let [items (array-items rt defs)]
                          (every? #(matches? items % defs) v)))
       "record"    (and (map? v) (nil? (file-class v))
                        (every? (fn [f]
                                  (let [fv (get v (keyword (:name f)) (get v (:name f)))]
                                    (matches? (:type f) fv defs)))
                                (record-fields rt defs)))
       "enum"      (and (string? v)
                        (contains? (set (enum-symbols rt defs)) (shortname v)))
       "union"     (boolean (some #(matches? % v defs) rt))
       ;; unknown / unresolved reference: accept anything
       true))))

(defn fill-record-nulls
  "`v` (a value of type `t`) with every record field that is absent but admits
   null set to null, recursively through arrays, records and unions — as
   cwltool's input validation does, so `$(inputs.rec.optional_field)` is null
   rather than a missing key. New keys follow the record's existing key type
   (keywords unless the record only has string keys). Other values are
   returned as they are."
  ([t v] (fill-record-nulls t v nil))
  ([t v defs]
   (if (nil? v)
     v
     (let [rt (resolve-type t defs)]
       (case (kind rt defs)
         "union"  (if-let [m (some #(when (and (#{"array" "record"} (kind % defs))
                                               (matches? % v defs))
                                      %)
                                   rt)]
                    (fill-record-nulls m v defs)
                    v)
         "array"  (if (sequential? v)
                    (let [items (array-items rt defs)]
                      (mapv #(fill-record-nulls items % defs) v))
                    v)
         "record" (if (and (map? v) (nil? (file-class v)))
                    (let [kw? (or (empty? v) (some keyword? (keys v)))]
                      (reduce (fn [m f]
                                (let [n (:name f)
                                      k (if (contains? m n) n (if kw? (keyword n) n))
                                      fv (get m k)]
                                  (cond
                                    (some? fv) (assoc m k (fill-record-nulls (:type f) fv defs))
                                    (and (not (contains? m k)) (optional? (resolve-type (:type f) defs))
                                         (not (contains? f :default)))
                                    (assoc m k nil)
                                    :else m)))
                              v
                              (record-fields rt defs)))
                    v)
         v)))))

(defn select-member
  "For a union type, the first member that `v` matches (or nil). For a
   non-union, `t` itself."
  ([t v] (select-member t v nil))
  ([t v defs]
   (let [rt (resolve-type t defs)]
     (if (sequential? rt)
       (some #(when (matches? % v defs) %) rt)
       rt))))
