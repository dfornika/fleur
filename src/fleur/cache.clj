(ns fleur.cache
  "Task caching for `--resume`.

   After a task succeeds, `record!` writes its bound outputs to the task dir
   (`.outputs.edn`, together with the identity — size + mtime — of every output
   file) and adds an entry to the current run's cache index,
   `<workdir>/.fleur/runs/<run-id>/cache/<hh>/<cache-key>.edn → task dir`
   (see `fleur.history` for the layout).

   On a resumed run, `lookup` consults the index of the run being resumed. An
   entry is a hit only if the task dir still holds a success `.exitcode`, its
   `.outputs.edn` matches the cache key, and every recorded output file still
   exists with the same size and mtime (directories: still exist). A hit is also
   recorded into the current run's index, so resuming a resumed run still sees
   every task. Entries are written only after a task completed, so a task still
   running elsewhere is never reused.

   The cache key itself is computed by `fleur.task` (`full-key`); this namespace
   also provides the file-content hashing used for `--cache=deep`
   (`content-hash`, memoized per (path, size, mtime)) and directory-tree
   identities."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.history :as hist]
            [fleur.workdir :as wd])
  (:import [java.io File FileInputStream]
           [java.nio.file Files LinkOption]
           [java.security MessageDigest]))

(def format-version
  "Version of the cache-key/record format. Bump it whenever the key's contents
   or the record layout change, so old cache entries stop matching."
  1)

