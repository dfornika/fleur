(ns fleur.config
  "Run configuration: YAML config files with named profiles, in the spirit of
   `nextflow.config`. See `docs/config.md` for the user-facing reference.

   Sources, lowest precedence first (later ones override earlier ones):

     1. `~/.config/fleur/config.yml` or `~/.fleur/config.yml` (user defaults;
        `$XDG_CONFIG_HOME`/`$FLEUR_HOME` respected)
     2. `./fleur.yml`                   (project config, current directory)
     3. each `-c/--config FILE`, in order
     4. the profiles selected with `-p/--profile a,b` (applied in that order,
        on top of the merged base; a profile may be defined in any source)
     5. CLI flags (applied by `fleur.main`)

   A config is a map (YAML) with these sections (all optional):

     executor:  local | slurm
     workdir:   path                 # task work directory root
     cache:     standard | deep
     local:     {maxCores, maxRam}
     slurm:     {partition, account, qos, clusterOptions, queueSize,
                 submitRateLimit, pollInterval, exitcodeReadTimeout,
                 jobNamePrefix, user, commands: {sbatch, squeue, sacct,
                 scancel, scontrol}}
     container: {engine: docker|apptainer|singularity|none,
                 apptainer: {binary, cacheDir, runOptions, containall, noEval,
                             cleanenv, binds, network, nv, pullRetries,
                             pullTimeout, dockerDaemonFallback}}
     retry:     {maxRetries, retryOn, memoryFactor, timeFactor, maxMemory,
                 maxTime}
     steps:     {<glob>: {cpus, mem, time, gpus, partition, account, qos,
                          clusterOptions, maxRetries, retryOn, tag}}
     profiles:  {<name>: <any of the above>}

   `load` reads, merges and validates; it returns the *normalized* config:
   keyword keys (as spelled in YAML), sizes in MiB, durations in seconds,
   `steps` as an ordered vector of `[glob settings]`. Validation collects every
   problem (unknown keys with a did-you-mean hint, bad values) and throws one
   `ex-info` listing them, each prefixed by the source file and key path."
  (:require [clj-yaml.core :as yaml]
            [flatland.ordered.map :refer [ordered-map]]
            [clojure.java.io :as io]
            [clojure.string :as str]))

;;; ---------------------------------------------------------------------------
;;; Value parsers (sizes, durations, rates)
;;; ---------------------------------------------------------------------------

(def ^:private size-units
  {"" 1.0 "b" (/ 1.0 1024 1024)
   "k" (/ 1.0 1024) "kb" (/ 1.0 1024) "kib" (/ 1.0 1024)
   "m" 1.0 "mb" 1.0 "mib" 1.0
   "g" 1024.0 "gb" 1024.0 "gib" 1024.0
   "t" (* 1024.0 1024) "tb" (* 1024.0 1024) "tib" (* 1024.0 1024)})

