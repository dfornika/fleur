(ns fleur.workdir
  "Nextflow-style task work directories.

   Every CommandLineTool invocation (a *task*, see `fleur.task`) runs in its own
   directory `<workdir>/<hh>/<rest-of-hash>/`:

     .command.sh    the tool's command line (shell-quoted argv)
     .command.run   self-contained bash wrapper: env, cd into out/, stdin/stdout/
                    stderr redirection, the container invocation (if any), runs
                    the command and writes .exitcode
     .command.out   the tool's stdout (unless redirected to a named file in out/)
     .command.err   the tool's stderr (unless redirected to a named file in out/)
     .command.log   the wrapper's own output (e.g. bash errors)
     .exitcode      the command's exit status, written by .command.run
                    (with the SLURM executor, `.command.run` also carries the
                    job's `#SBATCH` header; see `render-sbatch-header`)
     .task.edn      the task description (see `fleur.task`)
     .outputs.edn   the bound outputs of a successful task (see `fleur.cache`)
     out/           runtime.outdir, the tool's working directory
     tmp/           runtime.tmpdir

   Executing a generated wrapper script, rather than argv from the JVM, keeps
   executors uniform: every executor (local, SLURM, ...) just runs
   `.command.run` somewhere. Rendering here is pure (strings from task data);
   `write!` puts the files on disk."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str])
  (:import [java.io File RandomAccessFile]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

;;; ---------------------------------------------------------------------------
;;; Layout
;;; ---------------------------------------------------------------------------

(def default-cli-workdir
  "The CLI's default work directory (relative to the current directory)."
  "work")

(def file-names
  {:command-sh  ".command.sh"
   :command-run ".command.run"
   :stdout      ".command.out"
   :stderr      ".command.err"
   :log         ".command.log"
   :exitcode    ".exitcode"
   :timedout    ".timedout"
   :usage       ".command.usage"
   :task        ".task.edn"
   :outputs     ".outputs.edn"
   :outdir      "out"
   :tmpdir      "tmp"
   ;; inputs staged under a new name / with secondaryFiles beside them
   ;; (fleur.staging/stage-renamed-inputs!)
   :inputs      "in"
   ;; InitialWorkDir entries with an absolute entryname (mounted there in the
   ;; container)
   :iwd         "iwd"})

(defn task-dir
  "The work directory for a task `hash` under `workdir`: `<workdir>/<hh>/<rest>`.
   Returns an absolute path string."
  [workdir hash]
  (.getPath (.getAbsoluteFile (io/file workdir (subs hash 0 2) (subs hash 2)))))

(defn path
  "Absolute path string of the file `k` (a key of `file-names`) inside `dir`."
  [dir k]
  (.getPath (io/file dir (get file-names k))))

(defn- delete-tree! [^File f]
  (when (.isDirectory f)
    (when-not (Files/isSymbolicLink (.toPath f))
      (doseq [c (.listFiles f)] (delete-tree! c))))
  (.delete f))

(defn delete-dir!
  "Remove the directory tree `dir` (symlinks are removed, never followed)."
  [dir]
  (delete-tree! (io/file dir)))

(defn prepare-dir!
  "Create a fresh task directory `dir` with empty `out/` and `tmp/`. A stale
   directory from an earlier attempt at the same hash is removed first (reusing
   earlier tasks is the job of `--resume`, which looks them up by cache key —
   see `fleur.cache` — and never runs in their directories). Returns `dir`."
  [dir]
  (let [f (io/file dir)]
    (when (.exists f)
      (delete-tree! f)
      (when (.exists f)
        (throw (ex-info (str "cannot clear stale task directory " dir) {:dir dir}))))
    (.mkdirs (io/file dir (:outdir file-names)))
    (.mkdirs (io/file dir (:tmpdir file-names)))
    dir))

;;; ---------------------------------------------------------------------------
;;; Shell quoting
;;; ---------------------------------------------------------------------------

(defn shell-quote
  "Quote `s` for bash: words of only safe characters are left bare, anything else
   is wrapped in single quotes (embedded single quotes become `'\\''`). The
   empty string becomes `''`."
  [s]
  (let [s (str s)]
    (if (re-matches #"[A-Za-z0-9_@%+=:,./-]+" s)
      s
      (str "'" (str/replace s "'" "'\\''") "'"))))

(defn quote-argv
  "Shell-quote each token of `argv` and join them with spaces."
  [argv]
  (str/join " " (map shell-quote argv)))

;;; ---------------------------------------------------------------------------
;;; Rendering
;;; ---------------------------------------------------------------------------

(defn render-command-sh
  "The `.command.sh` script: the tool's argv, shell-quoted, run with `exec` (so
   the first word is always looked up as a program, never as a shell keyword or
   builtin, matching a direct exec of the argv)."
  [{:keys [argv label hash]}]
  (str "#!/bin/bash\n"
       "# fleur task: " label " (" hash ")\n"
       (if (seq argv) (str "exec " (quote-argv argv)) ":") "\n"))

(defn- in-dir
  "A shell word for `name` inside the task dir: `\"$task_dir\"/name` (quoted)."
  [name]
  (str "\"$task_dir\"/" (shell-quote name)))

(defn- measure-usage?
  "Measure a task's resource usage with GNU time: not under Docker (the
   container is the daemon's child, not ours)."
  [container container-argv]
  (or (nil? container-argv)
      (= :apptainer (some-> (:engine container) name keyword))))

(defn read-usage
  "The resource usage GNU time recorded in `dir`'s `.command.usage`, as
   `{:wall-secs :user-secs :sys-secs :max-rss-kib}`, or nil. (time prefixes
   a line about a non-zero exit or a signal; the numbers are on the last
   line.)"
  [dir]
  (let [f (io/file (path dir :usage))]
    (when (.isFile f)
      (try
        (let [line (last (remove str/blank? (str/split-lines (slurp f))))
              [e u s m] (str/split (str/trim (str line)) #"\s+")]
          (when m
            {:wall-secs (parse-double e) :user-secs (parse-double u)
             :sys-secs (parse-double s) :max-rss-kib (parse-long m)}))
        (catch Exception _ nil)))))

(defn render-command-run
  "The `.command.run` wrapper for `task`: a self-contained bash script that

   - cds into the task's `out/` (runtime.outdir),
   - exports EnvVarRequirement variables (local execution; a container gets them
     through its own flags in `container-argv`),
   - runs the command — `.command.sh` locally, or the container argv (which ends
     with the tool's argv) when `container-argv` is given,
   - redirects stdin from the task's `:stdin` (else /dev/null), stdout/stderr to
     the named files in out/ (else `.command.out`/`.command.err`), and
   - writes the exit status to `.exitcode` (atomically, via a temp file) and
     exits with it.

   With `:wrapper-time-limit` (seconds; set for non-local executors, see
   `fleur.task/build`) the command runs under `timeout -k 10 <secs>`, so a
   ToolTimeLimit is honoured to the second wherever the wrapper runs; a
   time-out leaves exit 124 plus a `.timedout` marker.

   Resource usage: unless the task runs under Docker (whose containers are
   not children of the wrapper), the command runs under GNU `time` when
   `/usr/bin/time` works, writing wall/user/sys seconds and max RSS (KiB) to
   `.command.usage` (see `read-usage`).

   `container-argv` is the full container invocation (prefix + tool argv), as
   produced by `fleur.container/wrap-argv`, or nil for local execution."
  [{:keys [dir label hash env stdin stdout stderr wrapper-time-limit container]} container-argv]
  (str "#!/bin/bash\n"
       "# fleur task wrapper: " label "\n"
       "# hash: " hash "\n"
       "set -u\n"
       "task_dir=" (shell-quote dir) "\n"
       "cd \"$task_dir\"/out || exit 1\n"
       (when (and (nil? container-argv) (seq env))
         (apply str (for [[k v] (sort-by key env)]
                      (str "export " k "=" (shell-quote v) "\n"))))
       (when (measure-usage? container container-argv)
         (str "usage=()\n"
              "if /usr/bin/time -f '' true 2>/dev/null; then usage=(/usr/bin/time -o \"$task_dir\"/" (:usage file-names)
              " -f '%e %U %S %M'); fi\n"
              "${usage[@]+\"${usage[@]}\"} "))
       (when wrapper-time-limit
         (str "timeout -k 10 " (long wrapper-time-limit) " "))
       (if container-argv
         (quote-argv container-argv)
         (str "/bin/bash " (in-dir (:command-sh file-names))))
       " < " (if stdin (shell-quote stdin) "/dev/null")
       " > " (if stdout (in-dir (str "out/" stdout)) (in-dir (:stdout file-names)))
       " 2> " (if stderr (in-dir (str "out/" stderr)) (in-dir (:stderr file-names)))
       "\n"
       "code=$?\n"
       (when wrapper-time-limit
         (str "if [ \"$code\" -eq 124 ] && [ \"$SECONDS\" -ge " (long wrapper-time-limit) " ]; then : > \"$task_dir\"/.timedout; fi\n"))
       "printf '%s\\n' \"$code\" > \"$task_dir\"/.exitcode.tmp && mv -f \"$task_dir\"/.exitcode.tmp \"$task_dir\"/.exitcode\n"
       "exit $code\n"))

;;; ---------------------------------------------------------------------------
;;; Batch-scheduler headers (SLURM)
;;; ---------------------------------------------------------------------------

(defn slurm-time
  "A SLURM `--time` value for `secs` seconds, rounded up to whole minutes:
   `HH:MM:00`, or `D-HH:MM:00` from one day on."
  [secs]
  (let [mins (max 1 (long (Math/ceil (/ (double secs) 60.0))))
        d (quot mins 1440)
        h (quot (mod mins 1440) 60)
        m (mod mins 60)]
    (if (pos? d)
      (format "%d-%02d:%02d:00" d h m)
      (format "%02d:%02d:00" h m))))

(defn slurm-job-name
  "A short job name, the most telling part first as `squeue` cuts names:
   the innermost step of the task's `label`, then its `tag`
   (`per_sample/2/align`, `sampleC` -> `align-sampleC`), or without a tag its
   scatter indices (`align-2`). `prefix` (may be blank) goes in front.
   Characters other than letters, digits, `_`, `.` and `-` become `_`; at most
   128 characters."
  [prefix label tag]
  (let [segs (remove str/blank? (str/split (str label) #"/"))
        index? #(re-matches #"\d+" %)
        step (last (remove index? segs))
        parts (concat [prefix step] (if (str/blank? tag) (filter index? segs) [tag]))
        s (str/replace (str/join "-" (remove str/blank? parts)) #"[^A-Za-z0-9_.-]" "_")]
    (not-empty (subs s 0 (min 128 (count s))))))

(defn render-sbatch-header
  "The `#SBATCH` directives for `task` (see `fleur.task`): job name, work dir
   (`--chdir`), wrapper output/error into `.command.log`, `--cpus-per-task`,
   `--mem` (MiB) and `--time` from `:resources` (`:time-limit` seconds), GPUs
   (`--gres=gpu:N`), and `partition`/`account`/`qos` plus extra
   `clusterOptions` (all on one line, so `-C avx2`-style pairs work).
   `opts`: `{:job-name :partition :account :qos :clusterOptions [..]}`."
  [{:keys [dir resources wrapper-time-limit]} {:keys [job-name partition account qos clusterOptions]}]
  (let [{:keys [cores ram time-limit gpus]} resources
        line #(str "#SBATCH " % "\n")
        ;; '%' is a filename pattern character in --output/--error
        log (str/replace (path dir :log) "%" "%%")]
    (str (when job-name (line (str "--job-name=" job-name)))
         (line (str "--chdir=" dir))
         (line (str "--output=" log))
         (line (str "--error=" log))
         (line (str "--cpus-per-task=" (max 1 (long (Math/ceil (double (or cores 1)))))))
         (when ram (line (str "--mem=" (max 1 (long (Math/ceil (double ram)))) "M")))
         (when (and time-limit (pos? time-limit))
           ;; with the wrapper's own timeout guard, SLURM's limit is only the
           ;; backstop: a little above it (SLURM enforces it to ~a minute)
           (line (str "--time=" (slurm-time (if wrapper-time-limit
                                               (+ time-limit (max 60 (* 0.1 time-limit)))
                                               time-limit)))))
         (when (and gpus (pos? gpus)) (line (str "--gres=gpu:" gpus)))
         (when partition (line (str "--partition=" partition)))
         (when account (line (str "--account=" account)))
         (when qos (line (str "--qos=" qos)))
         (when (seq clusterOptions) (line (str/join " " clusterOptions))))))

(defn insert-header
  "`script` with `header` lines inserted right after its `#!` line (batch
   directives must precede the first command)."
  [script header]
  (let [i (str/index-of script "\n")]
    (if (and i (str/starts-with? script "#!"))
      (str (subs script 0 (inc i)) header (subs script (inc i)))
      (str header script))))

;;; ---------------------------------------------------------------------------
;;; Writing / reading
;;; ---------------------------------------------------------------------------

(defn- make-executable! [path]
  (try
    (Files/setPosixFilePermissions (.toPath (io/file path))
                                   (PosixFilePermissions/fromString "rwxr-xr-x"))
    (catch UnsupportedOperationException _
      (.setExecutable (io/file path) true))))

(defn write!
  "Write `.command.sh`, `.command.run` and `.task.edn` for `task` into its
   (already prepared) `:dir`. `container-argv` as for `render-command-run`.
   Returns `task`."
  [task container-argv]
  (let [dir (:dir task)]
    (spit (path dir :command-sh) (render-command-sh task))
    (spit (path dir :command-run) (render-command-run task container-argv))
    (make-executable! (path dir :command-sh))
    (make-executable! (path dir :command-run))
    (spit (path dir :task) (with-out-str (pp/pprint (into (sorted-map) task))))
    task))

(defn add-header!
  "Insert `header` (e.g. `render-sbatch-header`) into the task's
   `.command.run`."
  [dir header]
  (let [f (path dir :command-run)]
    (spit f (insert-header (slurp f) header))))

(defn write-task-edn!
  "(Re)write `.task.edn` for `task` (e.g. to record a scheduler job id)."
  [task]
  (spit (path (:dir task) :task) (with-out-str (pp/pprint (into (sorted-map) task)))))

(defn read-exitcode
  "The exit code recorded in `<dir>/.exitcode`, or nil if absent/unreadable."
  [dir]
  (let [f (io/file (path dir :exitcode))]
    (when (.exists f)
      (try (Long/parseLong (str/trim (slurp f))) (catch Exception _ nil)))))

(defn read-head
  "Up to `limit` bytes (default 1 MiB) from the start of file `path` as a UTF-8
   string, or nil when the file does not exist."
  ([path] (read-head path (* 1024 1024)))
  ([path limit]
   (let [f (io/file path)]
     (when (.isFile f)
       (with-open [raf (RandomAccessFile. f "r")]
         (let [n (int (min limit (.length raf)))
               buf (byte-array n)]
           (.readFully raf buf)
           (String. buf "UTF-8")))))))

(defn read-tail
  "The last `n` lines (default 20) of the file at `path` (reading at most the
   final 64 KiB), or nil when the file does not exist or is empty."
  ([path] (read-tail path 20))
  ([path n]
   (let [f (io/file path)]
     (when (and (.isFile f) (pos? (.length f)))
       (with-open [raf (RandomAccessFile. f "r")]
         (let [len (.length raf)
               start (max 0 (- len 65536))
               buf (byte-array (- len start))]
           (.seek raf start)
           (.readFully raf buf)
           (let [lines (str/split-lines (String. buf "UTF-8"))]
             (str/join "\n" (take-last n lines)))))))))

(defn create-temp-workdir
  "A fresh temporary work directory (the library default when no `:workdir` is
   given). Returns its absolute path string."
  []
  (-> (Files/createTempDirectory "fleur-work" (make-array FileAttribute 0))
      .toAbsolutePath
      str))