(def cache-modes
  "`:standard` identifies input files by path + size + mtime; `:deep` by
   content (SHA-256)."
  #{:standard :deep})

;;; ---------------------------------------------------------------------------
;;; Content hashing
;;; ---------------------------------------------------------------------------

(defn- hex [^bytes bs]
  (let [sb (StringBuilder.)]
    (doseq [b bs] (.append sb (format "%02x" (bit-and b 0xff))))
    (str sb)))

(defn sha256-stream
  "SHA-256 hex of the bytes of file `f`, streamed in 1 MiB chunks."
  [f]
  (let [md (MessageDigest/getInstance "SHA-256")
        buf (byte-array (* 1024 1024))]
    (with-open [in (FileInputStream. (io/file f))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (hex (.digest md))))

(defonce ^:private content-hashes (atom {}))

(defn content-hash
  "SHA-256 of the content of the regular file at `path`, memoized per
   (canonical path, size, mtime) so a file shared by many tasks of a run is
   read once."
  [path]
  (let [f (.getCanonicalFile (io/file path))
        k [(.getPath f) (.length f) (.lastModified f)]]
    (or (get @content-hashes k)
        (let [h (sha256-stream f)]
          (swap! content-hashes (fn [m] (assoc (if (> (count m) 100000) {} m) k h)))
          h))))

(defn- symlink? [^File f]
  (Files/isSymbolicLink (.toPath f)))

(defn tree-identity
  "Identity of the directory tree under `dir`: a sorted vector with one entry
   per descendant `[relative-path kind & id]` where a file's id is
   `[size mtime]` (`:standard`) or its content hash (`:deep`), and a symlink's
   is its target. `file-id` (optional) overrides how a regular file is
   identified (it gets the File and the relative path)."
  ([dir mode] (tree-identity dir mode nil))
  ([dir mode file-id]
   (let [root (io/file dir)
         base (.toPath root)]
     (if-not (.isDirectory root)
       []
       (->> (file-seq root)
            rest
            (map (fn [^File f]
                   (let [rel (str (.relativize base (.toPath f)))]
                     (cond
                       (symlink? f)     [rel "link" (str (Files/readSymbolicLink (.toPath f)))
                                         (when (.isFile f)
                                           (if (= mode :deep) (content-hash f) [(.length f) (.lastModified f)]))]
                       (.isDirectory f) [rel "dir"]
                       file-id          [rel "file" (file-id f rel)]
                       (= mode :deep)   [rel "file" (content-hash f)]
                       :else            [rel "file" (.length f) (.lastModified f)]))))
            (sort-by first)
            vec)))))

;;; ---------------------------------------------------------------------------
;;; Output records
;;; ---------------------------------------------------------------------------

(defn- strip-file-uri [s]
  (if (and (string? s) (str/starts-with? s "file://")) (subs s (count "file://")) s))

(defn- file-object? [v]
  (and (map? v) (contains? #{"File" "Directory"} (:class v))))

(defn output-paths
  "Every on-disk path referenced by File/Directory objects in `outputs`
   (including secondaryFiles and Directory listings)."
  [outputs]
  (let [acc (transient [])]
    (letfn [(walk [v]
              (cond
                (file-object? v)
                (do (when-let [p (or (:path v) (strip-file-uri (:location v)))]
                      (when-not (str/starts-with? (str p) "_:")
                        (conj! acc (str p))))
                    (run! walk (:secondaryFiles v))
                    (run! walk (:listing v)))
                (map? v)        (run! walk (vals v))
                (sequential? v) (run! walk v)))]
      (walk outputs))
    (vec (distinct (persistent! acc)))))

(defn- path-identity [p]
  (let [f (io/file p)]
    (cond
      (.isDirectory f) {:dir? true}
      (.isFile f)      {:size (.length f) :mtime (.lastModified f)}
      :else            nil)))

(defn- unchanged? [[p id]]
  (let [now (path-identity p)]
    (and (some? now) (= id now))))

(declare index!)

(defn record!
  "Record a successful `task`'s bound `outputs`: write `.outputs.edn` into its
   dir and index it under its `:cache-key` for the run `run-id`. Skipped (nil)
   when the outputs don't round-trip through EDN or reference missing files.
   Returns the record."
  [workdir run-id task outputs exit]
  (let [paths (output-paths outputs)
        ids (into {} (map (fn [p] [p (path-identity p)]) paths))
        rec {:format format-version
             :cache-key (:cache-key task)
             :label (:label task)
             :dir (:dir task)
             :exit exit
             :success-codes (:success-codes task)
             :outputs outputs
             :files ids
             :recorded (System/currentTimeMillis)}
        s (pr-str rec)]
    (when (and (every? some? (vals ids))
               (= rec (try (edn/read-string s) (catch Exception _ nil))))
      (hist/write-atomic! (wd/path (:dir task) :outputs) s)
      (index! workdir run-id (:cache-key task) (:dir task))
      rec)))

(defn- index-file ^File [workdir run-id cache-key]
  (io/file (hist/run-dir workdir run-id) "cache" (subs cache-key 0 2) (str cache-key ".edn")))

(defn index!
  "Point `cache-key` at task directory `dir` in run `run-id`'s cache index."
  [workdir run-id cache-key dir]
  (hist/write-edn! (index-file workdir run-id cache-key) {:cache-key cache-key :dir dir}))

(defn valid-record
  "The `.outputs.edn` record in task directory `dir` if it is a reusable cache
   entry for `cache-key`: matching key and format, a success `.exitcode`, and
   every recorded output file unchanged (size + mtime; directories exist).
   Otherwise nil."
  [dir cache-key]
  (let [rec (hist/read-edn (wd/path dir :outputs))
        exit (wd/read-exitcode dir)]
    (when (and rec
               (= format-version (:format rec))
               (= cache-key (:cache-key rec))
               (some? exit)
               (contains? (set (:success-codes rec)) exit)
               (every? unchanged? (:files rec)))
      rec)))

(defn lookup
  "Look `cache-key` up in the cache index of run `run-id`. Returns the valid
   record (see `valid-record`) or nil."
  [workdir run-id cache-key]
  (when (and run-id cache-key)
    (when-let [{:keys [dir]} (hist/read-edn (index-file workdir run-id cache-key))]
      (valid-record dir cache-key))))
