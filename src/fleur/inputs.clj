(ns fleur.inputs
  "Build a CWL input object without writing a job file.

   The CWL spec only requires an *input object*; how a runner builds one is up
   to the runner. Besides a job file, Fleur can take:

   - **flags derived from the document's inputs** (cwltool parity):
     `--reference ref.fa --threads 8 --verbose --no-trim`. Values are parsed
     by declared type: File/Directory paths (relative to the cwd), int/long,
     float/double, boolean (bare flag, `--no-x`, or `--x=false`), enums
     (checked), strings. Array inputs take several values, repeated flags,
     or a quoted glob (`--reads 'data/*.fq.gz'`, sorted). Inputs of other
     types take a YAML/JSON literal (`--opts '{a: 1}'`). See `parse-args`.
   - **samplesheets** (CSV/TSV/JSON/YAML/JSON-lines) for record and
     array-of-record inputs: columns match field names, cells are converted
     by field type (File paths relative to the sheet, else the cwd; an empty
     cell is null for an optional field; `a;b` for array fields). Errors name
     the line and column. See `read-sheet`, `sheet-records`. For workflows
     written as parallel arrays, `sheet-columns` fills several array inputs
     from the columns of one sheet (`--sheet s.csv --map id=ids,r1=r1s`).
   - **file-pair discovery** (like Nextflow's `fromFilePairs`):
     `--samples 'fastq/*_R{1,2}.fastq.gz'` groups matches by the part the
     wildcards matched into one record per sample; the `{1,2}` alternatives
     fill the record's File fields in order, the group key its first string
     field. See `discover-records`.

   Every layer only builds the input object, so validation, caching and
   `--resume` are unchanged. Also here: a job-file template
   (`template-yaml`), a samplesheet header (`sheet-header`) and the per-input
   help (`help-text`).

   Problems are reported as one `ex-info` (`{:fleur/error :input}`) listing
   every error found, so a broken samplesheet is fixed in one go."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clj-yaml.core :as yaml]
            [fleur.types :as types]
            [fleur.validate :as validate])
  (:import (java.io File)
           (java.nio.file FileVisitOption Files LinkOption Path)))

;;; ---------------------------------------------------------------------------
;;; Errors
;;; ---------------------------------------------------------------------------

(defn input-error
  "An input-building error carrying every message in `msgs`."
  [msgs]
  (let [msgs (vec (distinct msgs))
        shown (take 25 msgs)]
    (ex-info (str/join "\n" (cond-> (vec shown)
                              (> (count msgs) 25) (conj (str "... and " (- (count msgs) 25) " more"))))
             {:fleur/error :input :errors msgs})))

(defn- throw-errors! [errors]
  (when (seq errors) (throw (input-error errors))))

(defn- fail [msg] (throw (input-error [msg])))

;;; ---------------------------------------------------------------------------
;;; Declared inputs
;;; ---------------------------------------------------------------------------

(declare flag-kind)

