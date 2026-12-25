(ns fleur.main
  "Command-line entry point for running CWL documents, following the `cwl-runner`
   convention:

     cwl-runner [options] <document.cwl> [<job.json|job.yml>] [--<input> value ...]

   The CWL process is preprocessed (cwljava by default) and run; its bound
   outputs are written as a JSON object to stdout, or, when stdout is a
   terminal, to `outputs.json` (see `outputs-destination`; `--outputs FILE`). Inputs come from a job file
   (JSON or YAML) and/or flags named after the document's inputs, which can
   also take samplesheets and file patterns (see `fleur.inputs`); declared
   defaults fill the rest. Fleur's own options go before the document (they
   are also accepted after it unless an input has the same name).

   `bin/fleur` runs its subcommands here too, naming them in a first argument
   `--fleur-command=CMD` (see `subcommand!`); `fleur run` is `cwl-runner`
   with messages that say `fleur`. `fleur run --watch` is started in the
   background by the terminal view (tui/internal/fleur/start.go), with
   `--fleur-detached=FILE` next (see `*detached*`)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [clojure.tools.cli :as cli]
            [clojure.data.json :as json]
            [clj-yaml.core :as yaml]
            [fleur.config :as config]
            [fleur.history :as history]
            [fleur.inputs :as inputs]
            [fleur.log :as log]
            [fleur.process :as process]
            [fleur.report :as report]
            [fleur.staging :as stg]
            [fleur.trace :as trace]
            [fleur.workdir :as wd])
  (:gen-class))

(def version
  "From `resources/fleur/version.txt`, which `build.clj` and
   `scripts/package.sh` read too."
  (str/trim (slurp (io/resource "fleur/version.txt"))))

(def ^:dynamic *command*
  "What the user typed, for messages: `cwl-runner`, or `fleur run` etc."
  "cwl-runner")

(def ^:private ^:dynamic *detached*
  "The file to name the run in once it has started, for `fleur run --watch`.
   Such a run logs only what matters once it is over: warnings and failures."
  nil)

(defn- announce!
  "Write the id and work dir of the started `run` to `file`, as JSON."
  [file run]
  (let [tmp (io/file (str file ".tmp"))]
    (spit tmp (json/write-str {:id (:session-id run)
                               :workdir (.getCanonicalPath (io/file (:workdir run)))}))
    (.renameTo tmp (io/file file))))

(defn- fleur? [] (str/starts-with? *command* "fleur"))

