(ns fleur.staging
  "Input file handling: resolving File/Directory paths to absolute locations
   (and populating CWL File metadata), staging inputs into a working directory,
   and processing `InitialWorkDirRequirement`.

   By default CWL leaves input files where they are and refers to them by
   absolute path (so a tool running in `runtime.outdir` still finds them);
   `resolve-inputs` implements that. `stage-inputs!` additionally copies (or
   symlinks) inputs into the working directory, and `initial-work-dir!` stages
   the entries listed by `InitialWorkDirRequirement`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.data.json :as json]
            [fleur.expression :as expr]
            [fleur.runtime :as rt])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;;; ---------------------------------------------------------------------------
;;; File metadata
;;; ---------------------------------------------------------------------------

(defn- split-ext
  "Split a basename into [nameroot nameext]. The extension is the last dot and
   what follows, unless the only dot is a leading one (a dotfile)."
  [basename]
  (let [i (.lastIndexOf basename ".")]
    (if (pos? i)
      [(subs basename 0 i) (subs basename i)]
      [basename ""])))

(defn- percent-decode
  "Decode %XX escapes (UTF-8) in a URI path, leaving `+` alone."
  [^String s]
  (if (str/includes? s "%")
    (try (java.net.URLDecoder/decode (str/replace s "+" "%2B") "UTF-8")
         (catch Exception _ s))
    s))