(defn declared-inputs
  "The inputs of a preprocessed process, in document order:
   `{:id :key :type :default :default? :optional? :label :doc}`."
  [doc]
  (let [ins (:inputs doc)
        defs (types/schema-defs doc)
        entries (if (map? ins)
                  (map (fn [[k v]] (assoc v :id (name k))) ins)
                  (map #(update % :id types/shortname) ins))]
    (mapv (fn [{:keys [id type] :as in}]
            {:id (types/shortname id)
             :key (keyword (types/shortname id))
             :type type
             :default (:default in)
             :default? (contains? in :default)
             :optional? (types/optional? type)
             :kind (flag-kind type defs)
             :label (some-> (:label in) str)
             :doc (some-> (:doc in) (#(if (sequential? %) (str/join "\n" %) (str %))))})
          entries)))

(defn- norm-name [s] (str/replace (str s) "-" "_"))

(defn find-input
  "The declared input that flag name `n` refers to (`-` and `_` are
   interchangeable), or nil."
  [inputs n]
  (let [k (norm-name n)]
    (first (filter #(= k (norm-name (:id %))) inputs))))

(defn- levenshtein [^String a ^String b]
  (let [n (count b)]
    (loop [i 0 prev (vec (range (inc n)))]
      (if (= i (count a))
        (peek prev)
        (recur (inc i)
               (reduce (fn [row j]
                         (conj row (min (inc (peek row))
                                        (inc (nth prev (inc j)))
                                        (+ (nth prev j) (if (= (.charAt a i) (.charAt b j)) 0 1)))))
                       [(inc i)]
                       (range n)))))))

(defn did-you-mean
  "The candidate closest to `s` (edit distance 1 for short names, else up to\n   max(2, a third of its length)), or nil."
  [s candidates]
  (let [s (norm-name s)
        scored (sort-by first (map (fn [c] [(levenshtein s (norm-name c)) c]) candidates))
        [d c] (first scored)]
    (when (and c (<= d (if (<= (count s) 3) 1 (max 2 (quot (count s) 3))))) c)))

;;; ---------------------------------------------------------------------------
;;; Types
;;; ---------------------------------------------------------------------------

(defn- non-null [t defs]
  (let [rt (types/resolve-type t defs)
        ;; {:type T} wrappers around unions/names
        rt (if (and (map? rt) (not (#{"array" "record" "enum"} (types/kind rt defs))))
             (types/resolve-type (:type rt) defs)
             rt)]
    (if (sequential? rt)
      (mapv #(types/resolve-type % defs) (types/non-null-members rt))
      [rt])))

(defn flag-kind
  "How a flag for type `t` takes its value: `:boolean` (bare flag / `--no-x`),
   `:array` (several values; items are scalars or Files), `:records` (an
   array of records: a samplesheet or a file pattern), `:record` (a
   samplesheet with one row, or a YAML/JSON object), `:scalar`, or
   `:literal` (a YAML/JSON value)."
  [t defs]
  (let [nn (non-null t defs)]
    (if (not= 1 (count nn))
      (if (every? #(#{"boolean" "int" "long" "float" "double" "string" "enum" "File" "Directory"}
                    (types/kind % defs)) nn)
        :scalar
        :literal)
      (let [m (first nn)]
        (case (types/kind m defs)
          "boolean" :boolean
          ("int" "long" "float" "double" "string" "enum" "File" "Directory") :scalar
          "array" (case (types/kind (first (non-null (types/array-items m defs) defs)) defs)
                    "record" :records
                    ("boolean" "int" "long" "float" "double" "string" "enum" "File" "Directory") :array
                    :literal)
          "record" :record
          :literal)))))

;;; ---------------------------------------------------------------------------
;;; Paths and globs
;;; ---------------------------------------------------------------------------

(defn- abs-file ^File [base p]
  (let [f (io/file p)]
    (.getCanonicalFile (if (.isAbsolute f) f (io/file base p)))))

(defn- glob-chars? [s] (boolean (re-find #"[*?\[{]" s)))

(defn- brace-groups
  "The top-level `{a,b,...}` groups of a pattern as [start end alternatives]."
  [^String p]
  (loop [i 0 depth 0 start nil out []]
    (if (>= i (count p))
      out
      (let [c (.charAt p i)]
        (cond
          (and (= c \{) (zero? depth)) (recur (inc i) 1 i out)
          (= c \{) (recur (inc i) (inc depth) start out)
          (and (= c \}) (= depth 1))
          (let [body (subs p (inc start) i)]
            (recur (inc i) 0 nil (if (str/includes? body ",")
                                   (conj out [start (inc i) (str/split body #"," -1)])
                                   out)))
          (= c \}) (recur (inc i) (dec depth) start out)
          :else (recur (inc i) depth start out))))))

(defn expand-braces
  "All patterns a brace pattern stands for, in order (`a{1,2}` -> `a1`, `a2`)."
  [p]
  (if-let [[s e alts] (first (brace-groups p))]
    (vec (mapcat #(expand-braces (str (subs p 0 s) % (subs p e))) alts))
    [p]))

(defn- glob->regex
  "A regex for a brace-free glob, with one capture group per wildcard: `*`
   (within a path segment), `**` (across segments), `?`, `[...]`."
  [^String g]
  (loop [i 0 sb (StringBuilder.)]
    (if (>= i (count g))
      (re-pattern (str sb))
      (let [c (.charAt g i)]
        (cond
          (and (= c \*) (< (inc i) (count g)) (= \* (.charAt g (inc i))))
          (if (and (< (+ i 2) (count g)) (= \/ (.charAt g (+ i 2))))
            (recur (+ i 3) (.append sb "(?:(.*)/)?"))
            (recur (+ i 2) (.append sb "(.*)")))
          (= c \*) (recur (inc i) (.append sb "([^/]*)"))
          (= c \?) (recur (inc i) (.append sb "([^/])"))
          (= c \[) (let [j (str/index-of g "]" (inc i))]
                     (if j
                       (let [body (subs g (inc i) j)
                             body (if (str/starts-with? body "!") (str "^" (subs body 1)) body)]
                         (recur (inc j) (.append sb (str "([" body "])"))))
                       (recur (inc i) (.append sb "\\["))))
          :else (recur (inc i) (.append sb (java.util.regex.Pattern/quote (str c)))))))))

(defn- split-base
  "[base-dir rest-pattern] for a brace-free glob: the leading segments with
   no wildcards, resolved against `cwd`."
  [cwd ^String g]
  (let [abs? (str/starts-with? g "/")
        segs (str/split g #"/")
        fixed (take-while #(not (glob-chars? %)) (butlast segs))
        rest-segs (drop (count fixed) segs)
        base (str/join "/" fixed)
        base (cond (and abs? (str/blank? base)) "/"
                   abs? base
                   (str/blank? base) "."
                   :else base)]
    [(abs-file cwd base) (str/join "/" rest-segs)]))

(defn- glob-matches
  "[abs-path captures] for every file matching the brace-free glob `g`."
  [cwd g]
  (let [[^File base rest-pat] (split-base cwd g)
        re (glob->regex rest-pat)
        depth (if (str/includes? rest-pat "**") Integer/MAX_VALUE (count (str/split rest-pat #"/")))]
    (when (.isDirectory base)
      (let [bp (.toPath base)]
        (with-open [s (Files/walk bp depth (into-array FileVisitOption [FileVisitOption/FOLLOW_LINKS]))]
          (->> (iterator-seq (.iterator s))
               (keep (fn [^Path p]
                       (let [rel (str/replace (str (.relativize bp p)) File/separator "/")]
                         (when-let [m (and (not (str/blank? rel)) (re-matches re rel))]
                           [(str p) (if (string? m) [] (vec (rest m)))]))))
               (sort-by first)
               vec))))))

(defn glob
  "Sorted absolute paths of the files and directories matching `pattern`
   (relative to `cwd`; `*`, `**`, `?`, `[...]`, `{a,b}`)."
  [cwd pattern]
  (->> (expand-braces pattern)
       (mapcat #(map first (glob-matches cwd %)))
       distinct
       sort
       vec))

;;; ---------------------------------------------------------------------------
;;; Scalar conversion
;;; ---------------------------------------------------------------------------

(defn- url? [s] (boolean (re-find #"^[A-Za-z][A-Za-z0-9+.-]*://" s)))

(defn- file-value
  "A File/Directory object for path string `s`, looked up in each of `bases`
   in turn. Throws a readable error naming where it looked."
  [cls s bases]
  (if (url? s)
    {:class cls :location s}
    (let [cands (map #(abs-file % s) (distinct bases))
          ok? (fn [^File f] (if (= cls "Directory") (.isDirectory f) (.isFile f)))
          hit (first (filter ok? cands))]
      (cond
        hit {:class cls :path (.getPath ^File hit)}
        (some #(.exists ^File %) cands)
        (fail (str "not a " (if (= cls "File") "file" "directory") ": " s))
        :else
        (fail (str (if (= cls "File") "file" "directory") " not found: " s
                   (when (and (not (.isAbsolute (io/file s))) (seq bases))
                     (str " (looked in " (str/join " and " (map str (distinct bases))) ")"))))))))

(defn- parse-bool [s]
  (case (str/lower-case (str/trim s))
    ("true" "yes" "y" "t" "1" "on") true
    ("false" "no" "n" "f" "0" "off") false
    (fail (str "expected true or false, got " (pr-str s)))))

(defn- convert-member
  "Convert string `s` to a value of the (resolved, non-union) type `t`."
  [t s defs bases]
  (case (types/kind t defs)
    "boolean" (parse-bool s)
    ("int" "long") (try (Long/parseLong (str/trim s))
                        (catch NumberFormatException _
                          (try (.longValueExact (bigdec (str/trim s)))
                               (catch Exception _ (fail (str "expected an integer, got " (pr-str s)))))))
    ("float" "double") (try (Double/parseDouble (str/trim s))
                            (catch NumberFormatException _ (fail (str "expected a number, got " (pr-str s)))))
    "string" s
    "enum" (let [syms (types/enum-symbols t defs)]
             (if (some #{s} syms)
               s
               (fail (str "expected one of " (str/join ", " syms) ", got " (pr-str s)
                          (when-let [m (did-you-mean s syms)] (str " (did you mean " m "?)"))))))
    "File" (file-value "File" s bases)
    "Directory" (file-value "Directory" s bases)
    "Any" (try (yaml/parse-string s) (catch Exception _ s))
    "null" (if (#{"" "null"} s) nil (fail (str "expected null, got " (pr-str s))))
    (try (yaml/parse-string s)
         (catch Exception e (fail (str "could not parse " (pr-str s) ": " (ex-message e)))))))

(defn convert-string
  "Convert the string `s` to a value of CWL type `t` (named types resolved
   through `defs`). File/Directory paths are looked up in `bases` (dirs, in
   order). Unions try their non-null members in order. Throws an input error."
  [t s defs bases]
  (let [nn (non-null t defs)]
    (if (= 1 (count nn))
      (convert-member (first nn) s defs bases)
      (if-let [hit (some (fn [m] (try {:v (convert-member m s defs bases)}
                                      (catch clojure.lang.ExceptionInfo _ nil)))
                         nn)]
        (:v hit)
        (fail (str "expected " (validate/describe-type t defs) ", got " (pr-str s)))))))

;;; ---------------------------------------------------------------------------
;;; Samplesheets
;;; ---------------------------------------------------------------------------

(defn parse-delimited
  "Parse CSV/TSV text (RFC 4180 quoting: `\"a,b\"`, `\"\"` for a quote) into
   [line-number [cells]] rows, skipping blank lines."
  [^String text delim]
  (let [text (if (str/starts-with? text "﻿") (subs text 1) text)
        n (count text)]
    (loop [i 0 line 1 row-line 1 cell (StringBuilder.) row [] rows [] quoted? false]
      (if (>= i n)
        (let [row (conj row (str cell))]
          (if (every? str/blank? row) rows (conj rows [row-line row])))
        (let [c (.charAt text i)]
          (cond
            quoted?
            (cond
              (and (= c \") (< (inc i) n) (= \" (.charAt text (inc i))))
              (recur (+ i 2) line row-line (.append cell \") row rows true)
              (= c \") (recur (inc i) line row-line cell row rows false)
              :else (recur (inc i) (if (= c \newline) (inc line) line) row-line (.append cell c) row rows true))

            (and (= c \") (zero? (.length cell))) (recur (inc i) line row-line cell row rows true)
            (= c delim) (recur (inc i) line row-line (StringBuilder.) (conj row (str cell)) rows false)
            (= c \return) (recur (inc i) line row-line cell row rows false)
            (= c \newline)
            (let [row (conj row (str cell))]
              (recur (inc i) (inc line) (inc line) (StringBuilder.) []
                     (if (every? str/blank? row) rows (conj rows [row-line row])) false))
            :else (recur (inc i) line row-line (.append cell c) row rows false)))))))

(defn- sheet-format [^String path]
  (let [p (str/lower-case path)]
    (cond
      (str/ends-with? p ".csv") :csv
      (or (str/ends-with? p ".tsv") (str/ends-with? p ".tab") (str/ends-with? p ".txt")) :tsv
      (or (str/ends-with? p ".jsonl") (str/ends-with? p ".ndjson")) :jsonl
      (str/ends-with? p ".json") :json
      (or (str/ends-with? p ".yml") (str/ends-with? p ".yaml")) :yaml
      :else nil)))

(defn sheet-path?
  "Does `s` name an existing samplesheet file (by extension)?"
  [cwd s]
  (and (string? s) (sheet-format s) (.isFile (abs-file cwd s))))

(defn read-sheet
  "Read a samplesheet into `{:path :dir :columns [..] :rows [{:line n :cells {col value}}]}`.
   CSV/TSV cells are strings (the first row is the header); JSON/YAML is a
   list of objects (or one object), JSON-lines one object per line, whose
   values keep their types."
  [cwd path]
  (let [f (abs-file cwd path)
        _ (when-not (.isFile f) (fail (str "samplesheet not found: " path)))
        fmt (or (sheet-format path)
                (fail (str "unknown samplesheet format: " path " (use .csv, .tsv, .json, .jsonl, .yml)")))
        text (slurp f)
        label (.getName f)
        obj-rows (fn [objs]
                   (vec (map-indexed (fn [i o]
                                       (when-not (map? o)
                                         (fail (str label ": entry " (inc i) " is not an object")))
                                       {:line (inc i) :cells (into {} (map (fn [[k v]] [(name k) v])) o)})
                                     objs)))
        {:keys [columns rows]}
        (case fmt
          (:csv :tsv)
          (let [[[_ header] & body] (parse-delimited text (if (= fmt :csv) \, \tab))
                header (mapv str/trim header)]
            (when (empty? header) (fail (str label ": empty samplesheet")))
            {:columns header
             :rows (vec (for [[line cells] body]
                          (do (when (> (count cells) (count header))
                                (fail (str label " line " line ": " (count cells) " cells but the header has "
                                           (count header) " columns")))
                              {:line line
                               :cells (into {} (map vector header (concat cells (repeat ""))))})))})
          :jsonl
          (let [objs (keep-indexed (fn [i l] (when-not (str/blank? l) [(inc i) (json/read-str l)]))
                                   (str/split-lines text))]
            {:rows (vec (for [[line o] objs]
                          (do (when-not (map? o) (fail (str label " line " line ": not a JSON object")))
                              {:line line :cells (into {} (map (fn [[k v]] [(name k) v])) o)})))})
          (:json :yaml)
          (let [v (if (= fmt :json) (json/read-str text) (yaml/parse-string text))
                v (if (map? v) [v] v)]
            {:rows (obj-rows v)}))
        columns (or columns (vec (distinct (mapcat (comp keys :cells) rows))))]
    {:path path :label label :dir (.getParent f) :columns columns :rows rows :format fmt}))

(defn- match-column
  "The sheet column for record field `fname`: exact, then ignoring case and
   `-`/`_`/spaces."
  [columns fname]
  (let [squash #(str/lower-case (str/replace (str %) #"[-_ ]" ""))]
    (or (first (filter #(= % fname) columns))
        (first (filter #(= (squash %) (squash fname)) columns)))))

(defn- row-label [sheet {:keys [line cells]} id-col]
  (str (:label sheet) (if (#{:csv :tsv :jsonl} (:format sheet)) " line " " entry ") line
       (when-let [id (and id-col (get cells id-col))]
         (when-not (and (string? id) (str/blank? id)) (str " (" id ")")))))

(defn- blank-cell? [v] (or (nil? v) (and (string? v) (str/blank? v))))

(defn- convert-cell
  "Convert one samplesheet cell to a value of type `t`. Strings are parsed by
   type (array fields split on `;`); typed JSON/YAML values pass through with
   File/Directory paths resolved."
  [t v defs bases]
  (let [nn (non-null t defs)
        m (first nn)]
    (cond
      (and (string? v) (= 1 (count nn)) (= "array" (types/kind m defs)))
      (let [items (types/array-items m defs)]
        (mapv #(convert-string items (str/trim %) defs bases)
              (remove str/blank? (str/split v #";"))))

      (string? v) (convert-string t v defs bases)

      (and (map? v) (#{"File" "Directory"} (some-> (get v "class" (:class v)) name)))
      (let [cls (name (get v "class" (:class v)))
            p (or (get v "path") (:path v) (get v "location") (:location v))
            resolved (when p (file-value cls (str/replace (str p) #"^file://" "") bases))]
        (merge (into {} (map (fn [[k x]] [(keyword (name k)) x])) v) resolved))

      (sequential? v)
      (let [items (when (= "array" (types/kind m defs)) (types/array-items m defs))]
        (mapv #(convert-cell (or items "Any") % defs bases) v))

      (and (number? v) (#{"File" "Directory" "string"} (types/kind m defs)))
      (convert-string t (str v) defs bases)

      :else v)))

(defn sheet-records
  "Records of record type `rec` (named types resolved through `defs`), one
   per sheet row, from a `read-sheet` result. File paths are relative to the
   sheet, else to `cwd`. Returns `{:records [..] :warnings [..]}`; throws one
   input error listing every bad cell, missing column and missing file."
  [sheet rec defs cwd]
  (let [fields (types/record-fields rec defs)
        columns (:columns sheet)
        col-of (into {} (map (fn [f] [(:name f) (match-column columns (:name f))])) fields)
        used (set (vals col-of))
        id-col (or (col-of "id") (col-of "sample") (col-of "name")
                   (some (fn [f] (when (= "string" (types/kind (first (non-null (:type f) defs)) defs))
                                   (col-of (:name f))))
                         fields))
        missing (for [f fields
                      :when (and (nil? (col-of (:name f)))
                                 (not (types/optional? (types/resolve-type (:type f) defs)))
                                 (not (contains? f :default)))]
                  (str (:label sheet) ": no column for required field '" (:name f) "'"
                       (when-let [m (did-you-mean (:name f) (remove used columns))]
                         (str " (column '" m "'?)"))
                       "; columns: " (str/join ", " columns)))
        _ (throw-errors! missing)
        bases [(:dir sheet) cwd]
        results (for [row (:rows sheet)]
                  (reduce (fn [[rec errs] f]
                            (let [col (col-of (:name f))
                                  v (when col (get (:cells row) col))
                                  where #(str (row-label sheet row id-col) ", column " col ": " %)]
                              (cond
                                (nil? col) [rec errs]
                                (blank-cell? v)
                                (if (or (types/optional? (types/resolve-type (:type f) defs)) (contains? f :default))
                                  [rec errs]
                                  [rec (conj errs (where (str "a value is required ("
                                                              (validate/describe-type (:type f) defs) ")")))])
                                :else
                                (try [(assoc rec (keyword (:name f)) (convert-cell (:type f) v defs bases)) errs]
                                     (catch clojure.lang.ExceptionInfo e
                                       [rec (conj errs (where (ex-message e)))])))))
                          [{} []]
                          fields))
        errors (mapcat second results)
        _ (throw-errors! errors)
        records (mapv #(types/fill-record-nulls rec (first %) defs) results)
        dup-ids (when id-col
                  (let [k (keyword (some (fn [[f c]] (when (= c id-col) f)) col-of))]
                    (for [[id n] (frequencies (map k records)) :when (and id (> n 1))] id)))
        unknown (remove (set used) columns)]
    (throw-errors! (map #(str (:label sheet) ": sample id '" % "' appears more than once") dup-ids))
    {:records records
     :warnings (when (seq unknown)
                 [(str (:label sheet) ": ignoring column" (when (> (count unknown) 1) "s") " "
                       (str/join ", " unknown) " (not a field of "
                       (validate/describe-type rec defs) ")")])}))

(defn sheet-columns
  "Fill several array inputs from the columns of one samplesheet (parallel
   arrays, e.g. `ids: string[]`, `r1s: File[]` with a dotproduct scatter).
   `mapping` is `{column input-id}`; without it, columns are matched to array
   inputs by name. Returns `{:values {input-key [..]} :warnings [..]}`."
  [inputs sheet-path mapping defs cwd]
  (let [sheet (read-sheet cwd sheet-path)
        columns (:columns sheet)
        mapping (or (not-empty mapping)
                    (into {} (keep (fn [c] (when-let [in (find-input inputs c)] [c (:id in)]))) columns))
        _ (when (empty? mapping)
            (fail (str (:label sheet) ": no column matches an input; columns: " (str/join ", " columns)
                       "; map them with --map COLUMN=INPUT,...")))
        bad (concat
             (for [[c _] mapping :when (not (some #{c} columns))]
               (str (:label sheet) ": no column '" c "'; columns: " (str/join ", " columns)))
             (for [[_ i] mapping :when (nil? (find-input inputs i))]
               (str "--map: no input '" i "'"
                    (when-let [m (did-you-mean i (map :id inputs))] (str " (did you mean " m "?)")))))
        _ (throw-errors! bad)
        bases [(:dir sheet) cwd]
        results (for [[col iid] mapping
                      :let [in (find-input inputs iid)
                            arr (first (filter #(= "array" (types/kind % defs)) (non-null (:type in) defs)))]]
                  (if-not arr
                    [nil [(str "--map " col "=" iid ": input '" (:id in) "' is not an array ("
                               (validate/describe-type (:type in) defs) ")")]]
                    (let [items (types/array-items arr defs)
                          conv (for [row (:rows sheet)
                                     :let [v (get (:cells row) col)]]
                                 (try (if (blank-cell? v)
                                        (if (types/optional? (types/resolve-type items defs))
                                          {:v nil}
                                          {:e (str (row-label sheet row nil) ", column " col ": a value is required")})
                                        {:v (convert-cell items v defs bases)})
                                      (catch clojure.lang.ExceptionInfo e
                                        {:e (str (row-label sheet row nil) ", column " col ": " (ex-message e))})))]
                      [[(:key in) (mapv :v conv)] (keep :e conv)])))
        _ (throw-errors! (mapcat second results))]
    {:values (into {} (keep first results))
     :warnings (let [unused (remove (set (keys mapping)) columns)]
                 (when (seq unused)
                   [(str (:label sheet) ": ignoring column" (when (> (count unused) 1) "s") " "
                         (str/join ", " unused))]))}))

;;; ---------------------------------------------------------------------------
;;; File-pair discovery
;;; ---------------------------------------------------------------------------

(defn discover-records
  "Records of type `rec` from a file pattern, like Nextflow's
   `fromFilePairs`: `fastq/*_R{1,2}.fastq.gz` matches files per `{}`
   alternative, groups them by what the wildcards matched (`sampleA`; several
   wildcards are joined with `_`), fills the record's File fields in order
   from the alternatives (`r1` <- `_R1`, `r2` <- `_R2`) and its first string
   field (preferring `id`/`sample`/`name`) with the group key. A group without
   a match for an optional File field gets null (a single-end sample).
   Records are sorted by key."
  [pattern rec defs cwd]
  (let [groups (brace-groups pattern)
        _ (when (> (count groups) 1)
            (fail (str "file pattern " pattern ": only one {a,b} group is supported (it picks the record's File fields)")))
        alts (if-let [[s e as] (first groups)]
               (mapv #(str (subs pattern 0 s) % (subs pattern e)) as)
               [pattern])
        _ (when-not (some #(re-find #"[*?\[]" %) alts)
            (fail (str "file pattern " pattern " has no wildcard (*, ?, [..]) to tell samples apart")))
        fields (types/record-fields rec defs)
        kind-of (fn [f] (types/kind (first (non-null (:type f) defs)) defs))
        file-fields (filterv #(#{"File" "Directory"} (kind-of %)) fields)
        str-fields (filterv #(= "string" (kind-of %)) fields)
        key-field (or (first (filter #(#{"id" "sample" "sample_id" "name"} (:name %)) str-fields))
                      (first str-fields))
        optional? (fn [f] (or (types/optional? (types/resolve-type (:type f) defs)) (contains? f :default)))
        _ (when (> (count alts) (count file-fields))
            (fail (str "file pattern " pattern ": " (count alts) " alternatives but "
                       (validate/describe-type rec defs) " has " (count file-fields) " File field(s)")))
        unfillable (remove #(or (= % key-field) (some #{%} file-fields) (optional? %)) fields)
        _ (throw-errors! (for [f unfillable]
                           (str "file pattern " pattern ": cannot fill required field '" (:name f) "' ("
                                (validate/describe-type (:type f) defs) ") from file names; use a samplesheet")))
        matches (for [[i alt] (map-indexed vector alts)
                      [path caps] (glob-matches cwd alt)]
                  {:key (str/join "_" caps) :alt i :path path})
        _ (when (empty? matches)
            (fail (str "no files match " pattern
                       (when (str/includes? (first alts) "/")
                         (str " (searched under " (first (split-base cwd (first alts))) ")")))))
        by-key (group-by :key matches)
        errors (for [[k ms] by-key
                     [i f] (map-indexed vector (take (count alts) file-fields))
                     :let [hits (filter #(= i (:alt %)) ms)]
                     :when (or (> (count hits) 1) (and (empty? hits) (not (optional? f))))]
                 (if (empty? hits)
                   (str "file pattern " pattern ": sample '" k "' has no file for required field '" (:name f) "' ("
                        (nth alts i) ")")
                   (str "file pattern " pattern ": sample '" k "' matches several files for '" (:name f) "': "
                        (str/join ", " (map :path hits)))))
        _ (throw-errors! errors)
        cls-of (fn [f] (if (= "Directory" (kind-of f)) "Directory" "File"))]
    (->> (sort-by key by-key)
         (mapv (fn [[k ms]]
                 (types/fill-record-nulls
                  rec
                  (reduce (fn [r [i f]]
                            (if-let [hit (first (filter #(= i (:alt %)) ms))]
                              (assoc r (keyword (:name f)) {:class (cls-of f) :path (:path hit)})
                              r))
                          (cond-> {} key-field (assoc (keyword (:name key-field)) k))
                          (map-indexed vector (take (count alts) file-fields)))
                  defs))))))

;;; ---------------------------------------------------------------------------
;;; Flag values
;;; ---------------------------------------------------------------------------

(defn- records-type [t defs]
  (let [arr (first (filter #(= "array" (types/kind % defs)) (non-null t defs)))]
    (first (non-null (types/array-items arr defs) defs))))

(defn- record-type [t defs]
  (first (filter #(= "record" (types/kind % defs)) (non-null t defs))))

(defn flag-value
  "The value of input `in` from its flag's raw string values `raws` (several
   for an array input). `ctx`: `{:defs :cwd :warn! (fn [msg])}`."
  [in raws {:keys [defs cwd warn!] :or {warn! (fn [_])}}]
  (let [t (:type in)
        kind (flag-kind t defs)
        one (fn [] (when (> (count raws) 1)
                     (fail (str "--" (:id in) " takes one value, got " (count raws) ": " (str/join " " raws))))
              (first raws))
        literal (fn [s] (try (yaml/parse-string s)
                             (catch Exception e (fail (str "could not parse " (pr-str s) ": " (ex-message e))))))]
    (case kind
      :boolean (parse-bool (one))
      :scalar (convert-string t (one) defs [cwd])
      :literal (literal (one))
      :array
      (let [arr (first (filter #(= "array" (types/kind % defs)) (non-null t defs)))
            items (types/array-items arr defs)
            file-items? (some #(#{"File" "Directory"} (types/kind % defs)) (non-null items defs))]
        (vec (mapcat (fn [s]
                       (if (and file-items? (glob-chars? s) (not (.exists (abs-file cwd s))))
                         (let [hits (glob cwd s)]
                           (when (empty? hits) (fail (str "--" (:id in) ": no files match " s)))
                           (map #(convert-string items % defs [cwd]) hits))
                         [(convert-string items s defs [cwd])]))
                     raws)))
      :records
      (let [s (if (> (count raws) 1)
                (fail (str "--" (:id in) " takes one samplesheet or file pattern, got " (count raws) " values"
                           " (if the shell expanded a pattern, quote it: --" (:id in) " 'dir/*_R{1,2}.fastq.gz')"))
                (first raws))
            rec (records-type t defs)]
        (cond
          (sheet-path? cwd s)
          (let [{:keys [records warnings]} (sheet-records (read-sheet cwd s) rec defs cwd)]
            (doseq [w warnings] (warn! w))
            (when (empty? records) (warn! (str "--" (:id in) ": " s " has no rows")))
            records)
          (glob-chars? s) (discover-records s rec defs cwd)
          (re-find #"^\s*[\[{]" s) (literal s)
          :else (fail (str "--" (:id in) " expects a samplesheet (.csv, .tsv, .json, .jsonl, .yml) "
                           "or a file pattern like 'fastq/*_R{1,2}.fastq.gz', got " (pr-str s)
                           (when (and (sheet-format s) (not (.exists (abs-file cwd s))))
                             " (file not found)")))))
      :record
      (let [s (one)
            rec (record-type t defs)]
        (cond
          (sheet-path? cwd s)
          (let [{:keys [records warnings]} (sheet-records (read-sheet cwd s) rec defs cwd)]
            (doseq [w warnings] (warn! w))
            (if (= 1 (count records))
              (first records)
              (fail (str "--" (:id in) ": " s " must have exactly one row, has " (count records)))))
          :else (literal s))))))

(defn parse-args
  "Parse the input flags in `args` against the declared `inputs`.

   - `--name value`, `--name=value`; `-` and `_` are interchangeable in names.
   - booleans: `--flag` (true), `--no-flag` (false), `--flag=false`.
   - arrays (of scalars/Files): every value up to the next `--` token, and
     repeated flags accumulate; a quoted glob expands to its sorted matches.
   - `--help`/`-h` (when no input has that name) asks for the input help.

   `fleur-arity` maps a flag name (without dashes) to the number of values a
   Fleur option takes (0 or 1), or nil when there is no such option: unknown
   input flags that are Fleur options are passed back in `:fleur-args`
   (options may follow the document). Returns
   `{:raw {input-key [strings]} :fleur-args [..] :help? bool}`; throws one
   input error for unknown flags, missing values and stray arguments."
  [inputs args fleur-arity]
  (loop [args (seq args), raw {}, fleur [], errors [], help? false, prev nil]
    (if-not args
      (do (throw-errors! errors)
          {:raw raw :fleur-args fleur :help? help?})
      (let [a (first args)]
        (cond
          (= a "--")
          (recur nil raw fleur
                 (cond-> errors (next args) (conj (str "unexpected arguments after --: " (str/join " " (next args)))))
                 help? prev)

          (and (#{"-h" "--help"} a) (not (find-input inputs "help")))
          (recur (next args) raw fleur errors true prev)

          (str/starts-with? a "--")
          (let [[n v] (let [body (subs a 2) i (str/index-of body "=")]
                        (if i [(subs body 0 i) (subs body (inc i))] [body nil]))
                in (find-input inputs n)
                neg (when (and (nil? in) (str/starts-with? n "no-")) (find-input inputs (subs n 3)))
                neg (when (and neg (= :boolean (:kind neg))) neg)]
            (cond
              neg
              (recur (next args) (assoc raw (:key neg) ["false"]) fleur errors help? neg)

              in
              (let [kind (:kind in)]
                (case kind
                  :boolean (recur (next args) (assoc raw (:key in) [(or v "true")]) fleur errors help? in)
                  :array
                  (let [[vals more] (if v
                                      [[v] (next args)]
                                      (split-with #(not (str/starts-with? % "--")) (next args)))]
                    (if (empty? vals)
                      (recur (seq more) raw fleur (conj errors (str "--" (:id in) ": missing value")) help? in)
                      (recur (seq more) (update raw (:key in) (fnil into []) vals) fleur errors help? in)))
                  (let [[val more] (cond v [v (next args)]
                                         (and (next args) (not (str/starts-with? (second args) "--")))
                                         [(second args) (nnext args)]
                                         :else [nil (next args)])]
                    (cond
                      (nil? val)
                      (recur more raw fleur (conj errors (str "--" (:id in) ": missing value ("
                                                              (validate/describe-type (:type in) nil) ")"))
                             help? in)
                      (contains? raw (:key in))
                      (recur more raw fleur (conj errors (str "--" (:id in) " given more than once")) help? in)
                      :else (recur more (assoc raw (:key in) [val]) fleur errors help? in)))))

              :else
              (let [arity (fleur-arity n)]
                (cond
                  (= arity 0) (recur (next args) raw (conj fleur a) errors help? nil)
                  (and (= arity 1) v) (recur (next args) raw (conj fleur a) errors help? nil)
                  (= arity 1) (recur (nnext args) raw (cond-> (conj fleur a) (second args) (conj (second args)))
                                     errors help? nil)
                  :else
                  (recur (if (and (nil? v) (second args) (not (str/starts-with? (second args) "-")))
                           (nnext args)          ; skip its value too
                           (next args))
                         raw fleur
                         (conj errors (str "unknown input --" n
                                           (if-let [m (did-you-mean n (map :id inputs))]
                                             (str " (did you mean --" m "?)")
                                             (str "; inputs: " (str/join ", " (map #(str "--" (:id %)) inputs))))))
                         help? nil)))))

          (and (re-matches #"-[A-Za-z]" a) (fleur-arity (subs a 1)))
          (if (= 1 (fleur-arity (subs a 1)))
            (recur (nnext args) raw (cond-> (conj fleur a) (second args) (conj (second args))) errors help? nil)
            (recur (next args) raw (conj fleur a) errors help? nil))

          (and prev (#{:records :record} (:kind prev)))
          (let [[stray more] (split-with #(not (str/starts-with? % "-")) args)]
            (recur (seq more) raw fleur
                   (conj errors (str "--" (:id prev) " takes one samplesheet or file pattern, but "
                                     (count stray) " more argument" (when (next stray) "s") " followed ("
                                     (str/join " " (take 3 stray)) (when (> (count stray) 3) " ...")
                                     "); if the shell expanded a file pattern, quote it: --" (:id prev)
                                     " 'dir/*_R{1,2}.fastq.gz'"))
                   help? nil))

          :else
          (recur (next args) raw fleur
                 (conj errors (str "unexpected argument " (pr-str a)
                                   (cond
                                     (and prev (= :boolean (:kind prev)))
                                     (str " (--" (:id prev) " is a boolean flag; use --" (:id prev) "=" a ")")
                                     :else "")))
                 help? prev))))))

(defn flag-values
  "Convert the `:raw` strings from `parse-args` into input values (see
   `flag-value`); collects every error before throwing."
  [inputs raw ctx]
  (let [results (for [[k raws] raw
                      :let [in (first (filter #(= k (:key %)) inputs))]]
                  (try [[k (flag-value in raws ctx)] nil]
                       (catch clojure.lang.ExceptionInfo e
                         [nil (map #(if (str/starts-with? % "--") % (str "--" (:id in) ": " %))
                                   (or (:errors (ex-data e)) [(ex-message e)]))])))]
    (throw-errors! (mapcat second results))
    (into {} (keep first results))))

(defn missing-required
  "The declared inputs that are required (no default, not optional) and
   absent from the input object `job`."
  [inputs job]
  (filter #(and (not (:optional? %)) (not (:default? %))
                (nil? (get job (:key %))))
          inputs))

;;; ---------------------------------------------------------------------------
;;; Help, templates
;;; ---------------------------------------------------------------------------

(defn- metavar [in defs]
  (case (flag-kind (:type in) defs)
    :boolean ""
    :records "SHEET|PATTERN"
    :record "SHEET|YAML"
    :literal "YAML"
    :array (let [arr (first (filter #(= "array" (types/kind % defs)) (non-null (:type in) defs)))
                 it (first (non-null (types/array-items arr defs) defs))]
             (str (metavar {:type it} defs) "..."))
    (let [m (first (non-null (:type in) defs))]
      (case (types/kind m defs)
        ("int" "long") "INT"
        ("float" "double") "NUM"
        "File" "FILE"
        "Directory" "DIR"
        "enum" (str/join "|" (types/enum-symbols m defs))
        "STR"))))

(defn- yaml-scalar [v]
  (str/trim (yaml/generate-string v :dumper-options {:flow-style :flow})))

(defn help-text
  "Usage text listing the document's inputs as flags: type, required or
   default, label and doc. `command` is how to run it (`cwl-runner`)."
  ([doc doc-path] (help-text doc doc-path "cwl-runner"))
  ([doc doc-path command]
  (let [defs (types/schema-defs doc)
        inputs (declared-inputs doc)
        title (or (some-> (:label doc) str) (.getName (io/file doc-path)))
        wrap (fn [s] (->> (str/split-lines (str/trim s)) (map #(str "        " (str/trim %))) (str/join "\n")))]
    (str/join
     "\n"
     (concat
      [(str "Inputs of " doc-path ": " title)
       ""
       (str "Usage: " command " [options] " doc-path " [job.yml] [input flags]")
       ""]
      (for [in inputs
            :let [kind (flag-kind (:type in) defs)
                  mv (metavar in defs)
                  head (str "  --" (:id in) (when-not (str/blank? mv) (str " " mv)))
                  ty (validate/describe-type (:type in) defs)
                  status (cond (:default? in) (str "default: " (yaml-scalar (:default in)))
                               (:optional? in) "optional"
                               :else "required")
                  rec (case kind :records (records-type (:type in) defs) :record (record-type (:type in) defs) nil)]]
        (str/join
         "\n"
         (remove nil?
                 [(str head (apply str (repeat (max 2 (- 36 (count head))) " ")) ty "  (" status ")")
                  (when (:label in) (wrap (:label in)))
                  (when (and (:doc in) (not= (:doc in) (:label in))) (wrap (:doc in)))
                  (when (= kind :boolean) (str "        --no-" (:id in) " sets it to false"))
                  (when (= kind :array) "        several values, repeated flags, or a quoted glob ('dir/*.ext')")
                  (when rec
                    (str "        a samplesheet (.csv/.tsv/.json/.yml) with columns "
                         (str/join "," (map :name (types/record-fields rec defs)))
                         (when (= kind :records) "\n        or a file pattern, e.g. 'fastq/*_R{1,2}.fastq.gz'")))])))
      [""
       "Flags override values from the job file. Relative paths resolve against the"
       "current directory; samplesheet paths against the sheet's directory."])))))

(defn- placeholder [t defs depth]
  (let [nn (non-null t defs)
        m (first nn)]
    (case (types/kind m defs)
      "boolean" false
      ("int" "long") 0
      ("float" "double") 0.0
      "string" "a_string"
      "enum" (first (types/enum-symbols m defs))
      "File" {:class "File" :path "a/file/path"}
      "Directory" {:class "Directory" :path "a/directory/path"}
      "array" (if (> depth 4) [] [(placeholder (types/array-items m defs) defs (inc depth))])
      "record" (if (> depth 4)
                 {}
                 (into (array-map)
                       (map (fn [f] [(keyword (:name f)) (placeholder (:type f) defs (inc depth))]))
                       (types/record-fields m defs)))
      nil)))

(defn template-yaml
  "A job-file skeleton for `doc` (like `cwltool --make-template`): every
   input with its default, or a typed placeholder when required, or null when
   optional; types, labels and docs as comments."
  [doc doc-path]
  (let [defs (types/schema-defs doc)
        gen (fn [v] (yaml/generate-string v :dumper-options {:flow-style :block}))]
    (str "# Job file for " doc-path "\n"
         (str/join
          "\n"
          (for [in (declared-inputs doc)
                :let [v (cond (:default? in) (:default in)
                              (:optional? in) nil
                              :else (placeholder (:type in) defs 0))
                      body (str/trimr (gen {(:key in) v}))
                      comment-lines (remove str/blank? (concat [(:label in)]
                                                               (when (not= (:doc in) (:label in))
                                                                 (some-> (:doc in) str/split-lines))))]]
            (str "\n"
                 (str/join (for [l comment-lines] (str "# " (str/trim l) "\n")))
                 "# type: " (validate/describe-type (:type in) defs)
                 (cond (:default? in) " (default)" (:optional? in) " (optional)" :else " (required)")
                 "\n" body)))
         "\n")))

(defn sheet-header
  "The CSV header line for the record or array-of-records input `input-id`."
  [doc input-id]
  (let [defs (types/schema-defs doc)
        inputs (declared-inputs doc)
        in (or (find-input inputs input-id)
               (fail (str "no input '" input-id "'"
                          (when-let [m (did-you-mean input-id (map :id inputs))] (str " (did you mean " m "?)")))))
        rec (case (flag-kind (:type in) defs)
              :records (records-type (:type in) defs)
              :record (record-type (:type in) defs)
              (fail (str "input '" (:id in) "' is not a record or an array of records ("
                         (validate/describe-type (:type in) defs) ")")))]
    (str/join "," (map :name (types/record-fields rec defs)))))

;;; ---------------------------------------------------------------------------
;;; Putting it together
;;; ---------------------------------------------------------------------------

(defn parse-mapping
  "`[\"id=ids,r1=r1s\" ...]` -> {\"id\" \"ids\", \"r1\" \"r1s\"}."
  [specs]
  (into (array-map)
        (for [spec specs
              part (str/split spec #",")
              :when (not (str/blank? part))]
          (let [[c i] (str/split part #"=" 2)]
            (when (or (str/blank? c) (str/blank? i))
              (fail (str "--map: expected COLUMN=INPUT, got " (pr-str part))))
            [(str/trim c) (str/trim i)]))))

(defn build-job
  "The input object for `doc` from (in increasing precedence) the `job` map
   (from a job file), `--sheet` columns (`:sheet` path, `:mapping` from
   `--map`) and the input flags `args`. Values from flags and sheets are
   absolute. `fleur-arity`: see `parse-args`. Returns `{:job {..} :help?
   bool :fleur-args [..] :warnings [..]}` (with `:help?` nothing is
   converted)."
  [doc job {:keys [args sheet mapping cwd fleur-arity]
            :or {cwd (System/getProperty "user.dir") fleur-arity (constantly nil)}}]
  (let [defs (types/schema-defs doc)
        inputs (declared-inputs doc)
        {:keys [raw fleur-args help?]} (parse-args inputs args fleur-arity)]
    (if help?
      {:help? true :fleur-args fleur-args :job job :warnings []}
      (let [warnings (atom [])
            from-sheet (when sheet
                         (let [r (sheet-columns inputs sheet mapping defs cwd)]
                           (swap! warnings into (:warnings r))
                           (:values r)))
            from-flags (flag-values inputs raw {:defs defs :cwd cwd
                                                :warn! #(swap! warnings conj %)})]
        {:job (merge job from-sheet from-flags)
         :fleur-args fleur-args
         :help? false
         :warnings @warnings}))))
