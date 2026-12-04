(ns fleur.container
  "The container-runtime seam: how a task's command runs inside a container.

   A tool with a `DockerRequirement` gets a *container spec* (plain data, stored
   in the task and `.task.edn`), planned engine-agnostically by `plan`:

     {:engine   :docker              ; which runtime renders it
      :image    \"debian:stable-slim\" ; image reference
      :pull     \"debian:stable-slim\" ; dockerPull (nil for a dockerImageId)
      :outdir   \"/var/spool/cwl\"     ; runtime.outdir inside the container
      :tmpdir   \"/tmp\"               ; runtime.tmpdir inside the container
      :workdir  \"/var/spool/cwl\"     ; container working directory
      :mounts   [{:host \"/abs\" :container \"/var/lib/cwl/inputs/0/x\" :mode \"ro\"} ...]
      :path-map {host-path container-path}
      :user     \"1000:1000\"          ; run as (nil = image default)
      :network? false                ; CWL NetworkAccess
      :env      {\"VAR\" \"value\"}     ; EnvVarRequirement
      :name     \"fleur-<hash>\"}       ; container name (set by fleur.task)

   Engines implement these multimethods, dispatching on `:engine`:
   - `prepare!`  make the image available (e.g. `docker pull`), JVM-side, before
                 the task is submitted;
   - `wrap-argv` the full invocation for `.command.run`: the engine's prefix
                 (mounts, user, network, env, workdir, image) followed by the
                 tool's argv;
   - `kill-argv` a command that force-stops the container on cancellation.
   Mounts stay data until `wrap-argv` renders them, so the `:apptainer` engine
   (`fleur.apptainer`) renders the same spec as `--bind` flags. Engine
   settings (e.g. the apptainer `cacheDir`) travel in the spec's
   `:engine-opts`."
  (:require [fleur.apptainer :as apptainer]
            [fleur.docker :as docker]
            [fleur.expression :as expr]
            [fleur.runtime :as rt]))

(def default-engine :docker)

(defn requirement
  "The tool's container requirement (CWL `DockerRequirement`, from requirements
   or hints), or nil when the tool runs on the host."
  [tool]
  (docker/docker-requirement tool))

(defn network-enabled?
  "Whether the tool may use the network: a `NetworkAccess` requirement with a
   truthy `networkAccess` (possibly an expression, evaluated against `context`).
   CWL's default is no network."
  [tool context js?]
  (let [v (:networkAccess (rt/find-requirement tool "NetworkAccess"))]
    (boolean (if (and context (string? v))
               (expr/evaluate v context {:js? js?})
               v))))

(defn plan
  "Plan the container spec for `tool` (inputs already resolved to host paths)
   whose host runtime directories are `host-outdir`/`host-tmpdir`. Network and
   env are filled in by the caller once the container-side evaluation context
   exists. Options: `:container-engine` (default `:docker`), `:match-user?`
   (default true: run as the invoking uid:gid so outputs aren't root-owned),
   `:docker-user` (explicit user, overriding `:match-user?`)."
  [tool req host-outdir host-tmpdir {:keys [container-engine match-user? docker-user]
                                     :or {match-user? true}}]
  (let [image (docker/docker-image req)
        c-outdir (docker/container-outdir req)
        c-tmpdir docker/default-container-tmpdir
        {:keys [mounts path-map]} (docker/plan-mounts tool host-outdir host-tmpdir
                                                      c-outdir c-tmpdir)]
    (when-not image
      (throw (ex-info "DockerRequirement specifies no image (need dockerImageId or dockerPull)"
                      {:requirement req})))
    {:engine (or container-engine default-engine)
     :image image
     :pull (:dockerPull req)
     :outdir c-outdir
     :tmpdir c-tmpdir
     :workdir c-outdir
     :mounts mounts
     :path-map path-map
     :user (or docker-user (when match-user? (docker/current-user)))
     :network? false
     :env {}}))

(defmulti kill-argv
  "An argv that forcibly stops the spec's container (by its `:name`), run by
   an executor when a task is cancelled or times out — killing the container
   client alone may leave the container running. nil if not needed."
  :engine)

(defmulti prepare!
  "Make the spec's image available locally (JVM-side, before submission).
   Returns the spec."
  :engine)

(defmulti wrap-argv
  "The full container invocation for `.command.run`: the engine prefix followed
   by `argv` (the tool's command line, with container paths)."
  (fn [spec _argv] (:engine spec)))

;;; ---------------------------------------------------------------------------
;;; Docker
;;; ---------------------------------------------------------------------------

(defmethod prepare! :docker [spec]
  (docker/ensure-image! (cond-> {:dockerImageId (:image spec)}
                          (:pull spec) (assoc :dockerPull (:pull spec))))
  spec)

(defmethod wrap-argv :docker [spec argv]
  (docker/docker-run-argv (:image spec) (:mounts spec) (:workdir spec) argv
                          {:user (:user spec)
                           :network (when-not (:network? spec) "none")
                           :env (:env spec)
                           :name (:name spec)}))

(defmethod kill-argv :docker [spec]
  (when (:name spec) ["docker" "rm" "-f" (:name spec)]))

;;; ---------------------------------------------------------------------------
;;; Apptainer / Singularity (see fleur.apptainer)
;;; ---------------------------------------------------------------------------

(defmethod prepare! :apptainer [spec]
  (let [o (:engine-opts spec)
        bin (apptainer/find-binary (:binary o))
        sif (apptainer/ensure-sif! (:image spec)
                                   (or (:cacheDir o) "sif")
                                   (cond-> {:binary bin}
                                     (:pullRetries o) (assoc :retries (:pullRetries o))
                                     (:pullTimeout o) (assoc :timeout (long (:pullTimeout o)))
                                     (contains? o :dockerDaemonFallback)
                                     (assoc :docker-fallback? (:dockerDaemonFallback o))))]
    (assoc spec :binary bin :sif sif)))

(defmethod wrap-argv :apptainer [spec argv]
  (apptainer/exec-argv spec argv))

;; Killing the `apptainer exec` process tree stops the container (its PID
;; namespace dies with it): no separate kill command.
(defmethod kill-argv :apptainer [_] nil)

(defmethod kill-argv :default [_] nil)

(defmethod prepare! :default [spec]
  (throw (ex-info (str "unsupported container engine: " (pr-str (:engine spec))) {:spec spec})))

(defmethod wrap-argv :default [spec _]
  (throw (ex-info (str "unsupported container engine: " (pr-str (:engine spec))) {:spec spec})))
