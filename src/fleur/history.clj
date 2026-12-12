(ns fleur.history
  "Persistent run history under the work directory.

   Every top-level run (see `fleur.engine/with-run`) is recorded in
   `<workdir>/.fleur/`:

     .fleur/
       runs/<run-id>/run.edn          the run record (below), rewritten at the end
       runs/<run-id>/events.jsonl     the run's lifecycle events, one JSON object
                                      per line (fleur.events; `replay` rebuilds
                                      the run's state from it)
       runs/<run-id>/inputs.json      the input object the run started with
                                      (absolute paths; a valid job file)
       runs/<run-id>/cache/<hh>/<cache-key>.edn
                                      the run's task-cache index (see `fleur.cache`)
       names/<name>                   claimed run names (empty files; makes
                                      generated names unique per work dir)

   The run id is the run's session id (a UUID). Each run also gets a friendly
   generated name (`adjective_scientist`, as in Nextflow). The run record:

     {:run-id       \"uuid\"          ; = session id
      :name         \"brave_curie\"
      :status       :running | :succeeded | :failed
      :start        <epoch ms>  :end <epoch ms>|nil
      :document     \"/abs/doc.cwl\"|nil
      :command-line [\"arg\" ...]|nil
      :cwd          \"/abs\"
      :cache-mode   :standard | :deep
      :resumed-from {:run-id … :name …}|nil
      :tasks        {:executed n :cached m}   ; at the end
      :error        \"message\"|nil}

   All writes are atomic (write a temp file in the same directory, then rename),
   so concurrent runs sharing a work directory never see torn files. The layout
   keeps everything belonging to one run under `runs/<run-id>/`, so pruning old
   runs (a later `fleur clean`) is a matter of deleting directories."
  (:require [clojure.edn :as edn]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import [java.io File]
           [java.nio.file Files StandardCopyOption FileAlreadyExistsException]
           [java.nio.file.attribute FileAttribute]))

;;; ---------------------------------------------------------------------------
;;; Layout + atomic I/O
;;; ---------------------------------------------------------------------------

(defn fleur-dir
  "`<workdir>/.fleur`."
  ^File [workdir]
  (io/file workdir ".fleur"))

(defn runs-dir ^File [workdir] (io/file (fleur-dir workdir) "runs"))

(defn run-dir
  "The directory holding everything recorded for run `run-id`."
  ^File [workdir run-id]
  (io/file (runs-dir workdir) (str run-id)))

(defn- run-file ^File [workdir run-id]
  (io/file (run-dir workdir run-id) "run.edn"))

(defn write-atomic!
  "Write string `s` to file `f` atomically: write a temp file in the same
   directory, then rename it over `f` (creating parent directories)."
  [f ^String s]
  (let [f (io/file f)
        dir (.getParentFile (.getAbsoluteFile f))]
    (.mkdirs dir)
    (let [tmp (Files/createTempFile (.toPath dir) (str "." (.getName f) ".") ".tmp"
                                    (make-array FileAttribute 0))]
      (try
        (spit (.toFile tmp) s)
        (try
          (Files/move tmp (.toPath f) (into-array [StandardCopyOption/ATOMIC_MOVE
                                                   StandardCopyOption/REPLACE_EXISTING]))
          (catch java.nio.file.AtomicMoveNotSupportedException _
            (Files/move tmp (.toPath f) (into-array [StandardCopyOption/REPLACE_EXISTING]))))
        (finally (Files/deleteIfExists tmp))))
    f))

(defn write-edn!
  "Pretty-print `data` as EDN into `f`, atomically."
  [f data]
  (write-atomic! f (with-out-str (pp/pprint data))))

(defn read-edn
  "Read the EDN file `f`, or nil when it is missing or unreadable."
  [f]
  (let [f (io/file f)]
    (when (.isFile f)
      (try (edn/read-string (slurp f)) (catch Exception _ nil)))))

;;; ---------------------------------------------------------------------------
;;; Names
;;; ---------------------------------------------------------------------------

(def ^:private adjectives
  ["admiring" "agile" "amazing" "angry" "astonishing" "awesome" "berserk"
   "boring" "brave" "busy" "calm" "chaotic" "cheeky" "clever" "compassionate"
   "condescending" "cranky" "crazy" "curious" "deadly" "determined" "distracted"
   "dreamy" "drunk" "eager" "ecstatic" "elated" "elegant" "evil" "exotic"
   "fabulous" "fervent" "festering" "focused" "friendly" "furious" "gigantic"
   "goofy" "grave" "happy" "hopeful" "hungry" "infallible" "intergalactic"
   "jolly" "jovial" "kickass" "lethal" "lonely" "loving" "mad" "magical"
   "maniac" "marvelous" "mighty" "modest" "nasty" "naughty" "nauseous" "nice"
   "nostalgic" "peaceful" "pedantic" "pensive" "prickly" "reverent" "romantic"
   "sad" "serene" "sharp" "shrivelled" "sick" "silly" "sleepy" "small"
   "special" "stoic" "stupefied" "suspicious" "tender" "thirsty" "tiny"
   "trusting" "voluminous" "wise" "zen"])

(def ^:private scientists
  ["agnesi" "albattani" "almeida" "archimedes" "ardinghelli" "babbage" "banach"
   "bardeen" "bartik" "bell" "blackwell" "bohr" "borg" "bose" "brahmagupta"
   "brown" "carson" "cori" "crick" "curie" "darwin" "davinci" "dijkstra"
   "einstein" "elion" "engelbart" "euclid" "euler" "faraday" "fermat" "fermi"
   "feynman" "franklin" "galileo" "gates" "goldberg" "goodall" "hawking"
   "heisenberg" "hodgkin" "hopper" "hypatia" "jang" "jennings" "kalam"
   "keller" "kepler" "khorana" "kilby" "knuth" "lalande" "lamarck" "leakey"
   "leavitt" "lovelace" "lumiere" "mayer" "mcclintock" "meitner" "mendel"
   "minsky" "mirzakhani" "morse" "newton" "nobel" "noether" "pare" "pasteur"
   "payne" "perlman" "pike" "poincare" "ptolemy" "raman" "ramanujan" "ritchie"
   "rosalind" "sanger" "shannon" "sinoussi" "stallman" "swanson" "tesla"
   "thompson" "torvalds" "turing" "varahamihira" "volhard" "wescoff" "wilson"
   "wing" "wozniak" "wright" "yalow" "yonath"])

(defn generate-name
  "A random friendly run name, `adjective_scientist`."
  []
  (str (rand-nth adjectives) "_" (rand-nth scientists)))

(defn- claim-name!
  "Claim a run name unique within `workdir` (atomically, via an empty file under
   `.fleur/names/`). Falls back to a numbered suffix after many collisions."
  [workdir]
  (let [dir (io/file (fleur-dir workdir) "names")]
    (.mkdirs dir)
    (loop [i 0]
      (let [n (cond-> (generate-name) (>= i 50) (str "_" (inc (rand-int 100000))))]
        (if (try (Files/createFile (.toPath (io/file dir n)) (make-array FileAttribute 0)) true
                 (catch FileAlreadyExistsException _ false))
          n
          (recur (inc i)))))))

;;; ---------------------------------------------------------------------------
;;; Runs
;;; ---------------------------------------------------------------------------

(defn read-run
  "The run record of `run-id` in `workdir`, or nil."
  [workdir run-id]
  (read-edn (run-file workdir run-id)))

(defn list-runs
  "Every recorded run in `workdir`, oldest first (by start time)."
  [workdir]
  (->> (.listFiles (runs-dir workdir))
       (keep (fn [^File d] (when (.isDirectory d) (read-edn (io/file d "run.edn")))))
       (sort-by (juxt :start :run-id))))

(defn find-run
  "Find a previous run in `workdir`. `ref` true/nil = the most recently started
   run; a string matches a run name, a run (session) id, or a unique id prefix.
   `exclude` (a run id) is never returned. Returns the run record or nil."
  ([workdir ref] (find-run workdir ref nil))
  ([workdir ref exclude]
   (let [runs (remove #(= exclude (:run-id %)) (list-runs workdir))]
     (if (or (nil? ref) (true? ref))
       (last runs)
       (let [ref (str ref)]
         (or (last (filter #(= ref (:name %)) runs))
             (first (filter #(= ref (:run-id %)) runs))
             (let [ms (filter #(str/starts-with? (str (:run-id %)) ref) runs)]
               (when (= 1 (count ms)) (first ms)))))))))

(defn start-run!
  "Record the start of a run: claim a name, write `run.edn` with status
   `:running`. `info` supplies `:run-id` (required) and optional `:document`,
   `:command-line`, `:cache-mode`, `:resumed-from`. Returns the record."
  [workdir info]
  (let [rec (merge {:name (claim-name! workdir)
                    :status :running
                    :start (System/currentTimeMillis)
                    :end nil
                    :cwd (System/getProperty "user.dir")}
                   info)]
    (write-edn! (run-file workdir (:run-id rec)) rec)
    rec))

(defn- absolute-paths
  "`v` with the relative `path`/`location` of every File/Directory made
   absolute against `base` (URLs are left alone)."
  [v base]
  (walk/postwalk
   (fn [x]
     (if (and (map? x) (#{"File" "Directory"} (some-> (or (:class x) (get x "class")) name)))
       (reduce (fn [m k]
                 (let [p (get m k)]
                   (if (and (string? p) (not (re-find #"^[A-Za-z][A-Za-z0-9+.-]*:" p))
                            (not (.isAbsolute (io/file p))))
                     (assoc m k (.getPath (.getCanonicalFile (io/file base p))))
                     m)))
               x
               [:path :location "path" "location"])
       x))
   v))

(defn events-file
  "`runs/<run-id>/events.jsonl`: the run's lifecycle events (`fleur.events`)."
  ^File [workdir run-id]
  (io/file (run-dir workdir run-id) "events.jsonl"))

(defn inputs-file
  "`runs/<run-id>/inputs.json`: the input object a run was started with."
  ^File [workdir run-id]
  (io/file (run-dir workdir run-id) "inputs.json"))

(defn outputs-file
  "`runs/<run-id>/outputs.json`: the output object of a run that succeeded,
   as the CLI wrote it."
  ^File [workdir run-id]
  (io/file (run-dir workdir run-id) "outputs.json"))

(defn write-outputs!
  "Record the output object (rendered JSON text `json`) of run `run-id` as
   `outputs.json`, so it survives later runs overwriting the CLI's file."
  [workdir run-id json]
  (write-atomic! (outputs-file workdir run-id) json))

(defn write-inputs!
  "Record the input object of run `run-id` as `inputs.json` (File paths made
   absolute against `base`), so a run started from flags or a samplesheet can
   be reproduced exactly: `cwl-runner doc.cwl .fleur/runs/<id>/inputs.json`."
  [workdir run-id inputs base]
  (write-atomic! (inputs-file workdir run-id)
                 (with-out-str
                   (json/pprint (absolute-paths inputs base) :escape-slash false))))

(defn finish-run!
  "Rewrite the run record with its final `status` (`:succeeded`/`:failed`), end
   time and `extra` keys (e.g. `:tasks`, `:error`). Returns the record."
  [workdir rec status extra]
  (let [rec (merge rec {:status status :end (System/currentTimeMillis)} extra)]
    (write-edn! (run-file workdir (:run-id rec)) rec)
    rec))
