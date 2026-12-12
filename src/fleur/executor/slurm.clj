(ns fleur.executor.slurm
  "The SLURM executor: submits each task's `.command.run` as a batch job and
   tracks it until it finishes.

   Submission. Before submitting, the task's `.command.run` gets an `#SBATCH`
   header (`fleur.workdir/render-sbatch-header`): job name
   `<jobNamePrefix>-<run-name>-<step>`, `--chdir` = the task dir, the
   wrapper's output into `.command.log`, `--cpus-per-task`, `--mem` (MiB),
   `--time` (from ToolTimeLimit or the config's step `time`), `--gres=gpu:N`,
   and partition/account/qos/clusterOptions (the config's `slurm` section,
   overridden per step by the task's `:executor-opts`). Jobs are submitted by
   one submitter thread with `sbatch --parsable`, at most `queueSize` jobs in
   the queue at once and at most `submitRateLimit` submissions per period; a
   failing `sbatch` is retried with exponential backoff (a busy controller is
   common) before the task fails. The job id is logged and recorded in the
   task's `.task.edn` (`:slurm-job-id`).

   Tracking. One poller thread per executor, every `pollInterval`, runs one
   `squeue -h -t all -o '%i %T' -u <user>` for all jobs (`-t all` also lists
   recently finished jobs with their final state). A job is complete when it
   has left the queue (absent, or in a final state) AND its `.exitcode` is
   present — the exit status the wrapper wrote on the shared filesystem,
   which is authoritative. Since a compute node's write may take a while to
   become visible on the submit host (NFS attribute caching), a job that
   finished without a visible `.exitcode` is waited for up to
   `exitcodeReadTimeout`. A job killed by SLURM never writes `.exitcode`
   (OUT_OF_MEMORY, TIMEOUT, NODE_FAIL, CANCELLED, PREEMPTED, ...): its final
   state and exit code come from squeue or, once it has aged out of squeue,
   from `sacct` (falling back to `scontrol show job` when accounting is
   disabled), and the result carries a `:reason` (`:oom`, `:timeout`,
   `:node-fail`, `:preempted`, `:killed`) so the engine's retry policy can act
   (see `fleur.task/run`). A failed `squeue` poll is logged and skipped,
   never fatal.

   Result map (in addition to the `fleur.executor` keys): `:job-id`,
   `:state` (the final SLURM state, when known) and `:reason`.

   Cancellation. `cancel!` drops a not-yet-submitted task or `scancel`s its
   job; `shutdown!` scancels everything. A JVM shutdown hook (registered while
   the executor is open) scancels in-flight jobs when the JVM exits early
   (Ctrl-C).

   Commands are configurable (`commands: {sbatch: [...], squeue: ...}`) so a
   site wrapper — or the fake shims in `test/resources/fake-slurm/` — can be
   used."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.executor :as ex]
            [fleur.log :as log]
            [fleur.workdir :as wd])
  (:import [java.io File]
           [java.util.concurrent CancellationException CompletableFuture Semaphore TimeUnit]))

;;; ---------------------------------------------------------------------------
;;; Commands
;;; ---------------------------------------------------------------------------

(def default-commands
  {:sbatch ["sbatch"] :squeue ["squeue"] :sacct ["sacct"]
   :scancel ["scancel"] :scontrol ["scontrol"] :sinfo ["sinfo"]})

(defn run-command
  "Run `argv` (a vector of strings), returning `{:exit :out :err}`. Killed
   after `timeout-s` seconds (exit -1, `:err` says so). Never throws."
  [argv timeout-s]
  (try
    (let [out (File/createTempFile "fleur-slurm" ".out")
          err (File/createTempFile "fleur-slurm" ".err")]
      (try
        (let [p (-> (ProcessBuilder. ^java.util.List (mapv str argv))
                    (.redirectOutput out)
                    (.redirectError err)
                    (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                    .start)
              done? (.waitFor p (long timeout-s) TimeUnit/SECONDS)]
          (when-not done? (.destroyForcibly p) (.waitFor p))
          {:exit (if done? (.exitValue p) -1)
           :out (slurp out)
           :err (str (slurp err) (when-not done? (str "timed out after " timeout-s "s")))})
        (finally (.delete out) (.delete err))))
    (catch Exception e
      {:exit -1 :out "" :err (str (.getMessage e))})))

(defn- cmd [cfg k & args]
  (into (vec (get-in cfg [:commands k] (default-commands k))) (map str args)))

(defn- one-line [s]
  (let [s (str/trim (str s))]
    (if (str/blank? s) "(no output)" (last (str/split-lines s)))))

;;; ---------------------------------------------------------------------------
;;; SLURM states
;;; ---------------------------------------------------------------------------

(def active-states
  "Job states in which the job is still queued or running."
  #{"PENDING" "RUNNING" "CONFIGURING" "COMPLETING" "SUSPENDED" "REQUEUED"
    "REQUEUE_HOLD" "REQUEUE_FED" "RESIZING" "SIGNALING" "STAGE_OUT" "STOPPED"
    "RESV_DEL_HOLD" "SPECIAL_EXIT" "POWER_UP_NODE" "UPDATE_DB"})

(def failure-reasons
  "Final states in which SLURM killed (or never ran) the job -> `:reason`."
  {"OUT_OF_MEMORY" :oom
   "TIMEOUT" :timeout
   "DEADLINE" :timeout
   "NODE_FAIL" :node-fail
   "BOOT_FAIL" :node-fail
   "PREEMPTED" :preempted
   "CANCELLED" :killed
   "REVOKED" :killed
   "FAILED" :failed})

(def ^:private stepd-kill-patterns
  "slurmstepd messages in the job's output (`.command.log`) that say why SLURM
   killed it — the only clue when the final state is a bare FAILED/CANCELLED
   (e.g. memory enforced by polling without cgroups)."
  [[#"(?i)exceeded (job|step) memory limit|oom[- ]kill|out[- ]of[- ]memory" :oom]
   [#"DUE TO TIME LIMIT" :timeout]
   [#"DUE TO NODE FAILURE" :node-fail]
   [#"DUE TO PREEMPTION" :preempted]])

(defn stepd-kill-reason
  "The kill reason found in slurmstepd messages in `log` (a string), or nil."
  [log]
  (when log
    (some (fn [[re reason]] (when (re-find re log) reason)) stepd-kill-patterns)))

(defn normalize-state
  "`CANCELLED by 1000`, `CANCELLED+`, `out_of_memory` -> `CANCELLED`, ...;
   nil for blank."
  [s]
  (when-let [w (first (str/split (str/trim (str s)) #"\s+"))]
    (when-not (str/blank? w)
      (str/upper-case (str/replace w #"\+$" "")))))

(defn parse-squeue
  "`{job-id state}` from `squeue -h -o '%i %T'` output."
  [out]
  (into {}
        (for [line (str/split-lines (str out))
              :let [[id st] (str/split (str/trim line) #"\s+")]
              :when (and (seq id) st)]
          [id (normalize-state st)])))

(defn- parse-exit-code
  "SLURM's `code:signal` -> an exit status (128+signal when signalled)."
  [s]
  (when-let [[_ c sig] (re-matches #"\s*(\d+):(\d+)\s*" (str s))]
    (let [c (Long/parseLong c) sig (Long/parseLong sig)]
      (if (pos? sig) (+ 128 sig) c))))

(defn parse-sacct
  "`{job-id {:state :exit}}` from `sacct -n -P -X -o JobID,State,ExitCode`
   output (job steps like `123.batch` are ignored)."
  [out]
  (into {}
        (for [line (str/split-lines (str out))
              :let [[id st code] (str/split (str/trim line) #"\|")]
              :when (and (seq id) (re-matches #"[0-9_]+" id) st)]
          [id {:state (normalize-state st) :exit (parse-exit-code code)}])))

(defn parse-scontrol
  "`{:state :exit}` from `scontrol show job -o <id>` output, or nil."
  [out]
  (let [st (second (re-find #"JobState=(\S+)" (str out)))
        code (second (re-find #"\bExitCode=(\S+)" (str out)))]
    (when st {:state (normalize-state st) :exit (parse-exit-code code)})))

;;; ---------------------------------------------------------------------------
;;; Executor
;;; ---------------------------------------------------------------------------

(def defaults
  {:queueSize 100
   :pollInterval 10.0
   :exitcodeReadTimeout 270.0
   :jobNamePrefix "fleur"
   :command-timeout 60
   :submit-retries 5
   :retry-backoff-ms 2000
   :poll-warn-after 3})

(defn- now [] (System/currentTimeMillis))

(defn- sleep-ms [ms] (when (pos? ms) (Thread/sleep (long ms))))

(defn permanent-sbatch-error?
  "Whether sbatch's output reports a problem that retrying cannot fix (an
   invalid partition/account/qos, an unsatisfiable request), as opposed to a
   transient one (slurmctld busy or unreachable, a submit limit reached)."
  [s]
  (boolean
   (re-find #"(?i)invalid (partition|account|qos|feature|generic resource|gres|time limit|node name|wckey|job array)|requested node configuration is not available|more processors requested than permitted|memory specification can not be satisfied|invalid account or account/partition combination"
            (str s))))

(defn- describe-opts
  "A short description of a job's SLURM placement options, for error messages."
  [{:keys [partition account qos clusterOptions]}]
  (let [parts (cond-> []
                partition (conj (str "partition=" partition))
                account (conj (str "account=" account))
                qos (conj (str "qos=" qos))
                (seq clusterOptions) (conj (str "clusterOptions=" (str/join " " clusterOptions))))]
    (if (seq parts) (str/join ", " parts) "no partition/account/qos set")))

(defn cluster-partitions
  "The partition names `sinfo` reports, or nil when sinfo is unavailable."
  [cfg]
  (let [r (run-command (cmd cfg :sinfo "-h" "-o" "%R") (or (:command-timeout cfg) 30))]
    (when (zero? (:exit r))
      (let [ps (into #{} (comp (map str/trim) (remove str/blank?)) (str/split-lines (:out r)))]
        (when (seq ps) ps)))))

(defn preflight!
  "Check before anything is submitted that every partition the config names
   exists on the cluster. `partitions` is a seq of `[partition source]`, where
   source says where in the config it came from (e.g. `steps.\"sort*\"`).
   Throws an ex-info naming each unknown partition and its source; does
   nothing when sinfo is unavailable."
  [cfg partitions]
  (when-let [known (and (seq partitions) (cluster-partitions cfg))]
    (let [bad (remove (comp known first) partitions)]
      (when (seq bad)
        (throw (ex-info (str (str/join "; " (for [[p src] bad]
                                             (str "partition \"" p "\" (from " src ") does not exist on this cluster")))
                             " (available: " (str/join ", " (sort known)) ")")
                        {:fleur/error :config :unknown-partitions (mapv first bad)}))))))

(defn- job-opts
  "SLURM options for a task: the executor config, with the task's
   `:executor-opts` (step settings) on top (clusterOptions are appended)."
  [cfg task]
  (let [o (:executor-opts task)]
    {:job-name (wd/slurm-job-name (:jobNamePrefix cfg) (:run-name cfg) (:label task) (:tag task))
     :partition (or (:partition o) (:partition cfg))
     :account (or (:account o) (:account cfg))
     :qos (or (:qos o) (:qos cfg))
     :clusterOptions (into (vec (:clusterOptions cfg)) (:clusterOptions o))}))

(defprotocol ^:private Internal
  (submit-loop [ex])
  (poll-loop [ex])
  (poll-once [ex])
  (finish! [ex id result])
  (scancel! [ex job-ids]))

(defrecord SlurmExecutor [cfg state ^java.util.concurrent.LinkedBlockingQueue pending
                          ^Semaphore slots threads hook]
  ex/Executor
  (submit! [this task]
    (let [fut (CompletableFuture.)
          id (:id task)]
      (when (:shutdown? @state)
        (throw (ex-info "executor is shut down" {:task-id id})))
      (swap! state assoc-in [:jobs id] {:task task :future fut :status :queued
                                        :queued-ms (now)})
      (.put pending id)
      fut))

  (cancel! [this task-id]
    (when-let [j (get-in @state [:jobs task-id])]
      (swap! state assoc-in [:jobs task-id :cancelled?] true)
      (when-let [job-id (:job-id j)]
        (scancel! this [job-id]))
      (finish! this task-id ::cancelled))
    nil)

  (shutdown! [this]
    (when-not (:shutdown? @state)
      (swap! state assoc :shutdown? true)
      (let [jobs (:jobs @state)
            job-ids (keep (comp :job-id val) jobs)]
        (doseq [id (keys jobs)] (swap! state assoc-in [:jobs id :cancelled?] true))
        (when (seq job-ids) (scancel! this job-ids))
        (doseq [id (keys jobs)] (finish! this id ::cancelled)))
      (doseq [^Thread t @threads] (.interrupt t))
      (when-let [h @hook]
        (try (.removeShutdownHook (Runtime/getRuntime) h) (catch IllegalStateException _ nil))))
    nil)

  Internal
  (submit-loop [this]
    (let [rate (:submitRateLimit cfg)
          gap-ms (when rate (long (/ (* 1000.0 (:per-secs rate)) (:n rate))))]
      (loop [last-submit 0]
        (when-not (:shutdown? @state)
          (let [id (.poll pending 500 TimeUnit/MILLISECONDS)
                live? #(let [j (get-in @state [:jobs id])]
                         (and j (not (:cancelled? j)) (not (:shutdown? @state))))]
            (if-not (and id (live?))
              (recur last-submit)
              ;; queue-size cap: one permit per job in the SLURM queue
              (let [acquired? (loop []
                                (cond
                                  (not (live?)) false
                                  (.tryAcquire slots 500 TimeUnit/MILLISECONDS) true
                                  :else (recur)))]
                (if-not acquired?
                  (recur last-submit)
                  (let [_ (when gap-ms (sleep-ms (- (+ last-submit gap-ms) (now))))
                        task (get-in @state [:jobs id :task])
                        dir (:dir task)
                        _ (swap! state assoc-in [:jobs id :slot?] true)
                        result (try
                                 (wd/add-header! dir (wd/render-sbatch-header task (job-opts cfg task)))
                                 (loop [attempt 1 backoff (:retry-backoff-ms cfg)]
                                   (let [r (run-command (cmd cfg :sbatch "--parsable" (wd/path dir :command-run))
                                                        (:command-timeout cfg))
                                         job-id (first (str/split (str/trim (:out r)) #"[;\s]"))]
                                     (cond
                                       (and (zero? (:exit r)) (re-matches #"\d+(_\d+)?" (str job-id)))
                                       {:job-id job-id}

                                       (or (>= attempt (:submit-retries cfg)) (not (live?))
                                           (permanent-sbatch-error? (str (:err r) "\n" (:out r))))
                                       {:error (str "sbatch failed (exit " (:exit r) "): "
                                                    (one-line (str (:err r) "\n" (:out r)))
                                                    " [" (describe-opts (job-opts cfg task)) "]"
                                                    (when (permanent-sbatch-error? (str (:err r) "\n" (:out r)))
                                                      (str "; check the `slurm:` and `steps:` settings in your"
                                                           " config (see `cwl-runner --show-config`)")))}

                                       :else
                                       (do (log/executor-warning!
                                            {:message (str "sbatch failed for " (:label task) " (attempt "
                                                           attempt "/" (:submit-retries cfg) "), retrying in "
                                                           (quot backoff 1000) "s: " (one-line (:err r)))})
                                           (sleep-ms backoff)
                                           (recur (inc attempt) (min 60000 (* 2 backoff)))))))
                                 (catch Throwable t {:error (str "cannot submit task: " (.getMessage t))}))]
                    (if-let [job-id (:job-id result)]
                      (let [t (now)]
                        (swap! state update-in [:jobs id] assoc :job-id job-id :status :pending
                               :submitted-ms t)
                        (try (wd/write-task-edn! (assoc task :slurm-job-id job-id))
                             (catch Exception _ nil))
                        (log/task-submitted! {:step (:label task) :job-id job-id :workdir dir
                                              :task-id id})
                        (log/task-state! {:step (:label task) :tag (:tag task) :job-id job-id :state :pending
                                          :workdir dir})
                        ;; cancelled while sbatch was running
                        (when (get-in @state [:jobs id :cancelled?])
                          (scancel! this [job-id])
                          (finish! this id ::cancelled))
                        (recur t))
                      (do (finish! this id (ex-info (str (:label task) ": " (:error result))
                                                    {:task-id id :workdir dir}))
                          (recur last-submit))))))))))))

  (poll-loop [this]
    (let [interval (long (* 1000 (:pollInterval cfg)))]
      (while (not (:shutdown? @state))
        (try
          (poll-once this)
          (catch InterruptedException _ nil)
          (catch Throwable t
            (log/executor-warning! {:message (str "SLURM poll failed: " (.getMessage t))})))
        (try (Thread/sleep interval) (catch InterruptedException _ nil)))))

  (poll-once [this]
    (let [tracked (into {} (filter (fn [[_ j]] (and (:job-id j) (not (:cancelled? j))))) (:jobs @state))]
      (when (seq tracked)
        (let [r (run-command (cmd cfg :squeue "-h" "-t" "all" "-o" "%i %T" "-u" (:user cfg))
                             (:command-timeout cfg))
              squeue (when (zero? (:exit r)) (parse-squeue (:out r)))
              t (now)
              _ (if squeue
                  (swap! state assoc :poll-failures 0)
                  (let [n (:poll-failures (swap! state update :poll-failures (fnil inc 0)))]
                    (when (= n (:poll-warn-after cfg))
                      (log/executor-warning!
                       {:message (str "squeue failed " n " times in a row (exit " (:exit r) "): "
                                      (one-line (:err r)) "; still waiting")}))))
              squeue-down? (>= (or (:poll-failures @state) 0) (:poll-warn-after cfg))
              ;; first pass: squeue states and .exitcode files
              unresolved
              (reduce
               (fn [acc [id {:keys [job-id task status] :as j}]]
                 (let [st (get squeue job-id)
                       dir (:dir task)
                       ;; only look for .exitcode once the job has left the queue:
                       ;; probing a not-yet-existing file on NFS can cache a
                       ;; negative lookup on this host and delay seeing it later
                       code* (delay (wd/read-exitcode dir))
                       known-final (or (when (and st (not (active-states st))) st) (:final-state j))]
                   (cond
                     ;; still in the queue
                     (and st (active-states st))
                     (let [s (if (= st "PENDING") :pending :running)]
                       (when (not= s status)
                         (swap! state update-in [:jobs id] merge
                                (cond-> {:status s} (= s :running) (assoc :start-ms t)))
                         (log/task-state! {:step (:label task) :tag (:tag task) :job-id job-id :state s :workdir dir}))
                       acc)

                     ;; squeue unavailable: decide only on .exitcode, and only once
                     ;; polling has failed repeatedly (otherwise just wait)
                     (nil? squeue)
                     (do (when (and squeue-down? @code*)
                           (finish! this id {:exit @code* :state known-final}))
                         acc)

                     ;; left the queue with an exit code: done
                     @code*
                     (do (finish! this id {:exit @code* :state known-final}) acc)

                     ;; killed by SLURM (no .exitcode will come)
                     (and known-final (not= "COMPLETED" known-final) (not= "FAILED" known-final))
                     (do (finish! this id {:state known-final :exit (:final-exit j)}) acc)

                     :else
                     (do (when-not (:left-ms j)
                           (swap! state update-in [:jobs id] assoc :left-ms t))
                         (when known-final
                           (swap! state update-in [:jobs id] assoc :final-state known-final))
                         (conj acc id)))))
               []
               tracked)
              ;; second pass: final state from accounting for jobs gone from squeue
              need-acct (filter #(and (nil? (get-in @state [:jobs % :final-state]))
                                      (get-in @state [:jobs % :job-id]))
                                unresolved)
              acct (when (seq need-acct)
                     (let [ids (map #(get-in @state [:jobs % :job-id]) need-acct)
                           r (run-command (cmd cfg :sacct "-n" "-P" "-X" "-o" "JobID,State,ExitCode"
                                               "-j" (str/join "," ids))
                                          (:command-timeout cfg))
                           parsed (when (zero? (:exit r)) (parse-sacct (:out r)))]
                       (merge (into {} (for [jid ids
                                             :when (not (contains? parsed jid))
                                             :let [s (run-command (cmd cfg :scontrol "show" "job" "-o" jid)
                                                                  (:command-timeout cfg))
                                                   info (when (zero? (:exit s)) (parse-scontrol (:out s)))]
                                             :when info]
                                         [jid info]))
                              parsed)))]
          (doseq [id unresolved
                  :let [j (get-in @state [:jobs id])]
                  :when j]
            (let [info (get acct (:job-id j))
                  final (or (:final-state j)
                            (when (and info (not (active-states (:state info)))) (:state info)))
                  code (wd/read-exitcode (:dir (:task j)))]
              (when info
                (swap! state update-in [:jobs id] assoc :final-exit (:exit info)))
              (cond
                (and info (active-states (:state info)))
                ;; squeue lag: accounting still has it queued/running
                (swap! state update-in [:jobs id] dissoc :left-ms)

                code (finish! this id {:exit code :state final})

                (and final (not (#{"COMPLETED" "FAILED"} final)))
                (finish! this id {:state final :exit (:exit info)})

                ;; FAILED without .exitcode, and slurmstepd said why it killed it
                (and final (not= "COMPLETED" final)
                     (stepd-kill-reason (wd/read-tail (wd/path (:dir (:task j)) :log) 50)))
                (finish! this id {:state final :exit (or (:final-exit j) (:exit info))
                                  :log-reason (stepd-kill-reason
                                               (wd/read-tail (wd/path (:dir (:task j)) :log) 50))})

                (> (- t (:left-ms j t)) (* 1000 (:exitcodeReadTimeout cfg)))
                (finish! this id {:state final :exit (or (:final-exit j) (:exit info))
                                  :missing-exitcode? true})

                :else
                (when final (swap! state update-in [:jobs id] assoc :final-state final)))))))))

  (finish! [this id result]
    (let [[old _] (swap-vals! state update :jobs dissoc id)
          j (get-in old [:jobs id])]
      (when j
        (when (:slot? j) (.release slots))
        (let [^CompletableFuture fut (:future j)
              task (:task j)]
          (cond
            (= ::cancelled result)
            (.completeExceptionally fut (CancellationException. (str "task " id " cancelled")))

            (instance? Throwable result)
            (.completeExceptionally fut result)

            :else
            (let [t (now)
                  {:keys [exit state missing-exitcode? log-reason]} result
                  wrapper-timeout? (and (= 124 exit) (.exists (io/file (wd/path (:dir task) :timedout))))
                  reason (cond
                           wrapper-timeout? :timeout
                           log-reason log-reason
                           missing-exitcode? :missing-exitcode
                           (and exit (zero? exit)) nil
                           :else (get failure-reasons state (when (nil? exit) :killed)))
                  start (or (:start-ms j) (:submitted-ms j) t)]
              (.complete fut (cond-> {:task-id id
                                      :exit (cond
                                              (and log-reason (or (nil? exit) (zero? exit)))
                                              (if (= :oom log-reason) 137 -1)
                                              missing-exitcode? -1
                                              exit exit
                                              (= :oom reason) 137
                                              :else -1)
                                      :dir (:dir task)
                                      :start-ms start
                                      :end-ms t
                                      :run-msecs (- t start)
                                      :timed-out? (= :timeout reason)
                                      :job-id (:job-id j)}
                               state (assoc :state state)
                               (and reason (not= :failed reason)) (assoc :reason reason)
                               missing-exitcode?
                               (assoc :message (str "job " (:job-id j) " finished"
                                                    (when state (str " (" state ")"))
                                                    " but " (wd/path (:dir task) :exitcode)
                                                    " did not appear within "
                                                    (long (:exitcodeReadTimeout cfg)) "s"))))))))))

  (scancel! [this job-ids]
    (when (seq job-ids)
      (let [r (run-command (apply cmd cfg :scancel job-ids) (:command-timeout cfg))]
        (when-not (zero? (:exit r))
          (log/executor-warning! {:message (str "scancel " (str/join " " job-ids) " failed: "
                                                (one-line (:err r)))}))))))

(defn- current-user []
  (or (not-empty (System/getenv "USER"))
      (System/getProperty "user.name")))

(defn make-executor
  "A SLURM executor. `cfg` is the config's `slurm` section (see
   `fleur.config`; durations in seconds) plus `:run-name`; see `defaults`."
  [cfg]
  (let [cfg (merge defaults {:user (current-user)} (into {} (remove (comp nil? val) cfg)))
        state (atom {:jobs {} :shutdown? false :poll-failures 0})
        ex (->SlurmExecutor cfg state (java.util.concurrent.LinkedBlockingQueue.)
                            (Semaphore. (int (:queueSize cfg)) true)
                            (atom []) (atom nil))
        start (fn [name f]
                ;; bound-fn*: the poller/submitter record events (job state)
                ;; into the run's sink (fleur.events/*sink*), bound by with-run
                (doto (Thread. ^Runnable (bound-fn* f) (str "fleur-slurm-" name))
                  (.setDaemon true)
                  .start))
        hook (Thread. ^Runnable
              (fn []
                (let [job-ids (keep (comp :job-id val) (:jobs @state))]
                  (when (and (seq job-ids) (not (:shutdown? @state)))
                    (binding [*out* *err*]
                      (println (str "[fleur] cancelling " (count job-ids) " SLURM job"
                                    (when (not= 1 (count job-ids)) "s") ": "
                                    (str/join " " job-ids))))
                    (run-command (apply cmd cfg :scancel job-ids) 30))))
                      "fleur-slurm-shutdown")]
    (reset! (:threads ex) [(start "submit" #(try (submit-loop ex) (catch InterruptedException _ nil)))
                           (start "poll" #(try (poll-loop ex) (catch InterruptedException _ nil)))])
    (.addShutdownHook (Runtime/getRuntime) hook)
    (reset! (:hook ex) hook)
    ex))
