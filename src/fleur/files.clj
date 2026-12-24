(ns fleur.files
  "Files as values, for navigating a run (`fleur.api`): JSON, EDN, YAML/CWL
   and CSV/TSV files are parsed into data, other text is shown as text
   (gzipped text too), a binary file as a short description, a directory as a
   map of its entries."
  (:require [clj-yaml.core :as yaml]
            [clojure.core.protocols :as p]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.inputs :as in])
  (:import [java.io File InputStream]
           [java.util.zip GZIPInputStream]))

(def max-text-chars
  "At most this many characters of a text file are shown."
  (* 256 1024))

(def max-data-bytes
  "Larger files are shown as (truncated) text instead of being parsed."
  (* 8 1024 1024))

(defn file-of
  "The File for a path or `file://` URI."
  ^File [path]
  (let [s (str path)]
    (if (str/starts-with? s "file:")
      (try (io/file (java.net.URI. s))
           (catch Exception _ (io/file (str/replace-first s #"^file://" ""))))
      (io/file s))))

;;; ---------------------------------------------------------------------------
;;; Text
;;; ---------------------------------------------------------------------------

(defn- open ^InputStream [^File f]
  (let [in (io/input-stream f)]
    (if (str/ends-with? (str/lower-case (.getName f)) ".gz")
      (try (GZIPInputStream. in)
           (catch java.io.IOException _ (.close in) (io/input-stream f)))
      in)))

(defn text
  "The text of the file at `path` (decompressed if it is a `.gz`), at most
   `max-text-chars` characters; nil if there is no such file."
  [path]
  (let [f (file-of path)]
    (when (.isFile f)
      (with-open [r (io/reader (open f))]
        (let [buf (char-array max-text-chars)
              ;; a reader may return less than asked (gzip does)
              n (loop [n 0]
                  (let [k (if (< n max-text-chars) (.read r buf n (- max-text-chars n)) -1)]
                    (if (neg? k) n (recur (+ n k)))))
              s (String. buf 0 n)]
          (if (and (= n max-text-chars) (>= (.read r) 0))
            (str s "\n… (truncated at " max-text-chars " characters)")
            s))))))

(defn- binary?
  "Does the file hold a NUL byte near its start (after decompression)?"
  [^File f]
  (with-open [in (open f)]
    (let [head (.readNBytes in 8000)]
      (boolean (some zero? head)))))

;;; ---------------------------------------------------------------------------
;;; Data
;;; ---------------------------------------------------------------------------

(defn- header? [cells]
  (and (seq cells)
       (apply distinct? cells)
       (not-any? #(or (str/blank? %) (re-matches #"[-+]?[0-9.]+([eE][-+]?\d+)?" %)) cells)))

(defn- table
  "Delimited text as a vector of rows: maps by column name when the first row
   looks like a header (distinct, non-numeric names, and as many as every row
   has cells), else vectors of cells. Leading `#` comment lines are dropped; one
   with as many cells as the rows is the header."
  [text delim]
  (let [rows (map second (in/parse-delimited text delim))
        comment? #(str/starts-with? (first %) "#")
        [comments body] (split-with comment? rows)
        width (count (first body))
        named (when (and (last comments) (< 1 width) (= width (count (last comments))))
                (update (last comments) 0 str/replace-first #"^#\s*" ""))
        [header & data] (if named (cons named body) body)]
    (if (and (header? header) (every? #(= (count header) (count %)) data))
      (mapv #(apply array-map (interleave header %)) data)
      (vec (cond->> data header (cons header))))))

(defn- parser
  "The function that parses the text of a file called `name`, or nil."
  [name]
  (condp re-find (str/lower-case name)
    #"\.json$"           #(json/read-str % :key-fn keyword)
    #"\.(jsonl|ndjson)$" (fn [s] (into [] (comp (remove str/blank?) (map #(json/read-str % :key-fn keyword)))
                                       (str/split-lines s)))
    #"\.edn$"            #(edn/read-string {:default tagged-literal} %)
    #"\.(ya?ml|cwl)$"    #(yaml/parse-string %)
    #"\.csv$"            #(table % \,)
    #"\.(tsv|tab)$"      #(table % \tab)
    nil))

(defn data
  "The file at `path` parsed by its extension, as `[value]`; nil when it is not
   a data file, is too big, or does not parse."
  [path]
  (let [f (file-of path)]
    (when-let [parse (and (.isFile f) (<= (.length f) max-data-bytes) (parser (.getName f)))]
      (try [(parse (slurp f))]
           (catch Exception _ nil)))))

;;; ---------------------------------------------------------------------------
;;; Views
;;; ---------------------------------------------------------------------------

(declare view)

(defn- dir-view
  "A directory as a sorted map of entry name -> path, navigable into each
   entry."
  [^File d]
  (with-meta
    (into (sorted-map)
          (map (fn [^File f] [(str (.getName f) (when (.isDirectory f) "/")) (.getPath f)]))
          (.listFiles d))
    {`p/nav (fn [_ _ v] (view v))}))

(defn view
  "What navigating into `path` shows: a directory's entries, a data file's
   data (see `data`), another file's text (see `text`), `{:path :size
   :binary? true}` for a binary file, or nil when it does not exist."
  [path]
  (let [f (file-of path)]
    (cond
      (.isDirectory f) (dir-view f)
      (.isFile f)
      (if-let [[v] (data f)]
        (if (instance? clojure.lang.IObj v) (vary-meta v assoc ::path (.getPath f)) v)
        (if (binary? f)
          {:path (.getPath f) :size (.length f) :binary? true}
          (text f)))
      :else nil)))