(defn parse-size
  "A memory size in MiB (a long, rounded up). Accepts a number (MiB) or a
   string like `512M`, `32G`, `1.5 GB`, `64GiB`, `2T` (binary units: 1G = 1024
   MiB). Returns nil if `v` is not a valid size."
  [v]
  (cond
    (and (number? v) (pos? v)) (long (Math/ceil (double v)))
    (string? v)
    (when-let [[_ n u] (re-matches #"(?i)\s*([0-9]*\.?[0-9]+)\s*([a-z]*)\s*" v)]
      (when-let [f (size-units (str/lower-case u))]
        (let [x (* (Double/parseDouble n) f)]
          (when (pos? x) (long (Math/ceil x))))))
    :else nil))

(def ^:private duration-units
  {"ms" 0.001 "s" 1 "sec" 1 "secs" 1 "second" 1 "seconds" 1
   "m" 60 "min" 60 "mins" 60 "minute" 60 "minutes" 60
   "h" 3600 "hr" 3600 "hrs" 3600 "hour" 3600 "hours" 3600
   "d" 86400 "day" 86400 "days" 86400})

(defn parse-duration
  "A duration in seconds (a double). Accepts a number (seconds), a string with
   units (`90s`, `30m`, `4h`, `1d`, `2h30m`, `1.5h`, `500ms`) or a SLURM-style
   clock (`HH:MM:SS`, `MM:SS`, `D-HH:MM:SS`). Returns nil if invalid."
  [v]
  (cond
    (and (number? v) (>= v 0)) (double v)
    (string? v)
    (let [s (str/trim (str/lower-case v))]
      (or
       ;; [D-]HH:MM:SS / MM:SS
       (when-let [[_ d a b c] (re-matches #"(?:(\d+)-)?(\d+):(\d+)(?::(\d+))?" s)]
         (let [n #(if % (Long/parseLong %) 0)
               [h m sec] (if c [(n a) (n b) (n c)] [0 (n a) (n b)])]
           (double (+ (* 86400 (n d)) (* 3600 h) (* 60 m) sec))))
       ;; 2h30m, 1.5h, 90 s
       (let [parts (re-seq #"([0-9]*\.?[0-9]+)\s*([a-z]+)" s)]
         (when (and (seq parts)
                    (= (str/replace s #"\s+" "")
                       (apply str (map (fn [[m]] (str/replace m #"\s+" "")) parts)))
                    (every? (fn [[_ _ u]] (duration-units u)) parts))
           (reduce + (map (fn [[_ n u]] (* (Double/parseDouble n) (duration-units u))) parts))))))
    :else nil))

(defn parse-rate
  "A submission rate limit `{:n count :per-secs seconds}`. Accepts a number
   (per second) or `N/duration`, e.g. `10/1s`, `50/2min`, `100/1h`, `5/s`.
   Returns nil if invalid."
  [v]
  (cond
    (and (number? v) (pos? v)) {:n (double v) :per-secs 1.0}
    (string? v)
    (when-let [[_ n d] (re-matches #"\s*([0-9]*\.?[0-9]+)\s*/\s*(.+)" v)]
      (let [d (str/trim d)
            secs (parse-duration (if (re-matches #"[a-zA-Z]+" d) (str "1" d) d))
            n (Double/parseDouble n)]
        (when (and secs (pos? secs) (pos? n)) {:n n :per-secs secs})))
    :else nil))

;;; ---------------------------------------------------------------------------
;;; Schema
;;; ---------------------------------------------------------------------------

(defn- strings
  "A string or list of strings, normalized to a vector; shell-like splitting of
   a single string on whitespace when `split?`."
  [v split?]
  (cond
    (string? v) (if split? (vec (remove str/blank? (str/split (str/trim v) #"\s+"))) [v])
    (and (sequential? v) (every? string? v)) (vec v)
    :else ::invalid))

(def ^:private retry-conditions
  #{"oom" "timeout" "node_fail" "preempted" "killed" "any"})

(defn- retry-on
  "Normalize a `retryOn` value: a list of exit codes (ints) and/or condition
   names (oom, timeout, node_fail, preempted, killed, any)."
  [v]
  (let [items (if (sequential? v) v [v])
        norm (fn [x]
               (cond
                 (integer? x) (long x)
                 (and (string? x) (re-matches #"\d+" x)) (Long/parseLong x)
                 (and (string? x) (retry-conditions (str/lower-case x))) (keyword (str/lower-case x))
                 :else ::invalid))
        out (mapv norm items)]
    (if (some #{::invalid} out) ::invalid out)))

(def ^:private value-types
  "type -> [parse-fn description]. parse-fn returns the normalized value or
   nil/::invalid."
  {:string    [#(when (string? %) %) "a string"]
   :path      [#(when (string? %) %) "a path (string)"]
   :bool      [#(when (boolean? %) %) "true or false"]
   :pos-int   [#(when (and (integer? %) (pos? %)) (long %)) "a positive integer"]
   :nat-int   [#(when (and (integer? %) (>= % 0)) (long %)) "a non-negative integer"]
   :pos-num   [#(when (and (number? %) (pos? %)) %) "a positive number"]
   :factor    [#(when (and (number? %) (>= % 1)) (double %)) "a number >= 1"]
   :size      [parse-size "a memory size such as 512M, 32G or a number of MiB"]
   :duration  [parse-duration "a duration such as 30s, 10m, 4h, 1d, 2h30m or HH:MM:SS"]
   :rate      [parse-rate "a rate such as 10/1s, 50/2min or a number per second"]
   :args      [#(strings % true) "a string or a list of strings"]
   :strings   [#(strings % false) "a list of strings"]
   :command   [#(strings % true) "a command: a string or a list of strings"]
   :retry-on  [retry-on (str "a list of exit codes and/or "
                             (str/join ", " (sort retry-conditions)))]})

(defn- one-of [& vs] [:enum (set vs)])

(def ^:private step-schema
  {:cpus :pos-int :mem :size :time :duration :gpus :nat-int
   :partition :string :account :string :qos :string :clusterOptions :args
   :maxRetries :nat-int :retryOn :retry-on :tag :string})

(def ^:private section-schema
  {:executor  (one-of "local" "slurm")
   :workdir   :path
   :cache     (one-of "standard" "deep")
   :local     {:maxCores :pos-int :maxRam :size}
   :slurm     {:partition :string :account :string :qos :string
               :clusterOptions :args
               :queueSize :pos-int
               :submitRateLimit :rate
               :pollInterval :duration
               :exitcodeReadTimeout :duration
               :jobNamePrefix :string
               :user :string
               :commands {:sbatch :command :squeue :command :sacct :command
                          :scancel :command :scontrol :command :sinfo :command}}
   :container {:engine (one-of "docker" "apptainer" "singularity" "none")
               :apptainer {:binary :string
                           :cacheDir :path
                           :runOptions :args
                           :containall :bool
                           :cleanenv :bool
                           :noEval :bool
                           :binds :strings
                           :network (one-of "isolate" "host")
                           :nv (one-of "auto" "always" "never")
                           :pullRetries :nat-int
                           :pullTimeout :duration
                           :dockerDaemonFallback :bool}}
   :retry     {:maxRetries :nat-int :retryOn :retry-on
               :memoryFactor :factor :timeFactor :factor
               :maxMemory :size :maxTime :duration}
   :steps     [:steps step-schema]})

(def schema
  "The config schema: section maps, value types (see `value-types`),
   `[:enum #{...}]`, `[:steps step-schema]` (glob -> settings) and `profiles`
   (name -> a config without profiles)."
  (assoc section-schema :profiles [:profiles section-schema]))

;;; ---------------------------------------------------------------------------
;;; Validation + normalization
;;; ---------------------------------------------------------------------------

(defn- levenshtein [^String a ^String b]
  (let [a (str/lower-case a) b (str/lower-case b)
        n (count b)]
    (peek (reduce (fn [prev ca]
                    (reduce (fn [row j]
                              (conj row (min (inc (peek row))
                                             (inc (nth prev (inc j)))
                                             (+ (nth prev j) (if (= ca (nth b j)) 0 1)))))
                            [(inc (first prev))]
                            (range n)))
                  (vec (range (inc n)))
                  a))))

(defn- suggest [k ks]
  (let [best (first (sort-by #(levenshtein k %) (map name ks)))]
    (when (and best (<= (levenshtein k best) (max 2 (quot (count k) 3))))
      best)))

(defn- key-path [path] (str/join "." (map #(if (keyword? %) (name %) (str %)) path)))

(defn- validate*
  "Validate and normalize `v` against `spec` at `path`. Returns
   `[normalized errors]`."
  [spec v path]
  (cond
    (map? spec)
    (if-not (map? v)
      [nil [(str (key-path path) ": expected a map, got " (pr-str v))]]
      (reduce (fn [[out errs] [k x]]
                (let [kk (keyword (str k))]
                  (if-let [sub (get spec kk)]
                    (let [[nv e] (validate* sub x (conj path kk))]
                      [(if (nil? nv) out (assoc out kk nv)) (into errs e)])
                    [out (conj errs (str "unknown key '" (key-path (conj path (str k))) "'"
                                         (when-let [s (suggest (str k) (keys spec))]
                                           (str " (did you mean '" s "'?)"))
                                         "; expected one of: "
                                         (str/join ", " (sort (map name (keys spec))))))])))
              [{} []]
              v))

    (and (vector? spec) (= :enum (first spec)))
    (let [s (when (or (string? v) (keyword? v)) (str/lower-case (name v)))]
      (if (contains? (second spec) s)
        [(keyword s) []]
        [nil [(str (key-path path) ": expected one of " (str/join ", " (sort (second spec)))
                   ", got " (pr-str v))]]))

    (and (vector? spec) (= :steps (first spec)))
    (if-not (map? v)
      [nil [(str (key-path path) ": expected a map of step glob -> settings, got " (pr-str v))]]
      (reduce (fn [[out errs] [k x]]
                (let [[nv e] (validate* (second spec) (or x {}) (conj path (str k)))]
                  [(conj out [(str k) (or nv {})]) (into errs e)]))
              [[] []]
              v))

    (and (vector? spec) (= :profiles (first spec)))
    (if-not (map? v)
      [nil [(str (key-path path) ": expected a map of profile name -> config, got " (pr-str v))]]
      (reduce (fn [[out errs] [k x]]
                (let [[nv e] (validate* (second spec) (or x {}) (conj path (str k)))]
                  [(assoc out (str k) (or nv {})) (into errs e)]))
              [{} []]
              v))

    (keyword? spec)
    (let [[f desc] (value-types spec)
          nv (when (some? v) (f v))]
      (if (or (nil? nv) (= ::invalid nv))
        [nil [(str (key-path path) ": expected " desc ", got " (pr-str v))]]
        [nv []]))

    :else (throw (ex-info "bad schema" {:spec spec}))))

(defn validate
  "Validate a raw (string-keyed, as parsed from YAML) config map `raw` from
   `source` (a file name, for messages). Returns the normalized config or
   throws an `ex-info` (`:type ::invalid`) listing every problem."
  ([raw] (validate raw "config"))
  ([raw source]
   (let [raw (if (nil? raw) {} raw)
         [cfg errs] (validate* schema raw [])]
     (when (seq errs)
       (throw (ex-info (str "invalid config " source ":\n"
                            (str/join "\n" (map #(str "  - " %) errs)))
                       {:type ::invalid :source source :errors errs})))
     cfg)))

;;; ---------------------------------------------------------------------------
;;; Merging, profiles, loading
;;; ---------------------------------------------------------------------------

(defn- merge-steps
  "Merge two `steps` vectors: settings for a glob already present are merged in
   place (later wins), new globs are appended."
  [a b]
  (reduce (fn [acc [g s]]
            (if-let [i (first (keep-indexed (fn [i [g2]] (when (= g g2) i)) acc))]
              (update-in acc [i 1] merge s)
              (conj acc [g s])))
          (vec a)
          b))

(defn merge-configs
  "Deep-merge normalized configs, later ones winning. `steps` globs merge in
   place; `profiles` merge by name."
  [& cfgs]
  (reduce (fn merge2 [a b]
            (reduce (fn [acc [k v]]
                      (let [old (get acc k)]
                        (assoc acc k
                               (cond
                                 (= k :steps) (merge-steps old v)
                                 (and (map? old) (map? v)) (merge2 old v)
                                 :else v))))
                    (or a {})
                    b))
          {}
          (remove nil? cfgs)))

(defn apply-profiles
  "Apply the named `profiles` (in order) on top of `cfg` (which carries the
   merged `:profiles`). Throws on an unknown profile name. The result has no
   `:profiles` key but records the applied names under `:profiles-applied`."
  [cfg profiles]
  (let [defined (:profiles cfg)]
    (doseq [p profiles]
      (when-not (contains? defined p)
        (throw (ex-info (str "unknown profile '" p "'"
                             (if (seq defined)
                               (str "; defined profiles: " (str/join ", " (sort (keys defined))))
                               "; no profiles are defined in the loaded config files"))
                        {:type ::invalid :profile p}))))
    (-> (apply merge-configs (dissoc cfg :profiles) (map defined profiles))
        (assoc :profiles-applied (vec profiles)))))

(defn parse-profiles
  "Profile names from a `-p/--profile` value (`a,b` or a seq of such)."
  [v]
  (->> (if (sequential? v) v [v])
       (remove nil?)
       (mapcat #(str/split (str %) #","))
       (map str/trim)
       (remove str/blank?)
       vec))

(defn read-file
  "Read and validate one config file. Throws with the file name on YAML or
   validation errors."
  [path]
  (let [f (io/file path)]
    (when-not (.isFile f)
      (throw (ex-info (str "config file not found: " path) {:type ::invalid :path path})))
    (let [raw (try (yaml/parse-string (slurp f) :keywords false)
                   (catch Exception e
                     (throw (ex-info (str "cannot parse config " path ": " (.getMessage e))
                                     {:type ::invalid :path path} e))))]
      (validate raw (str path)))))

(defn user-config-file
  "The user config file: `$FLEUR_HOME/config.yml` if `$FLEUR_HOME` is set;
   otherwise the XDG location `$XDG_CONFIG_HOME/fleur/config.yml` (default
   `~/.config/fleur/config.yml`) if it exists, else `~/.fleur/config.yml`."
  []
  (if-let [home (not-empty (System/getenv "FLEUR_HOME"))]
    (str home "/config.yml")
    (let [user-home (System/getProperty "user.home")
          xdg (str (or (not-empty (System/getenv "XDG_CONFIG_HOME"))
                       (str user-home "/.config"))
                   "/fleur/config.yml")]
      (if (.isFile (io/file xdg)) xdg (str user-home "/.fleur/config.yml")))))

(defn default-files
  "The implicit config files that exist: the user config, then `fleur.yml` in
   `cwd` (default: the current directory)."
  ([] (default-files nil))
  ([cwd]
   (filterv #(.isFile (io/file %))
            [(user-config-file)
             (.getPath (io/file (or cwd (System/getProperty "user.dir")) "fleur.yml"))])))

(defn load-config
  "Load the run configuration. Options:
   - `:files`     explicit config files (`-c/--config`), applied after the
                  implicit ones;
   - `:profiles`  profile names to apply (strings or `a,b`);
   - `:implicit?` read `~/.fleur/config.yml` and `./fleur.yml` (default true);
   - `:cwd`       directory to look for `fleur.yml` in.
   Returns the normalized config, with `:sources` (the files read)."
  ([] (load-config {}))
  ([{:keys [files profiles implicit? cwd] :or {implicit? true}}]
   (let [paths (concat (when implicit? (default-files cwd)) files)
         cfg (apply merge-configs (map read-file paths))]
     (-> (apply-profiles cfg (parse-profiles profiles))
         (assoc :sources (vec paths))))))

;;; ---------------------------------------------------------------------------
;;; Per-step settings
;;; ---------------------------------------------------------------------------

(defn glob->regex
  "A regex for a step glob: `*` matches any run of characters (including `/`),
   `?` one character; everything else is literal."
  [glob]
  (re-pattern (apply str (map (fn [c]
                                (case c
                                  \* ".*"
                                  \? "."
                                  (java.util.regex.Pattern/quote (str c))))
                              glob))))

(defn step-candidates
  "The names a task can be matched by: its step path without scatter indices
   (`outer/inner`), the innermost step name, and the task label; with a `tag`
   (`fleur:tag`) also the tag itself and `<step>:<tag>` for the step path and
   the innermost step name (e.g. `align:sampleA`)."
  ([label path] (step-candidates label path nil))
  ([label path tag]
   (let [steps (filterv string? path)
         full (when (seq steps) (str/join "/" steps))]
     (->> (concat [full (peek steps) label]
                  (when-not (str/blank? tag)
                    [tag
                     (when full (str full ":" tag))
                     (when (peek steps) (str (peek steps) ":" tag))]))
          (remove nil?)
          distinct))))

(defn step-settings
  "The merged `steps` settings that apply to a task with `label`, `path` and
   optional `tag` (see `fleur.task`): every glob matching one of
   `step-candidates`, merged in config order (later globs win)."
  ([cfg label path] (step-settings cfg label path nil))
  ([cfg label path tag]
   (let [cands (step-candidates label path tag)]
     (reduce (fn [acc [glob settings]]
               (let [re (glob->regex glob)]
                 (if (some #(re-matches re %) cands) (merge acc settings) acc)))
             {}
             (:steps cfg)))))

(defn step-matches?
  "Does any of the step `globs` match a task with `label`, `path` and optional
   `tag` (see `step-candidates`)?"
  ([globs label path] (step-matches? globs label path nil))
  ([globs label path tag]
   (let [cands (step-candidates label path tag)]
     (boolean (some (fn [g] (let [re (glob->regex g)] (some #(re-matches re %) cands))) globs)))))

;;; ---------------------------------------------------------------------------
;;; Retry policy
;;; ---------------------------------------------------------------------------

(def default-retry
  "Retry defaults once retries are enabled (`maxRetries` > 0): retry
   infrastructure failures, doubling memory after an OOM kill and time after a
   time-out."
  {:maxRetries 0
   :retryOn [:oom :timeout :node_fail :preempted]
   :memoryFactor 2.0
   :timeFactor 2.0})

(defn retry-policy
  "The retry policy for one task: the config's `retry` section with the task's
   step settings (`maxRetries`, `retryOn`) on top."
  [cfg step]
  (merge default-retry (:retry cfg) (select-keys step [:maxRetries :retryOn])))

(defn retryable?
  "Whether a failure (`{:exit n :reason kw}`, reason one of :oom :timeout
   :node-fail :preempted :killed ...) matches the policy's `retryOn`."
  [policy {:keys [exit reason]}]
  (let [on (set (:retryOn policy))
        reason (some-> reason name (str/replace "-" "_") keyword)]
    (boolean
     (or (on :any)
         (and exit (on exit))
         (and reason (on reason))
         ;; a SIGKILL (137) is how the kernel OOM killer usually ends a task
         (and (on :oom) (= exit 137))
         (and (on :killed) (contains? #{:oom :timeout :node_fail :preempted :killed :cancelled} reason))))))

(defn printable
  "The normalized config `cfg` as plain YAML-friendly data (for
   `--show-config`): keyword values become strings, `steps` an ordered map.
   Sizes stay in MiB and durations in seconds."
  [cfg]
  (letfn [(walk [v]
            (cond
              (keyword? v) (name v)
              (map? v) (into (ordered-map) (map (fn [[k x]] [k (walk x)]) v))
              (sequential? v) (mapv walk v)
              :else v))]
    (walk (cond-> cfg
            (:steps cfg) (update :steps #(into (ordered-map) %))))))