(defn location->path
  "A local filesystem path for a CWL `location`. A location is a URI: `file://`
   URIs (and the `file:/x` form) become their path, and a relative location
   is percent-decoded (`A%3AB` -> `A:B`)."
  [s]
  (cond
    (not (string? s)) s
    (.startsWith ^String s "file:")
    (try (.getPath (java.net.URI. s))
         (catch Exception _
           (percent-decode (str/replace s #"^file:(//)?" ""))))
    :else (percent-decode s)))

(defn- strip-file-uri
  "A path string with any `file:` URI prefix decoded away."
  [s]
  (if (and (string? s) (.startsWith ^String s "file:")) (location->path s) s))

(defn path->location
  "A `file://` URI for an absolute local path (percent-encoding characters
   that are not legal in a URI path, such as spaces and `#`)."
  [path]
  (str "file://" (.getRawPath (java.net.URI. "file" nil (str path) nil))))

(defn sha1-checksum
  "CWL checksum string (`sha1$<hex>`) of a file's contents."
  [path]
  (let [md (java.security.MessageDigest/getInstance "SHA-1")
        buf (byte-array 65536)]
    (with-open [in (io/input-stream (io/file path))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (str "sha1$" (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md))))))

(defn- absolutize
  "Absolute path string for `p`, resolved against `base` when `p` is relative."
  [base p]
  (let [p (strip-file-uri p)
        f (io/file p)]
    (str (.normalize (.toPath (.getAbsoluteFile (if (.isAbsolute f) f (io/file base p))))))))

(defn file-object?
  "True if `v` is a CWL File or Directory object."
  [v]
  (and (map? v) (contains? #{"File" "Directory"} (:class v))))

(declare copy-tree!)

(defn- literal-dir
  "A fresh temporary directory for materializing File/Directory literals."
  []
  (str (Files/createTempDirectory "fleur-literal" (make-array FileAttribute 0))))

(declare resolve-file)

(defn- materialize-literal!
  "Write a File literal (`contents`, no location) or create a Directory literal
   (`listing`, no location) under a fresh temp directory, returning the object
   with its `:path` set. Directory listing entries are resolved (against
   `base-dir`) and copied in."
  [base-dir obj]
  (let [dir (literal-dir)
        bn (or (:basename obj)
               (str (if (= "File" (:class obj)) "file" "dir") "-" (System/nanoTime)))
        target (io/file dir bn)]
    (if (= "File" (:class obj))
      (do (spit target (or (:contents obj) ""))
          (assoc obj :path (.getPath target)))
      (do (.mkdirs target)
          (-> obj
              (assoc :path (.getPath target))
              (assoc :listing
                     (vec (for [entry (:listing obj)]
                            (let [e (resolve-file base-dir entry)
                                  src (io/file (:path e))
                                  dest (io/file target (or (:basename entry) (:basename e) (.getName src)))]
                              (if (.isDirectory src)
                                (copy-tree! src dest)
                                (io/copy src dest))
                              (-> e
                                  (dissoc :location :dirname)
                                  (assoc :path (.getPath dest) :basename (.getName dest))))))))))))

(defn resolve-file
  "Absolutize a File/Directory object's `:path` (or `:location`, decoding
   `file://` URIs) against `base-dir` and populate CWL metadata (location as a
   `file://` URI, basename, dirname, nameroot/nameext for Files, size when the
   file exists). File/Directory literals (`contents`/`listing` without a
   location) are materialized into a temp directory first. Recurses into
   `:secondaryFiles` and Directory `:listing`. Non-File values pass through
   unchanged."
  [base-dir obj]
  (if-not (file-object? obj)
    obj
    (let [obj (if (and (nil? (:path obj)) (nil? (:location obj))
                       (or (contains? obj :contents) (contains? obj :listing)))
                (materialize-literal! base-dir obj)
                obj)
          p (or (:path obj) (some-> (:location obj) location->path))
          abs (when p (absolutize base-dir p))
          f (when abs (io/file abs))
          bn (when f (.getName f))
          [nr ne] (if bn (split-ext bn) [nil ""])]
      (cond-> obj
        abs                     (assoc :path abs
                                       :location (path->location abs)
                                       :basename bn
                                       :dirname (some-> (.getParent f) str))
        (= "File" (:class obj)) (assoc :nameroot nr :nameext ne)
        (and f (.isFile f))     (assoc :size (.length f))
        (:secondaryFiles obj)   (update :secondaryFiles #(mapv (partial resolve-file base-dir) %))
        (:listing obj)          (update :listing #(mapv (partial resolve-file base-dir) %))))))

(defn resolve-value
  "Resolve every File/Directory in a value (scalar, array or record) to an
   absolute path with populated metadata, relative to `base`. Non-File values
   pass through."
  [base v]
  (cond
    (file-object? v) (resolve-file base v)
    (sequential? v)  (mapv #(resolve-value base %) v)
    (map? v)         (into (empty v) (map (fn [[k x]] [k (resolve-value base x)]) v))
    :else            v))

(defn resolve-inputs
  "Resolve every File/Directory in the tool's input values to an absolute path
   with populated metadata, relative to `base-dir`."
  [tool base-dir]
  (update tool :inputs
          (fn [inputs]
            (into (empty inputs)
                  (map (fn [[k input]]
                         [k (update input :value #(resolve-value base-dir %))])
                       inputs)))))

(defn resolve-provided
  "Resolve every File/Directory in a raw provided-inputs map (job values) to an
   absolute path with populated metadata, relative to `base` (the job-file
   directory). Values are keyed by input id; non-File values pass through."
  [provided base]
  (into (empty provided)
        (map (fn [[k v]] [k (resolve-value base v)]) provided)))

(def load-contents-limit
  "CWL `loadContents` applies to files 64 KiB or smaller."
  65536)

(defn load-contents
  "Read the entire contents of a UTF-8 text file for CWL `loadContents`. The file
   must be 64 KiB or smaller; a larger file raises a fatal error (CWL v1.2:
   `loadContents` must fail rather than silently truncate)."
  [path]
  (let [f   (io/file path)
        len (.length f)]
    (when (> len load-contents-limit)
      (throw (ex-info (str "loadContents: file is larger than the 64 KiB limit: "
                           path " (" len " bytes)")
                      {:path path :size len :limit load-contents-limit})))
    (slurp f :encoding "UTF-8")))

(defn- input-loads-contents?
  "True when an input spec requests `loadContents`, either at the top level
   (CWL v1.1+) or on its `inputBinding` (CWL v1.0)."
  [input]
  (boolean (or (:loadContents input)
               (get-in input [:inputBinding :loadContents]))))

(defn load-contents-inputs
  "Attach `:contents` (first 64 KiB) to each File input whose spec requests
   `loadContents`. Run after `resolve-inputs` so `:path` is absolute."
  [tool]
  (update tool :inputs
          (fn [inputs]
            (into (empty inputs)
                  (map (fn [[k input]]
                         [k (let [v (:value input)]
                              (if (and (input-loads-contents? input)
                                       (file-object? v) (:path v))
                                (assoc-in input [:value :contents] (load-contents (:path v)))
                                input))])
                       inputs)))))

;;; ---------------------------------------------------------------------------
;;; Staging into a working directory
;;; ---------------------------------------------------------------------------

(defn- copy-tree! [^java.io.File src ^java.io.File dest]
  (.mkdirs dest)
  (doseq [child (.listFiles src)]
    (let [d (io/file dest (.getName child))]
      (if (.isDirectory child)
        (copy-tree! child d)
        (io/copy child d)))))

(defn stage-file!
  "Stage a File/Directory `obj` into `target-dir`, returning the object updated
   to its new location. `:method` is `:copy` (default) or `:symlink`;
   `:entryname` overrides the staged name. secondaryFiles are staged alongside."
  ([target-dir obj] (stage-file! target-dir obj {}))
  ([target-dir obj {:keys [method entryname] :or {method :copy}}]
   (let [src (io/file (:path obj))
         name (or entryname (:basename obj) (.getName src))
         dest (io/file target-dir name)]
     (io/make-parents dest)
     (cond
       (= method :symlink)
       (do (when (.exists dest) (.delete dest))
           (Files/createSymbolicLink (.toPath dest) (.toPath src)
                                     (make-array FileAttribute 0)))
       (= "Directory" (:class obj)) (copy-tree! src dest)
       :else                        (io/copy src dest))
     (cond-> (resolve-file target-dir (assoc obj :path (.getPath dest)
                                             :location nil :basename name))
       (:secondaryFiles obj)
       (assoc :secondaryFiles
              (mapv #(stage-file! target-dir % {:method method}) (:secondaryFiles obj)))))))

(defn stage-inputs!
  "Copy (or symlink, via `:method`) every File/Directory input into
   `target-dir`, returning the tool with input values pointing at the staged
   copies. Use when a tool expects its inputs present in the working directory."
  ([tool target-dir] (stage-inputs! tool target-dir {}))
  ([tool target-dir opts]
   (let [stage (fn stage [v]
                 (cond
                   (file-object? v) (stage-file! target-dir v opts)
                   (sequential? v)  (mapv stage v)
                   :else            v))]
     (update tool :inputs
             (fn [inputs]
               (into (empty inputs)
                     (map (fn [[k input]] [k (update input :value stage)]) inputs)))))))

;;; ---------------------------------------------------------------------------
;;; InitialWorkDirRequirement
;;; ---------------------------------------------------------------------------

(defn- eval-str [v context js?]
  (if (and context (string? v)) (expr/evaluate v context {:js? js?}) v))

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

(defn py-json-dumps
  "Serialize `v` like Python's `json.dumps(v, sort_keys=True)` (as cwltool
   does for non-string InitialWorkDir entries): `, `/`: ` separators, sorted
   keys, ASCII-escaped strings."
  [v]
  (cond
    (nil? v)        "null"
    (true? v)       "true"
    (false? v)      "false"
    (string? v)     (py-json-string v)
    (keyword? v)    (py-json-string (name v))
    (integer? v)    (str v)
    (number? v)     (let [d (double v)]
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
                                  s))))
    (map? v)        (str "{"
                         (str/join ", " (for [[k x] (sort-by (comp str #(if (keyword? %) (name %) %) key) v)]
                                          (str (py-json-string (if (keyword? k) (name k) (str k)))
                                               ": " (py-json-dumps x))))
                         "}")
    (sequential? v) (str "[" (str/join ", " (map py-json-dumps v)) "]")
    :else           (py-json-string (str v))))

(defn- iwd-items
  "Evaluate an InitialWorkDirRequirement `listing` into a flat seq of items,
   each a File/Directory object or a Dirent `{:entry .. :entryname ..
   :writable ..}` whose entry is a string or a File/Directory."
  [listing context js?]
  (let [ev #(eval-str % context js?)
        flatten1 (fn [v] (cond (nil? v) [] (sequential? v) (mapcat #(if (sequential? %) % [%]) v) :else [v]))]
    (if (string? listing)
      (remove nil? (flatten1 (ev listing)))
      (mapcat
       (fn [t]
         (cond
           (and (map? t) (contains? t :entry))
           (let [entry (ev (:entry t))
                 writable (boolean (:writable t))
                 entryname (some-> (:entryname t) ev)]
             (cond
               (nil? entry) []

               (and (sequential? entry) (every? file-object? entry))
               (map #(assoc % :writable writable) entry)

               :else
               [{:entry (cond
                          (file-object? entry) entry
                          (string? entry)      entry
                          :else                (py-json-dumps entry))
                 :entryname entryname
                 :writable writable}]))

           (file-object? t) [t]

           (string? t)
           (let [v (ev t)]
             (cond
               (or (nil? v) (false? v) (and (coll? v) (empty? v))) []
               (sequential? v) v
               :else [v]))

           :else []))
       listing))))

(defn- dirent->object
  "Turn a Dirent into the File/Directory object to stage (a string entry is a
   File literal with that content)."
  [item]
  (if (contains? item :entry)
    (let [{:keys [entry entryname writable]} item]
      (if (string? entry)
        (do (when-not entryname
              (throw (ex-info "InitialWorkDir entry is missing an entryname" {:entry item})))
            {:class "File" :basename entryname :contents entry :writable writable})
        (cond-> (assoc entry :writable writable)
          entryname (assoc :basename entryname :fleur/entryname entryname))))
    item))

(defn- copy-path!
  "Copy a file or directory tree from `src` to `dest` (replacing `dest`)."
  [^java.io.File src ^java.io.File dest]
  (io/make-parents dest)
  (if (.isDirectory src)
    (copy-tree! src dest)
    (java.nio.file.Files/copy (.toPath src) (.toPath dest)
                              ^"[Ljava.nio.file.CopyOption;"
                              (into-array java.nio.file.CopyOption
                                          [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                           java.nio.file.StandardCopyOption/COPY_ATTRIBUTES]))))

(defn- stage-iwd-object!
  "Stage one File/Directory object into `outdir` under its basename (which may
   contain subdirectories). File/Directory literals are written there
   directly. Returns `[source-path staged-path]` pairs for remapping."
  [outdir obj]
  (let [name (or (:fleur/entryname obj) (:basename obj))
        literal? (and (nil? (:path obj)) (nil? (:location obj)))]
    (cond
      (and literal? (= "File" (:class obj)))
      (let [dest (io/file outdir name)]
        (io/make-parents dest)
        (spit dest (or (:contents obj) ""))
        [])

      (and literal? (= "Directory" (:class obj)))
      (let [dest (io/file outdir (or name (str "dir-" (System/nanoTime))))]
        (.mkdirs dest)
        (vec (mapcat #(stage-iwd-object! (.getPath dest) %) (:listing obj))))

      :else
      (let [resolved (resolve-file (System/getProperty "user.dir") (dissoc obj :basename))
            src (io/file (:path resolved))
            name (or name (.getName src))
            dest (io/file outdir name)]
        (when-not (.exists src)
          (throw (ex-info (str "InitialWorkDir: no such file or directory: " (:path resolved))
                          {:path (:path resolved)})))
        (when-not (= (.getCanonicalPath src) (.getCanonicalPath dest))
          (copy-path! src dest))
        (into [[(:path resolved) (.getPath dest)]]
              (mapcat (fn [sf]
                        (stage-iwd-object! (.getParent dest)
                                           (dissoc sf :basename :fleur/entryname)))
                      (:secondaryFiles obj)))))))

(defn initial-work-dir!
  "Process the tool's `InitialWorkDirRequirement` (if any), staging its
   `:listing` into `outdir` following CWL v1.2 (and cwltool): expressions may
   yield File/Directory objects, Dirents, null or arrays; a Dirent's string
   entry becomes a file of that content, any other non-File value is written
   as JSON; `entryname` may name a path in a subdirectory. Entries are copied.

   Returns a map from each staged source path to its path in `outdir`, so
   callers can point input File objects at their staged copies (see
   `remap-paths`)."
  ([tool outdir] (initial-work-dir! tool outdir nil false))
  ([tool outdir context js?]
   (if-let [req (rt/find-requirement tool "InitialWorkDirRequirement")]
     (let [items (map dirent->object (iwd-items (:listing req) context js?))]
       (doseq [item items]
         (when-not (file-object? item)
           (throw (ex-info (str "InitialWorkDir listing entry is not a File, Directory or Dirent: "
                                (pr-str item))
                           {:entry item})))
         (when-let [n (or (:fleur/entryname item) (:basename item))]
           (when (str/starts-with? (str (.normalize (.toPath (io/file n)))) "..")
             (throw (ex-info (str "InitialWorkDir entry name " (pr-str n) " cannot start with '../'")
                             {:entryname n})))))
       (into {} (mapcat #(stage-iwd-object! outdir %) items)))
     {})))

(defn remap-paths
  "Point File/Directory objects (in a value) whose path was staged (a key of
   `path-map`, from `initial-work-dir!`) at the staged copy."
  [v path-map]
  (if (empty? path-map)
    v
    (cond
      (file-object? v)
      (let [p (get path-map (:path v))]
        (cond-> v
          p (assoc :path p :location (path->location p)
                   :dirname (.getParent (io/file p)))
          (:secondaryFiles v) (update :secondaryFiles #(mapv (fn [x] (remap-paths x path-map)) %))
          (:listing v) (update :listing #(mapv (fn [x] (remap-paths x path-map)) %))))
      (sequential? v) (mapv #(remap-paths % path-map) v)
      (map? v)        (into (empty v) (map (fn [[k x]] [k (remap-paths x path-map)]) v))
      :else           v)))

;;; ---------------------------------------------------------------------------
;;; Final output object
;;; ---------------------------------------------------------------------------

(defn- dir-listing
  "Deep listing (File/Directory objects) of the directory at `path`."
  [path]
  (->> (.listFiles (io/file path))
       (sort-by #(.getName ^java.io.File %))
       (mapv (fn [^java.io.File c]
               (if (.isDirectory c)
                 {:class "Directory" :location (path->location (.getPath c))
                  :path (.getPath c) :basename (.getName c)
                  :listing (dir-listing (.getPath c))}
                 {:class "File" :location (path->location (.getPath c))
                  :path (.getPath c) :basename (.getName c)
                  :size (.length c) :checksum (sha1-checksum (.getPath c))})))))

(defn finalize-fs-object
  "Complete a File/Directory object for a final output: a `file://` location,
   basename, and for Files `size` and `checksum`; Directories get a deep
   `listing` (cwltool semantics). File `contents` are dropped, as cwltool does
   when relocating outputs. Recurses into `secondaryFiles`/`listing`."
  [obj]
  (let [p (or (:path obj) (location->path (:location obj)))
        f (when (and (string? p) (not (str/starts-with? p "_:"))) (io/file p))
        exists? (and f (.exists f))
        obj (cond-> obj
              exists? (assoc :path (.getPath f)
                             :location (path->location (.getPath f)))
              (and exists? (nil? (:basename obj))) (assoc :basename (.getName f)))]
    (case (:class obj)
      "File"
      (cond-> (dissoc obj :contents)
        (and exists? (.isFile f)) (assoc :size (.length f)
                                         :checksum (sha1-checksum (.getPath f)))
        (:secondaryFiles obj) (update :secondaryFiles #(mapv finalize-fs-object %)))

      "Directory"
      (cond
        (contains? obj :listing) (update obj :listing #(mapv finalize-fs-object %))
        (and exists? (.isDirectory f)) (assoc obj :listing (dir-listing (.getPath f)))
        :else obj)

      obj)))

(defn finalize-output
  "Walk an output value, completing every File/Directory object with
   `finalize-fs-object`."
  [v]
  (cond
    (file-object? v) (finalize-fs-object v)
    (map? v)         (into (empty v) (map (fn [[k x]] [k (finalize-output x)]) v))
    (sequential? v)  (mapv finalize-output v)
    :else            v))

(defn expand-formats
  "Expand namespace-prefixed `format` values (`edam:format_1929`) on the
   File objects in an input value using the document's `$namespaces`
   (`{\"edam\" \"http://edamontology.org/\"}`), as cwltool does for job inputs."
  [v namespaces]
  (if (empty? namespaces)
    v
    (let [expand (fn [fmt]
                   (if-let [[_ prefix rest] (and (string? fmt) (re-matches #"([^:/]+):(.*)" fmt))]
                     (if-let [base (get namespaces prefix)] (str base rest) fmt)
                     fmt))]
      (cond
        (file-object? v) (cond-> v
                           (:format v) (update :format expand)
                           (:secondaryFiles v) (update :secondaryFiles #(mapv (fn [x] (expand-formats x namespaces)) %)))
        (sequential? v)  (mapv #(expand-formats % namespaces) v)
        (map? v)         (into (empty v) (map (fn [[k x]] [k (expand-formats x namespaces)]) v))
        :else            v))))