(def ^:private cli-options
  [["-o" "--outdir DIR" "Publish the final outputs into DIR (default: leave them in the work dir)"]
   ["-w" "--workdir DIR" "Task work directory root (default: $FLEUR_WORKDIR, else ./work)"]
   [nil  "--resume [RUN]" "Reuse unchanged tasks of an earlier run in the work dir: the last one, or RUN (a run name or session id)"]
   [nil  "--cache MODE" "Cache keys identify input files by: standard (path+size+mtime, default) or deep (contents)"
    :parse-fn keyword
    :validate [#{:standard :deep} "must be standard or deep"]]
   [nil  "--max-cores N" "Cores budget for concurrently running tasks (default: all)"
    :parse-fn #(Long/parseLong %) :validate [pos? "must be positive"]]
   [nil  "--max-ram MIB" "RAM budget in MiB for concurrently running tasks (default: all)"
    :parse-fn #(Long/parseLong %) :validate [pos? "must be positive"]]
   ["-c" "--config FILE" "Read run configuration from FILE (repeatable; after ~/.fleur/config.yml and ./fleur.yml)"
    :multi true :update-fn (fnil conj [])]
   ["-p" "--profile NAMES" "Apply config profiles (comma-separated, in order)"
    :multi true :update-fn (fnil conj [])]
   [nil  "--executor NAME" "Where tasks run: local (default) or slurm"
    :parse-fn keyword
    :validate [#{:local :slurm} "must be local or slurm"]]
   [nil  "--container-engine NAME" "Container runtime for DockerRequirement: docker (default), apptainer, singularity, or none"
    :parse-fn keyword
    :validate [#{:docker :apptainer :singularity :none} "must be docker, apptainer, singularity or none"]]
   [nil  "--max-retries N" "Retry failed tasks up to N times (see retry in docs/config.md)"
    :parse-fn #(Long/parseLong %) :validate [#(>= % 0) "must be >= 0"]]
   [nil  "--rerun RUN" "Run RUN (a run name or id in the work dir, or `last`) again with its own command line, resumed from it"]
   [nil  "--from STEP" "Run STEP (a step glob, repeatable) again even if unchanged, when resuming or rerunning"
    :multi true :update-fn (fnil conj [])]
   [nil  "--no-config" "Ignore ~/.fleur/config.yml and ./fleur.yml"]
   [nil  "--show-config" "Print the effective configuration (after files, profiles and flags) and exit"]
   [nil  "--backend NAME" "Preprocessing backend: cwljava (default), clojure, or schema-salad-tool"
    :parse-fn keyword
    :validate [#{:cwljava :clojure :schema-salad-tool} "must be cwljava, clojure, or schema-salad-tool"]]
   [nil  "--sheet FILE" "Fill array inputs from the columns of a samplesheet (parallel arrays; see --map)"]
   [nil  "--map COL=INPUT,..." "With --sheet: which column fills which array input (default: matching names)"
    :multi true :update-fn (fnil conj [])]
   [nil  "--make-template" "Print a job-file template (YAML) for the document and exit"]
   [nil  "--make-samplesheet INPUT" "Print a samplesheet header (CSV) for a record or record-array input and exit"]
   [nil  "--log-file PATH" "Write a detailed EDN run log to PATH"]
   [nil  "--report FILE" "Write an HTML report of the run to FILE (.html)"
    :validate [#(re-find #"(?i)\.html?$" %) "must end in .html"]]
   [nil  "--trace FILE" "Write a table of the run's tasks to FILE, in the format of Nextflow's trace file"]
   [nil  "--run RUN" "With --report or --trace and no document: use this past run (a name or id; default: the last)"]
   [nil  "--outputs FILE" "Write the output object (JSON) to FILE instead of stdout"]
   [nil  "--progress" "Live progress display on stderr even when not detected as a terminal"]
   [nil  "--no-progress" "Plain log lines on stderr instead of the live progress display"]
   [nil  "--no-control-socket" "Do not open the run's control socket (`fleur watch` can then not follow or cancel it)"]
   ["-v" "--verbose" "Verbose run feedback on stderr (debug level)"]
   ["-q" "--quiet" "Quiet: only warnings and errors on stderr"]
   ["-h" "--help" "Show this help and exit"]
   ["-V" "--version" "Show version and exit"]])

(defn normalize-resume-args
  "Make `--resume`'s argument optional for tools.cli: a bare `--resume` (next
   token is an option, an existing file, or nothing) becomes `--resume=` (the
   last run); `--resume RUN` becomes `--resume=RUN`."
  [args]
  (loop [[a & more :as args] args, out []]
    (cond
      (empty? args) out
      (= a "--") (into out args)
      (= a "--resume")
      (let [nxt (first more)]
        (if (and nxt (not (str/starts-with? nxt "-")) (not (.exists (io/file nxt))))
          (recur (rest more) (conj out (str "--resume=" nxt)))
          (recur more (conj out "--resume="))))
      :else (recur more (conj out a)))))

(defn- env [k] (System/getenv k))

(defn- stderr-tty?
  "Whether stderr is a terminal, as `bin/cwl-runner` detected it (`[ -t 2 ]`
   -> `FLEUR_TTY=1`): the JVM has no cheap isatty check (and `System/console`
   is nil whenever stdout is redirected, the common `… > out.json` case). A
   dumb terminal does not count."
  []
  (and (= "1" (env "FLEUR_TTY"))
       (not= "dumb" (env "TERM"))))

(defn- progress-enabled?
  "Whether to show the live progress display: by default when stderr is a
   terminal (see `stderr-tty?`), else with `--progress`. `--no-progress`,
   `-q` and `-v` (which shows debug lines) use the plain line view."
  [options]
  (boolean
   (and (not (:no-progress options))
        (not (:quiet options))
        (or (:progress options)
            (and (stderr-tty?) (not (:verbose options)))))))

(defn- progress-opts
  "The terminal's size (`FLEUR_COLUMNS`/`FLEUR_LINES` from `bin/cwl-runner`,
   else `COLUMNS`/`LINES`) and whether to use colour (not with `NO_COLOR`)."
  []
  (let [n (fn [& ks] (some #(some-> (env %) str/trim parse-long) ks))]
    (cond-> {:color? (and (stderr-tty?) (str/blank? (env "NO_COLOR"))
                          ;; the TUI's softer colours where there are enough
                          (if (or (str/includes? (or (env "TERM") "") "256color")
                                  (not (str/blank? (env "COLORTERM"))))
                            :256
                            true))}
      (n "FLEUR_COLUMNS" "COLUMNS") (assoc :cols (n "FLEUR_COLUMNS" "COLUMNS"))
      (n "FLEUR_LINES" "LINES") (assoc :lines (n "FLEUR_LINES" "LINES")))))

(defn cli-workdir
  "The CLI's task work directory: `--workdir`, else the config's `workdir`,
   else `$FLEUR_WORKDIR`, else `./work`."
  ([options] (cli-workdir options nil))
  ([options cfg]
   (or (:workdir options)
       (:workdir cfg)
       (not-empty (System/getenv "FLEUR_WORKDIR"))
       wd/default-cli-workdir)))

(defn effective-config
  "The run configuration for the CLI `options`: config files (implicit ones
   unless `--no-config`, then each `-c`), the `-p` profiles, then the flags
   that have a config equivalent (`--executor`, `--container-engine`,
   `--max-retries`, `--max-cores`, `--max-ram`, `--workdir`, `--cache`)."
  [options]
  (let [cfg (config/load-config {:files (:config options)
                                 :profiles (:profile options)
                                 :implicit? (not (:no-config options))})]
    (cond-> cfg
      (:executor options)         (assoc :executor (:executor options))
      (:container-engine options) (assoc-in [:container :engine] (:container-engine options))
      (:max-retries options)      (assoc-in [:retry :maxRetries] (:max-retries options))
      (:max-cores options)        (assoc-in [:local :maxCores] (:max-cores options))
      (:max-ram options)          (assoc-in [:local :maxRam] (:max-ram options))
      (:workdir options)          (assoc :workdir (:workdir options))
      (:cache options)            (assoc :cache (:cache options)))))

(def ^:private subcommand-options
  "Options that `fleur` has subcommands for, left out of `fleur run --help`."
  #{"--rerun" "--run" "--make-template" "--make-samplesheet"})

(defn- usage [summary]
  (str/join
   \newline
   ["Fleur - a Common Workflow Language runner"
    ""
    (str "Usage: " *command* " [options] <document.cwl> [<job.json|job.yml>] [--<input> value ...]")
    ""
    "Options:"
    (if (fleur?)
      (str "      --watch                  Watch the run in the terminal view; it runs in the background\n"
           (:summary (cli/parse-opts [] (remove #(subcommand-options (first (str/split (second %) #" "))) cli-options))))
      summary)
    ""
    "The process is run and its output object is printed to stdout as JSON."
    "Inputs come from the job file and/or flags named after the document's inputs;"
    (if (fleur?) "`fleur inputs <document.cwl>` lists them. Record-array inputs take a"
        "`cwl-runner <document.cwl> --help` lists them. Record-array inputs take a")
    "samplesheet (--samples sheet.csv) or a file pattern (--samples 'fq/*_R{1,2}.fq.gz')."]))

(defn load-job
  "Read a CWL input job file (JSON or YAML) into a keyword-keyed map. Returns an
   empty map when `job-file` is nil (declared defaults are then used)."
  [job-file]
  (if job-file
    (yaml/parse-string (slurp job-file))   ; clj-yaml also parses JSON
    {}))

(defn- parent-dir
  "Absolute parent directory of a path string, or nil."
  [path]
  (some-> path io/file .getAbsoluteFile .getParent))

(defn run-document
  "Run the CWL `cwl-file` against the (optional) `job-file`, returning the bound
   outputs.

   Following cwltool, relative `File` paths in the job file resolve against the
   job file's directory (`:job-basedir`) and the document's own references
   resolve against the document's directory (`:basedir`); both are derived from
   the file arguments here so a run works from any working directory. Explicit
   `opts` override the derived bases. `opts` are passed through to
   `fleur.process/run-file`."
  ([cwl-file job-file] (run-document cwl-file job-file {}))
  ([cwl-file job-file opts]
   (run-document cwl-file job-file opts nil))
  ([cwl-file job-file opts job]
   (let [doc-basedir (parent-dir cwl-file)
         job-basedir (or (parent-dir job-file) doc-basedir)
         opts (merge {:basedir doc-basedir :job-basedir job-basedir} opts)
         doc (or (:fleur/doc opts) (process/load-document cwl-file opts))]
     (:boundOutputs (process/run-loaded doc (or job (load-job job-file)) (dissoc opts :fleur/doc))))))

(def ^:private option-arity
  "Fleur option name (long without `--`, or the short letter) -> number of
   values it takes, for options given after the document."
  (into {}
        (for [[short long-spec] cli-options
              :let [[long-name arg] (str/split long-spec #" " 2)
                    arity (if (and arg (not (str/starts-with? arg "["))) 1 0)]
              n (cond-> [(subs long-name 2)] short (conj (subs short 1)))]
          [n arity])))

(defn split-args
  "Split the command line into Fleur options, the document, the job file and
   the input flags: options (`tools.cli`, in order) up to the document; then
   an optional job file (the next argument when it does not start with `-`);
   the rest are input flags (and any Fleur options after the document).
   Returns `{:options :errors :summary :cwl-file :job-file :input-args}`."
  [args]
  (let [{:keys [options arguments errors summary]}
        (cli/parse-opts (normalize-resume-args args) cli-options :in-order true)
        [cwl-file & more] arguments
        [job-file input-args] (if (and (first more) (not (str/starts-with? (first more) "-")))
                                [(first more) (rest more)]
                                [nil more])]
    {:options options :errors errors :summary summary
     :cwl-file cwl-file :job-file job-file :input-args (vec input-args)}))

(defn- exit-error!
  "Print `msg` (prefixed) to stderr and exit with `code`."
  [code msg]
  (binding [*out* *err*] (println (str *command* ": " msg)))
  (System/exit code))

(defn- help-command
  "The command that lists the inputs of `cwl-file`."
  [cwl-file]
  (if (fleur?) (str "fleur inputs " cwl-file) (str *command* " " cwl-file " --help")))

(defn- json-number
  "Big integral doubles (beyond the exact long range, e.g. a YAML integer
   literal 4200000000000000000000000000000000000000000 that went through a
   double) are written as exact decimal integers using their shortest
   representation, as cwltool (which keeps Python ints) would."
  [x]
  (if (and (instance? Double x)
           (not (Double/isInfinite x)) (not (Double/isNaN x))
           (>= (Math/abs (double x)) 1e17)
           (== x (Math/rint x)))
    (.toBigInteger (BigDecimal/valueOf (double x)))
    x))

(defn output-json
  "Render a process's output object as the JSON printed by the CLI: File and
   Directory objects are completed (`file://` location, size, sha1 checksum,
   deep Directory listing; see `fleur.staging/finalize-output`)."
  [result]
  (json/write-str (->> (stg/finalize-output result)
                       (walk/postwalk json-number))
                  :escape-slash false :indent true))

(defn- stdout-tty?
  "Whether stdout is a terminal, as `bin/cwl-runner` detected it (`[ -t 1 ]`
   -> `FLEUR_STDOUT_TTY=1`)."
  []
  (= "1" (env "FLEUR_STDOUT_TTY")))

(defn outputs-destination
  "Where the CLI puts the output object: `--outputs FILE`; else, when stdout
   is a terminal (where a big JSON blob only scrolls the run away),
   `outputs.json` in `--outdir` (or the current directory); else nil, for
   stdout (`> out.json`, pipes, cwltest: the cwl-runner convention)."
  [options]
  (cond (:outputs options) (io/file (:outputs options))
        (stdout-tty?) (io/file (or (:outdir options) ".") "outputs.json")))

(defn- emit-outputs!
  "Write the output object `json`: to the run's history, then to its
   destination (see `outputs-destination`) or stdout."
  [options workdir run-id json]
  (when run-id
    (try (history/write-outputs! workdir run-id (str json "\n"))
         (catch Exception _ nil)))   ; history is a convenience: never fail the run on it
  (if-let [f (outputs-destination options)]
    (do (io/make-parents f)
        (spit f (str json "\n"))
        (binding [*out* *err*] (println (str "[fleur] outputs written to " (.getPath f)))))
    (println json)))

(defn- with-late-options
  "Merge Fleur options found after the document (`fleur-args`) into
   `options`; returns [options errors]."
  [options fleur-args]
  (if (empty? fleur-args)
    [options nil]
    (let [{late :options errs :errors args :arguments}
          (cli/parse-opts (normalize-resume-args fleur-args) cli-options)]
      [(merge-with (fn [a b] (if (and (vector? a) (vector? b)) (into a b) b)) options late)
       (concat errs (map #(str "unexpected argument " (pr-str %)) args))])))

(defn rerun-args
  "The command line that runs the recorded run `rec` again: the current
   command line `args` without its `--rerun`, then `--resume=<run id>`, then
   the run's own recorded command line without any `--resume`. (Options
   before the document; the recorded ones come last, so the run's own
   settings win, except that it resumes from `rec`.)"
  [args rec]
  (let [args (normalize-resume-args args)
        own (loop [[a & more] args, out []]
              (cond (nil? a) out
                    (= a "--rerun") (recur (next more) out)
                    (str/starts-with? a "--rerun=") (recur more out)
                    :else (recur more (conj out a))))
        resume? #(str/starts-with? % "--resume")]
    (vec (concat own
                 [(str "--resume=" (:run-id rec))]
                 (remove resume? (normalize-resume-args (:command-line rec)))))))

(declare run-cli)

(def ^:private ^:dynamic *rerun-files*
  "The `--report` and `--trace` given with `--rerun`: they win over those in
   the recorded command line, whose files would otherwise be overwritten."
  nil)

(defn- rerun!
  "`--rerun RUN`: find RUN in the work dir and run its command line again
   (`rerun-args`), from the directory it was started in."
  [args options]
  (let [workdir (cli-workdir options)
        ref (:rerun options)
        rec (history/find-run workdir (when-not (#{"last" ""} ref) ref))
        here (System/getProperty "user.dir")]
    (cond
      (nil? rec) (exit-error! 2 (str "no run " (pr-str ref) " in " workdir))
      (empty? (:command-line rec))
      (exit-error! 2 (str "run " (:name rec) " has no recorded command line (it was not started from the command line)"))
      (and (:cwd rec) (not= (:cwd rec) here))
      (exit-error! 2 (str "run " (:name rec) " was started in " (:cwd rec)
                          "; rerun it from there (its paths may be relative to it)"))
      :else (binding [*rerun-files* (select-keys options [:report :trace])]
              ;; its own command line is one of `fleur run`/`cwl-runner`
              (binding [*command* (if (fleur?) "fleur run" *command*)]
                (run-cli (rerun-args args rec)))))))

(defn- find-run!
  "The record of run `ref` (nil = the last) of `workdir`; throws if there is
   none."
  [workdir ref]
  (or (history/find-run workdir ref)
      (throw (ex-info (if ref
                        (str "no run " (pr-str ref) " in " workdir)
                        (str "no runs in " workdir))
                      {}))))

(defn- write-report!
  "The report of run `ref` (nil = the last) of `workdir`, to `file` (nil = the
   run's name with `.html`). The path goes to stderr, as stdout is for the
   output object."
  [workdir ref file]
  (let [rec (find-run! workdir ref)
        path (report/write! workdir rec (or file (str (:name rec) ".html")))]
    (binding [*out* *err*] (println (str "report of " (:name rec) ": " path)))))

(defn- write-trace!
  "The trace of run `ref` (nil = the last) of `workdir`, to `file` (nil =
   stdout)."
  [workdir ref file opts]
  (let [rec (find-run! workdir ref)]
    (if file
      (let [path (trace/write! workdir rec file opts)]
        (binding [*out* *err*] (println (str "trace of " (:name rec) ": " path))))
      (do (print (trace/run-tsv workdir rec opts)) (flush)))))

(defn- write-files!
  "Write what `--report` and `--trace` ask for, about run `ref` of `workdir`."
  [options workdir ref]
  (when-let [f (:report options)] (write-report! workdir ref f))
  (when-let [f (:trace options)] (write-trace! workdir ref f {})))

(defn- files-after-run!
  "Write the files asked for with `--report` and `--trace`, whatever the run's
   outcome. A problem doing so is only a warning: it must not change that
   outcome, nor keep the other file from being written."
  [options run]
  (when run
    (doseq [k [:report :trace]]
      (try (write-files! (select-keys options [k]) (:workdir run) (:session-id run))
           (catch Exception e
             (binding [*out* *err*]
               (println (str *command* ": warning: could not write the " (name k) ": " (ex-message e)))))))))

(defn- run-cli
  "The `cwl-runner` command line. Exits the JVM."
  [args]
  (let [{:keys [options errors summary cwl-file job-file input-args]} (split-args args)]
    (cond
      (and (:rerun options) (not errors) (not (:help options)))
      (if cwl-file
        (exit-error! 2 "--rerun takes no document: it reruns the run's own command line")
        (rerun! args options))

      (:help options)    (do (println (usage summary)) (System/exit 0))
      (:version options) (do (println (if (fleur?) "fleur" "cwl-runner (Fleur)") version) (System/exit 0))
      (and errors (fleur?))
      (exit-error! 2 (str (str/join "\n" errors) "\n(see: " *command* " --help)"))
      errors             (binding [*out* *err*]
                           (doseq [e errors] (println e))
                           (println "\n" (usage summary))
                           (System/exit 2))
      (:show-config options)
      (try
        (println (yaml/generate-string (config/printable (effective-config options)) :dumper-options {:flow-style :block}))
        (System/exit 0)
        (catch clojure.lang.ExceptionInfo e
          (exit-error! 2 (ex-message e))))
      (and (or (:report options) (:trace options)) (nil? cwl-file))
      (try (write-files! options (cli-workdir options (effective-config options)) (:run options))
           (System/exit 0)
           (catch Exception e (exit-error! 2 (ex-message e))))
      (:run options)     (exit-error! 2 "--run goes with --report or --trace, without a document")
      (and (nil? cwl-file) (fleur?))
      (exit-error! 2 (str "which workflow?\n(see: " *command* " --help)"))
      (nil? cwl-file)    (binding [*out* *err*]
                           (println "error: no CWL document given\n")
                           (println (usage summary))
                           (System/exit 2))
      (and job-file (not (.isFile (io/file job-file))))
      (exit-error! 2 (str "job file not found: " job-file))
      :else
      (let [doc-basedir (parent-dir cwl-file)
            doc (try (process/load-document cwl-file (cond-> {:basedir doc-basedir}
                                                       (:backend options) (assoc :backend (:backend options))))
                     (catch Throwable e (exit-error! 1 (str "error: " (.getMessage e)))))
            ;; input flags first (they may carry Fleur options given after the document)
            first-pass (try (inputs/parse-args (inputs/declared-inputs doc) input-args option-arity)
                            (catch clojure.lang.ExceptionInfo e
                              (exit-error! 2 (str (ex-message e) "\n(see: " (help-command cwl-file) ")"))))
            [options late-errors] (with-late-options options (:fleur-args first-pass))
            _ (when (seq late-errors) (exit-error! 2 (str/join "\n" late-errors)))
            options (cond-> (merge options *rerun-files*)
                            *detached* (assoc :quiet true :no-progress true))
            _ (cond
                (:help? first-pass)
                (do (println (inputs/help-text doc cwl-file (if (fleur?) "fleur run" *command*))) (System/exit 0))
                (:make-template options)
                (do (print (inputs/template-yaml doc cwl-file)) (flush) (System/exit 0))
                (:make-samplesheet options)
                (try (println (inputs/sheet-header doc (:make-samplesheet options))) (System/exit 0)
                     (catch clojure.lang.ExceptionInfo e (exit-error! 2 (ex-message e)))))
            job (try (load-job job-file)
                     (catch Exception e (exit-error! 2 (str "could not read job file " job-file ": " (.getMessage e)))))
            {:keys [job warnings]}
            (try (inputs/build-job doc job {:args input-args
                                            :sheet (:sheet options)
                                            :mapping (inputs/parse-mapping (:map options))
                                            :fleur-arity option-arity})
                 (catch clojure.lang.ExceptionInfo e
                   (exit-error! 2 (ex-message e))))
            _ (doseq [w warnings] (binding [*out* *err*] (println (str *command* ": warning: " w))))
            _ (when-let [missing (seq (inputs/missing-required (inputs/declared-inputs doc) job))]
                (exit-error! 2 (str "missing required input" (when (next missing) "s") ": "
                                    (str/join ", " (map #(str "--" (:id %)) missing))
                                    " (see: " (help-command cwl-file) ")")))
            cfg (try (effective-config options)
                     (catch clojure.lang.ExceptionInfo e
                       (exit-error! 2 (ex-message e))))
            started (promise)               ; the run context, for its id
            opts (cond-> {:workdir (cli-workdir options cfg)
                          :fleur.engine/on-start (fn [run]
                                                   (deliver started run)
                                                   (when *detached* (announce! *detached* run)))
                          :fleur.engine/control-socket? (not (:no-control-socket options))
                          :config cfg
                          :document (.getPath (.getAbsoluteFile (io/file cwl-file)))
                          :command-line (vec args)
                          :fleur/doc doc}
                   (contains? options :resume) (assoc :resume (if (str/blank? (:resume options))
                                                                true
                                                                (:resume options)))
                   (:cache cfg)         (assoc :cache (:cache cfg))
                   (:outdir options)    (assoc :outdir (:outdir options))
                   (:backend options)   (assoc :backend (:backend options))
                   (:max-cores options) (assoc :max-cores (:max-cores options))
                   (:max-ram options)   (assoc :max-ram (:max-ram options))
                   (seq (:from options)) (assoc :fleur.engine/force (:from options)))
            console-level (cond (:quiet options)   :warn
                                (:verbose options) :debug
                                :else              :info)]
        (log/init! {:log-file (:log-file options)
                    :console-level console-level
                    :progress? (progress-enabled? options)
                    :progress-opts (progress-opts)})
        (try
          (let [result (run-document cwl-file job-file opts job)]
            (log/shutdown!)                     ; flush stderr/file before the result
            (let [run (deref started 0 nil)]
              (emit-outputs! options (:workdir run) (:session-id run) (output-json result))
              (files-after-run! options run))
            (flush)
            (System/exit 0))
          (catch Throwable e
            (binding [*out* *err*] (println (if (fleur?) "fleur error:" "cwl-runner error:") (.getMessage e)))
            (log/shutdown!)
            (files-after-run! options (deref started 0 nil))
            (System/exit 1)))))))

;;; ---------------------------------------------------------------------------
;;; The subcommands of `fleur` (bin/fleur)
;;; ---------------------------------------------------------------------------

(defn rerun-command
  "`fleur rerun [RUN] [options]` as a `cwl-runner` command line. Options may
   come before or after RUN."
  [args]
  (loop [[a & more :as args] args, run nil, opts []]
    (cond
      (empty? args) (into ["--rerun" (or run "last")] opts)
      (str/starts-with? a "-")
      (let [n (if (and (not (str/includes? a "=")) (= 1 (option-arity (str/replace a #"^--?" "")))) 1 0)]
        (recur (drop n more) run (into (conj opts a) (take n more))))
      run (throw (ex-info (str "one run at a time, please: got " run " and " a) {}))
      :else (recur more a opts))))

(def ^:private past-run-options
  "Options of the subcommands about a past run: where to find it."
  [["-w" "--workdir DIR" ""]
   ["-c" "--config FILE" "" :multi true :update-fn (fnil conj [])]
   ["-p" "--profile NAMES" "" :multi true :update-fn (fnil conj [])]
   [nil "--no-config" ""]])

(def ^:private report-options
  (into [["-o" "--output FILE" "" :validate [#(re-find #"(?i)\.html?$" %) "must end in .html"]]]
        past-run-options))

(def ^:private trace-options
  (into [["-o" "--output FILE" ""]
         [nil "--raw" ""]]
        past-run-options))

(def ^:private inputs-options
  [[nil "--template" ""]
   [nil "--samplesheet INPUT" ""]
   [nil "--backend NAME" ""]])

(defn- subcommand-opts
  "Parse `args`, which may hold at most one argument besides the options;
   returns [options argument]."
  [args specs]
  (let [{:keys [options arguments errors]} (cli/parse-opts args specs)]
    (when-let [e (or (seq errors)
                     (when (next arguments) [(str "unexpected argument " (pr-str (second arguments)))]))]
      (throw (ex-info (str/join "\n" e) {})))
    [options (first arguments)]))

(defn inputs-command
  "`fleur inputs DOC [--template | --samplesheet INPUT]` as a `cwl-runner`
   command line."
  [args]
  (let [[{:keys [template samplesheet backend]} doc] (subcommand-opts args inputs-options)]
    (when-not doc (throw (ex-info "which workflow?" {})))
    (concat (when backend ["--backend" backend])
            (cond samplesheet ["--make-samplesheet" samplesheet doc]
                  template ["--make-template" doc]
                  :else [doc "--help"]))))

(defn- subcommand!
  "Run `fleur CMD args`. Exits the JVM."
  [cmd args]
  (binding [*command* (str "fleur " cmd)]
    (if (= cmd "run")
      (run-cli args)
      (let [args (try
                   (case cmd
                     "version" ["--version"]
                     "rerun" (rerun-command args)
                     "inputs" (inputs-command args)
                     "report" (let [[options run] (subcommand-opts args report-options)]
                                (write-report! (cli-workdir options (effective-config options)) run (:output options))
                                nil)
                     "trace" (let [[options run] (subcommand-opts args trace-options)]
                               (write-trace! (cli-workdir options (effective-config options)) run (:output options)
                                             {:raw? (:raw options)})
                               nil))
                   (catch Exception e
                     (exit-error! 2 (str (ex-message e) "\n(see: " *command* " --help)"))))]
        (if args (run-cli args) (System/exit 0))))))

(defn -main [& args]
  (if-let [[_ cmd] (some->> (first args) (re-matches #"--fleur-command=(.*)"))]
    (let [[_ file] (some->> (second args) (re-matches #"--fleur-detached=(.*)"))]
      (binding [*detached* file]
        (subcommand! cmd (drop (if file 2 1) args))))
    (run-cli args)))
