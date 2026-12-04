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
   `base-dir`) and copied in. `dir` (default: a fresh temp directory) is
   where the literal is created."
  ([base-dir obj] (materialize-literal! base-dir obj (literal-dir)))
  ([base-dir obj dir]
  (let [bn (or (:basename obj)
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
                                  (assoc :path (.getPath dest) :basename (.getName dest)))))))))))))

(defn materialize-output-literals!
  "Write the File literals (`contents`, no location/path) and Directory
   literals (`listing`, no location/path) found in an output value into
   `outdir` (default: a fresh temp dir; the engine publishes final outputs
   into `--outdir`), as cwltool does for ExpressionTool results, returning the
   value with their paths set. Relative listing entries resolve against
   `base-dir`."
  ([v base-dir] (materialize-output-literals! v (literal-dir) base-dir))
  ([v outdir base-dir]
  (cond
    (and (map? v) (#{"File" "Directory"} (some-> (:class v) name)))
    (if (and (nil? (:path v)) (nil? (:location v))
             (or (contains? v :contents) (contains? v :listing)))
      (materialize-literal! base-dir v (doto (io/file outdir) .mkdirs))
      v)
    (map? v)        (into (empty v) (map (fn [[k x]] [k (materialize-output-literals! x outdir base-dir)]) v))
    (sequential? v) (mapv #(materialize-output-literals! % outdir base-dir) v)
    :else           v)))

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
          ;; an explicit basename (e.g. a File renamed by an expression, or a
          ;; secondary Directory staged under another name) is kept: the file
          ;; is staged under it (see `stage-renamed-inputs!`)
          given (let [b (:basename obj)] (when (and (string? b) (seq b) (not (str/includes? b "/"))) b))
          bn (when f (or given (.getName f)))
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

(defn load-contents-value
  "Attach `:contents` to a File value (or to each File of an array value) for
   CWL `loadContents`; other values pass through. Files that already carry
   `:contents` are left alone. `:path` must be absolute."
  [v]
  (cond
    (and (file-object? v) (:path v) (not (contains? v :contents)))
    (assoc v :contents (load-contents (:path v)))
    (sequential? v) (mapv load-contents-value v)
    :else v))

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

(defn- parent-path [p] (some-> (io/file p) .getParent))

(defn needs-staging?
  "True when a File/Directory input cannot be used in place: it is named
   differently from its file on disk (`basename` was set, e.g. by an
   ExpressionTool), or one of its secondaryFiles is not a sibling of the
   primary with that secondary's basename (secondaryFiles from another
   directory, renamed secondary Directories, ...). Tools expect secondaryFiles
   beside the primary (`$(inputs.f.dirname)/...`)."
  [obj]
  (let [p (:path obj)]
    (boolean
     (and (file-object? obj) p
          (or (not= (:basename obj) (.getName (io/file p)))
              (some (fn [sf]
                      (and (file-object? sf) (:path sf)
                           (or (not= (parent-path (:path sf)) (parent-path p))
                               (not= (:basename sf) (.getName (io/file (:path sf)))))))
                    (:secondaryFiles obj)))))))

(defn- link!
  "Symlink `dest` to `src` (replacing an existing entry)."
  [^java.io.File dest ^java.io.File src]
  (io/make-parents dest)
  (Files/deleteIfExists (.toPath dest))
  (Files/createSymbolicLink (.toPath dest) (.toPath (.getAbsoluteFile src))
                            (make-array FileAttribute 0)))

(defn- stage-beside!
  "Symlink File/Directory `obj` and its secondaryFiles into the directory
   `dir` under their basenames, returning the object pointing there."
  [dir obj]
  (let [place (fn [o]
                (if (and (file-object? o) (:path o))
                  (let [dest (io/file dir (:basename o))]
                    (when-not (.exists (io/file (:path o)))
                      (throw (ex-info (str "Input " (name (:class o)) " does not exist: " (:path o))
                                      {:path (:path o)})))
                    (link! dest (io/file (:path o)))
                    (assoc o :path (.getPath dest)
                           :location (path->location (.getPath dest))
                           :dirname (str dir)))
                  o))]
    (cond-> (place obj)
      (:secondaryFiles obj) (update :secondaryFiles #(mapv place %)))))

(defn stage-renamed-inputs!
  "Stage the input Files/Directories that `needs-staging?` (renamed, or with
   secondaryFiles that are not their siblings) into `inputs-dir`, each in its
   own subdirectory (`<inputs-dir>/<n>/`) as symlinks named by basename, with
   its secondaryFiles beside it (cwltool's layout). Other inputs stay where
   they are. Returns the tool with the staged inputs pointing at their links."
  [tool inputs-dir]
  (let [n (atom -1)
        stage (fn stage [v]
                (cond
                  (needs-staging? v) (stage-beside! (io/file inputs-dir (str (swap! n inc))) v)
                  (file-object? v)   v
                  (sequential? v)    (mapv stage v)
                  (map? v)           (into (empty v) (map (fn [[k x]] [k (stage x)]) v))
                  :else              v))]
    (update tool :inputs
            (fn [inputs]
              (into (empty inputs)
                    (map (fn [[k input]] [k (update input :value stage)]) inputs))))))

;;; ---------------------------------------------------------------------------
;;; InitialWorkDirRequirement
;;; ---------------------------------------------------------------------------

(defn- eval-str [v context js?]
  (if (and context (string? v)) (expr/evaluate v context {:js? js?}) v))

(defn- iwd-items
  "Evaluate an InitialWorkDirRequirement `listing` into a flat seq of items,
   each a File/Directory object or a Dirent `{:entry .. :entryname ..
   :writable ..}` whose entry is a string or a File/Directory."
  [listing context js?]
  (let [ev #(eval-str % context js?)
        ev-entry #(if (and context (string? %))
                    (expr/evaluate % context {:js? js? :strip-whitespace? false})
                    %)
        flatten1 (fn [v] (cond (nil? v) [] (sequential? v) (mapcat #(if (sequential? %) % [%]) v) :else [v]))]
    (if (string? listing)
      (remove nil? (flatten1 (ev listing)))
      (mapcat
       (fn [t]
         (cond
           (and (map? t) (contains? t :entry))
           (let [entry (ev-entry (:entry t))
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
                          :else                (expr/py-json-dumps entry))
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
   directly. With `inplace?` (InplaceUpdateRequirement), a `writable` entry is
   symlinked to the original instead of copied, so the tool modifies it in
   place. Returns `[source-path staged-path]` pairs for remapping."
  [outdir obj & [inplace?]]
  (let [name (or (:fleur/entryname obj) (:basename obj))
        literal? (and (nil? (:path obj)) (nil? (:location obj)))]
    (cond
      (and literal? (= "File" (:class obj)))
      (let [dest (java.io.File. (str outdir) (str name))]
        (io/make-parents dest)
        (spit dest (or (:contents obj) ""))
        [])

      (and literal? (= "Directory" (:class obj)))
      (let [dest (java.io.File. (str outdir) (str (or name (str "dir-" (System/nanoTime)))))]
        (.mkdirs dest)
        (vec (mapcat #(stage-iwd-object! (.getPath dest) %) (:listing obj))))

      :else
      (let [resolved (resolve-file (System/getProperty "user.dir") (dissoc obj :basename))
            src (io/file (:path resolved))
            name (or name (.getName src))
            dest (java.io.File. (str outdir) (str name))]
        (when-not (.exists src)
          (throw (ex-info (str "InitialWorkDir: no such file or directory: " (:path resolved))
                          {:path (:path resolved)})))
        (when-not (= (.getCanonicalPath src) (.getCanonicalPath dest))
          (if (and inplace? (:writable obj))
            (link! dest src)
            (copy-path! src dest)))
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

   With InplaceUpdateRequirement, `writable` entries are symlinked to the
   original rather than copied.

   An absolute `entryname` (only meaningful inside a container required by
   the tool) is staged under `absolute-root` at that path, and is an error
   without one; the result's
   metadata `:fleur/absolute-entries` lists them as `{:host staged-path
   :container entryname :writable bool}` so the container can mount them.

   Returns a map from each staged source path to its path in `outdir`, so
   callers can point input File objects at their staged copies (see
   `remap-paths`)."
  ([tool outdir] (initial-work-dir! tool outdir nil false))
  ([tool outdir context js?] (initial-work-dir! tool outdir context js? nil))
  ([tool outdir context js? absolute-root]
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
       (let [inplace? (boolean (:inplaceUpdate (rt/find-requirement tool "InplaceUpdateRequirement")))
             entry-name #(or (:fleur/entryname %) (:basename %))
             absolute? #(some-> (entry-name %) (str/starts-with? "/"))
             abs-root absolute-root
             _ (when-let [a (and (nil? abs-root) (first (filter absolute? items)))]
                 (throw (ex-info (str "InitialWorkDir entry name " (pr-str (entry-name a))
                                      " is an absolute path: only allowed when DockerRequirement"
                                      " is in the requirements (not hints)")
                                 {:entryname (entry-name a)})))
             absolute (vec (for [item items :when (absolute? item)]
                             {:host (.getPath (java.io.File. (str abs-root) (str (entry-name item))))
                              :container (entry-name item)
                              :writable (boolean (:writable item))}))]
         (with-meta
           (into {} (mapcat #(stage-iwd-object! (if (absolute? %) abs-root outdir) % inplace?) items))
           {:fleur/absolute-entries absolute})))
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
