(ns fleur.apptainer
  "Apptainer (and Singularity) support for the `:apptainer` container engine
   (see `fleur.container`).

   Images: a DockerRequirement's image (`debian:stable-slim`,
   `quay.io/biocontainers/samtools:1.17--h00cdaf9_0`, ...) is converted once
   into a SIF file in a cache directory, `<cacheDir>/<sanitized-image>.sif`,
   with `apptainer pull <tmp> docker://<image>`. Many tasks may need the same
   image at once (a scatter; several Fleur runs sharing a cache), so the pull
   is serialized per image — an in-JVM lock plus an exclusive file lock on
   `<sif>.lock` — and the SIF is written under a temporary name and atomically
   renamed into place: a reader never sees a half-written image. Pulling
   happens JVM-side (`prepare!`), i.e. on the submit host before any SLURM job
   is submitted, so compute nodes only read the cache (which must therefore be
   on a shared filesystem). Transient registry errors (e.g. Docker Hub's 429
   rate limit) are retried with backoff; if every pull fails and a local
   Docker daemon has the image, it is converted from `docker save` instead
   (`dockerDaemonFallback`). An image that already names a SIF file (`*.sif`)
   or a non-docker URI (`library://`, `oras://`, `shub://`, `docker-archive:`)
   is used/pulled as given.

   Execution mirrors the Docker semantics using the same engine-neutral plan
   (input mounts at `/var/lib/cwl/inputs/<n>/...`, outdir at the
   DockerRequirement's output directory, tmpdir at `/tmp`):

     env APPTAINERENV_VAR=value ... \\
       apptainer run|exec --no-eval --containall --cleanenv --home <host-out>:<outdir> \\
         --pwd <outdir> --bind host:container[:ro] ... \\
         [--net --network none] [--nv] <runOptions> <sif> <argv>

   - `apptainer run` for Docker-derived images (ENTRYPOINT/CMD honoured as
     `docker run` does), `apptainer exec` for native Apptainer images.
   - `--no-eval` (`noEval`, default true): the argv and environment reach the
     tool exactly as given. Without it, the runscript Apptainer generates for
     a Docker image joins the arguments into one string and `eval`s it, so
     quotes inside an argument (a `sh -c` script writing JSON, say) are lost,
     and `$...` in environment values is expanded. With `noEval: false` (an
     old Singularity without the flag) the runscript is still put into its
     OCI mode via `SINGULARITY_NO_EVAL=1` in the container environment.
   - `--containall` (= --contain --cleanenv --ipc --pid): no host $HOME, /tmp
     or environment leaks into the tool; `--cleanenv` is kept explicit so it
     survives `containall: false`.
   - Environment (EnvVarRequirement, CWL's TMPDIR) is passed as
     `APPTAINERENV_*` variables (`SINGULARITYENV_*` for the singularity
     binary) rather than `--env`, which splits values on commas. Apptainer
     refuses to override HOME that way, so CWL's HOME=runtime.outdir is set
     with `--home <host outdir>:<container outdir>`.
   - Network: CWL denies network unless NetworkAccess is requested. With
     `network: isolate` (default) that becomes `--net --network none`: a new
     network namespace with only loopback. Unlike bridge/CNI networks this
     needs no privileges — it works for unprivileged users in Apptainer's
     user-namespace mode, and the `none` network is not subject to the
     `allow net users/groups/networks` restrictions of setuid installs. On an
     old Singularity that rejects it, set `network: host` (no isolation).
   - GPUs: `--nv` when the task requests GPUs (cwltool's CUDARequirement or a
     step's `gpus` setting), or always/never with `nv`.
   - Bind paths containing `:` or `,` (which `--bind` cannot express) use
     `--mount type=bind,source=...,destination=...` instead.
   - The tool runs as the invoking user (Apptainer never switches users), so
     the plan's `:user` is ignored."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.log :as log])
  (:import [java.io File]
           [java.nio.channels FileChannel]
           [java.nio.file Files OpenOption StandardCopyOption StandardOpenOption]
           [java.util UUID]
           [java.util.concurrent ConcurrentHashMap TimeUnit]
           [java.util.concurrent.locks ReentrantLock]))

;;; ---------------------------------------------------------------------------
;;; Binary
;;; ---------------------------------------------------------------------------

(defn- on-path [name]
  (some (fn [dir]
          (let [f (io/file dir name)]
            (when (and (.isFile f) (.canExecute f)) (.getPath f))))
        (str/split (or (System/getenv "PATH") "") (re-pattern File/pathSeparator))))

(defn find-binary
  "The apptainer binary to use: `binary` if given, else `apptainer` on the
   PATH, else `singularity`. Throws a helpful error when neither is found."
  [binary]
  (or (when binary (or (on-path binary) (when (.canExecute (io/file binary)) binary)
                       (throw (ex-info (str "container engine apptainer: binary '" binary "' not found")
                                       {:binary binary}))))
      (when (on-path "apptainer") "apptainer")
      (when (on-path "singularity") "singularity")
      (throw (ex-info (str "container engine apptainer: neither 'apptainer' nor 'singularity' "
                           "is on the PATH (load the module, or set container.apptainer.binary)")
                      {}))))

(defn env-prefix
  "The environment-variable prefix the binary reads (`APPTAINERENV_` or
   `SINGULARITYENV_` for a singularity binary)."
  [binary]
  (if (str/includes? (.getName (io/file (str binary))) "singularity")
    "SINGULARITYENV_"
    "APPTAINERENV_"))

;;; ---------------------------------------------------------------------------
;;; Images and the SIF cache
;;; ---------------------------------------------------------------------------

(defn sif-file?
  "Whether `image` names an existing local SIF/image file."
  [image]
  (and (string? image)
       (re-find #"\.(sif|simg|img)$" image)
       (.isFile (io/file image))))

(defn image-uri
  "The pull URI for a DockerRequirement image: unchanged when it already has a
   scheme (`docker://`, `library://`, `oras://`, `docker-archive:`...), else
   `docker://<image>`."
  [image]
  (if (re-find #"^[a-z][a-z0-9+.-]*:(//)?" image)
    (if (re-find #"^[a-z][a-z0-9+.-]*://" image) image
        ;; `host:port/repo` or `repo:tag` look like a scheme but are docker refs
        (if (re-find #"^(docker-archive|docker-daemon|oci-archive|oci):" image) image (str "docker://" image)))
    (str "docker://" image)))

(defn sif-name
  "The cache file name for a pull `uri`: the reference without its scheme,
   with `:latest` added when it has no tag or digest, every character other
   than letters, digits, `.`, `_` and `-` replaced by `-`, plus `.sif`."
  [uri]
  (let [ref (str/replace uri #"^[a-z][a-z0-9+.-]*:(//)?" "")
        last-part (last (str/split ref #"/"))
        ref (if (and (str/starts-with? uri "docker://")
                     (not (str/includes? last-part ":"))
                     (not (str/includes? ref "@")))
              (str ref ":latest")
              ref)]
    (str (str/replace ref #"[^A-Za-z0-9._-]" "-") ".sif")))

(defn- run-cmd
  "Run `argv`, returning `{:exit :out}` (stdout+stderr). Kills it after
   `timeout-s` seconds (exit -1)."
  [argv timeout-s]
  (let [log (File/createTempFile "fleur-apptainer" ".log")]
    (try
      (let [p (-> (ProcessBuilder. ^java.util.List (vec argv))
                  (.redirectErrorStream true)
                  (.redirectOutput log)
                  (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                  .start)
            done? (.waitFor p (long timeout-s) TimeUnit/SECONDS)]
        (when-not done? (.destroyForcibly p) (.waitFor p))
        {:exit (if done? (.exitValue p) -1)
         :out (str (slurp log) (when-not done? (str "\n(timed out after " timeout-s "s)")))})
      (finally (.delete log)))))

(defn- docker-image-present? [image]
  (try (zero? (:exit (run-cmd ["docker" "image" "inspect" image] 60)))
       (catch Exception _ false)))

(defn- build-from-docker-daemon!
  "Convert `image` from the local Docker daemon (`docker save`) into `dest`."
  [binary image dest timeout-s]
  (let [tar (str dest ".tar")]
    (try
      (let [save (run-cmd ["docker" "save" "-o" tar image] timeout-s)]
        (if (zero? (:exit save))
          (run-cmd [binary "build" "--force" dest (str "docker-archive://" tar)] timeout-s)
          save))
      (finally (io/delete-file tar true)))))

(def ^:private locks (ConcurrentHashMap.))

(defn- jvm-lock ^ReentrantLock [path]
  (.computeIfAbsent ^ConcurrentHashMap locks path
                    (reify java.util.function.Function (apply [_ _] (ReentrantLock.)))))

(defn- with-file-lock
  "Call `f` holding an exclusive lock on `lock-path` (in this JVM and, via
   `FileChannel/lock`, across processes)."
  [lock-path f]
  (let [l (jvm-lock lock-path)]
    (.lock l)
    (try
      (with-open [ch (FileChannel/open (.toPath (io/file lock-path))
                                       (into-array OpenOption [StandardOpenOption/CREATE
                                                               StandardOpenOption/WRITE]))]
        (let [fl (.lock ch)]
          (try (f) (finally (.release fl)))))
      (finally (.unlock l)))))

(defn ensure-sif!
  "Make the SIF for `image` available in `cache-dir` and return its path (or
   `image` itself when it is a local SIF file). Options: `:binary`, `:retries`
   (pull attempts after the first, default 3), `:timeout` (seconds per pull,
   default 3600), `:docker-fallback?` (default true), `:backoff-ms` (first
   retry delay, doubling; default 5000)."
  [image cache-dir {:keys [binary retries timeout docker-fallback? backoff-ms]
                    :or {retries 3 timeout 3600 docker-fallback? true backoff-ms 5000}}]
  (if (sif-file? image)
    (.getPath (.getAbsoluteFile (io/file image)))
    (let [uri (image-uri image)
          dir (doto (.getAbsoluteFile (io/file cache-dir)) .mkdirs)
          target (io/file dir (sif-name uri))
          path (.getPath target)]
      (when-not (.isFile target)
        (with-file-lock
          (str path ".lock")
          (fn []
            ;; another task/process may have pulled it while we waited
            (when-not (.isFile target)
              (log/image-pull! {:image image :engine :apptainer :sif path})
              (let [tmp (io/file dir (str "." (.getName target) ".tmp-" (UUID/randomUUID)))
                    pull #(run-cmd [binary "pull" "--force" (.getPath tmp) uri] timeout)
                    res (loop [i 0 delay backoff-ms]
                          (let [r (pull)]
                            (if (or (zero? (:exit r)) (>= i retries))
                              r
                              (do (log/executor-warning!
                                   {:message (str "apptainer pull " uri " failed (attempt " (inc i) "/"
                                                  (inc retries) "), retrying in " (quot delay 1000) "s: "
                                                  (last (str/split-lines (str/trim (:out r)))))})
                                  (Thread/sleep (long delay))
                                  (recur (inc i) (* 2 delay))))))
                    res (if (and (not (zero? (:exit res)))
                                 docker-fallback?
                                 (str/starts-with? uri "docker://")
                                 (docker-image-present? (subs uri (count "docker://"))))
                          (do (log/executor-warning!
                               {:message (str "apptainer pull " uri " failed; converting the image from "
                                              "the local Docker daemon instead")})
                              (build-from-docker-daemon! binary (subs uri (count "docker://"))
                                                         (.getPath tmp) timeout))
                          res)]
                (when-not (and (zero? (:exit res)) (.isFile tmp))
                  (io/delete-file tmp true)
                  (throw (ex-info (str "could not pull container image " uri " with " binary ":\n"
                                       (str/join "\n" (take-last 10 (str/split-lines (str (:out res))))))
                                  {:image image :uri uri :exit (:exit res)})))
                (Files/move (.toPath tmp) (.toPath target)
                            (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE])))))))
      (log/image-ready! {:image image :path path})
      path)))

;;; ---------------------------------------------------------------------------
;;; exec argv
;;; ---------------------------------------------------------------------------

(defn- needs-mount-syntax? [{:keys [host container]}]
  (boolean (re-find #"[:,]" (str host container))))

(defn- csv-field
  "A field for `--mount`'s CSV syntax, quoted when it contains a comma or quote."
  [s]
  (if (re-find #"[,\"]" s) (str "\"" (str/replace s "\"" "\"\"") "\"") s))

(defn mount-args
  "`--bind host:container[:ro]` for one planned mount, or `--mount
   type=bind,source=...,destination=...[,ro]` when a path contains `:`/`,`."
  [{:keys [host container mode] :as m}]
  (if (needs-mount-syntax? m)
    ["--mount" (str/join "," (cond-> ["type=bind"
                                      (csv-field (str "source=" host))
                                      (csv-field (str "destination=" container))]
                               (= mode "ro") (conj "ro")))]
    ["--bind" (str host ":" container (when (= mode "ro") ":ro"))]))

(defn action
  "`run` for an image converted from Docker (its runscript is the image's
   ENTRYPOINT/CMD, and arguments replace CMD — exactly `docker run`
   semantics, which CWL's DockerRequirement assumes), `exec` for native
   Apptainer images (a local `.sif`, `library://`, `oras://`, `shub://`),
   whose runscript may be anything."
  [image]
  (let [uri (when (string? image) (image-uri image))]
    (if (and uri (not (sif-file? image))
             (re-find #"^(docker|docker-archive|docker-daemon|oci|oci-archive):" uri))
      "run"
      "exec")))

(defn exec-argv
  "The full `apptainer run`/`exec` invocation for `spec` (a container plan, see
   `fleur.container`, with `:sif`, `:binary` and `:engine-opts` from
   `prepare!`) running `argv`. Pure."
  [spec argv]
  (let [{:keys [binary sif mounts workdir outdir env network? gpus image]} spec
        {:keys [containall cleanenv runOptions binds network nv noEval]
         :or {containall true cleanenv true network :isolate nv :auto noEval true}} (:engine-opts spec)
        home (get env "HOME")
        home-mount (some #(when (= (:container %) home) %) mounts)
        env (cond-> (dissoc env "HOME")
              ;; runscript OCI mode (no eval of args) where --no-eval isn't used
              (and (not noEval) (= "run" (action image))) (assoc "SINGULARITY_NO_EVAL" "1"))
        prefix (env-prefix binary)
        gpu? (case (keyword (name nv))
               :always true
               :never false
               (boolean (and gpus (pos? gpus))))]
    (vec (concat
          (when (seq env)
            (cons "env" (map (fn [[k v]] (str prefix k "=" v)) (sort-by key env))))
          [binary (action image)]
          (when noEval ["--no-eval"])
          (when containall ["--containall"])
          (when cleanenv ["--cleanenv"])
          (if home-mount
            ["--home" (str (:host home-mount) ":" home)]
            (when home ["--no-home"]))
          ["--pwd" (or workdir outdir)]
          (mapcat mount-args mounts)
          (mapcat (fn [b] ["--bind" b]) binds)
          (when (and (not network?) (not= :host (keyword (name network))))
            ["--net" "--network" "none"])
          (when gpu? ["--nv"])
          runOptions
          [sif]
          argv))))
