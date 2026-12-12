(ns fleur.executor.local
  "The local executor: runs each task's `.command.run` on this machine with
   `ProcessBuilder`, one virtual thread per task, admitting tasks against a
   cores/RAM budget.

   A task asks for `(:resources task)` `{:cores n :ram mib}` (from
   ResourceRequirement `coresMin`/`ramMin`, default 1 core / 256 MiB). It starts
   once the requested amount is free in the budget (default: all of the
   machine's cores and physical RAM) and gives it back when it finishes. A
   request larger than the whole budget is clamped to the budget (with a
   warning) so it runs alone instead of waiting forever. A `:time-limit`
   (seconds, from ToolTimeLimit) kills the task when exceeded. Stopping a task
   (cancel or time-out) first runs its `:kill-argv` (e.g. `docker rm -f`), then
   terminates the wrapper's process tree."
  (:require [clojure.java.io :as io]
            [fleur.executor :as ex]
            [fleur.log :as log]
            [fleur.workdir :as wd])
  (:import [java.lang.management ManagementFactory]
           [java.util.concurrent CancellationException CompletableFuture
            ExecutorService Executors TimeUnit]
           [java.util.concurrent.locks Condition ReentrantLock]))

(defn machine-cores
  "Number of processors available to the JVM."
  []
  (.availableProcessors (Runtime/getRuntime)))

(defn machine-ram
  "Total physical memory in MiB (falls back to 4096 if it cannot be read)."
  []
  (try
    (let [os (ManagementFactory/getOperatingSystemMXBean)]
      (quot (.getTotalMemorySize ^com.sun.management.OperatingSystemMXBean os)
            (* 1024 1024)))
    (catch Throwable _ 4096)))

(defn- kill-process!
  "Terminate `p` and its descendants (SIGTERM, then SIGKILL after a grace
   period)."
  [^Process p]
  (when p
    (let [kids (iterator-seq (.iterator (.descendants p)))]
      (doseq [^java.lang.ProcessHandle k kids] (.destroy k))
      (.destroy p)
      (when-not (.waitFor p 5 TimeUnit/SECONDS)
        (doseq [^java.lang.ProcessHandle k kids] (.destroyForcibly k))
        (.destroyForcibly p)))))

(defn- run-kill-argv!
  "Run the task's `:kill-argv` (e.g. `docker rm -f <name>`), best effort: a
   killed container client may otherwise leave its container running."
  [task]
  (when-let [argv (seq (:kill-argv task))]
    (try
      (let [p (-> (ProcessBuilder. ^java.util.List (vec argv))
                  (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
                  (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)
                  .start)]
        (when-not (.waitFor p 30 TimeUnit/SECONDS) (.destroyForcibly p)))
      (catch Exception _ nil))))

(defn- stop-task!
  "Stop a running task: its container (if any), then the wrapper process tree."
  [task p]
  (run-kill-argv! task)
  (kill-process! p))

(defn- run-wrapper!
  "Start `.command.run` for `task`, registering the Process via `on-start`, wait
   for it (honouring `:time-limit`), and return the result map."
  [task on-start]
  (let [dir (:dir task)
        pb (doto (ProcessBuilder. ^java.util.List ["/bin/bash" (wd/path dir :command-run)])
             (.directory (io/file dir))
             (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
             (.redirectErrorStream true)
             (.redirectOutput (io/file (wd/path dir :log))))
        start (System/currentTimeMillis)
        p (.start pb)
        _ (on-start p)
        limit (get-in task [:resources :time-limit])
        finished? (if (and limit (pos? limit))
                    (.waitFor p (long limit) TimeUnit/SECONDS)
                    (do (.waitFor p) true))
        _ (when-not finished? (stop-task! task p))
        end (System/currentTimeMillis)
        exit (if finished?
               (or (wd/read-exitcode dir) (.exitValue p))
               (.exitValue p))]
    {:task-id (:id task)
     :exit exit
     :dir dir
     :start-ms start
     :end-ms end
     :run-msecs (- end start)
     :timed-out? (not finished?)}))

(defn- clamp-request
  "The task's {:cores :ram} request, clamped to the budget totals."
  [task total-cores total-ram]
  (let [{:keys [cores ram]} (:resources task)
        cores (max 1 (long (Math/ceil (double (or cores 1)))))
        ram (max 0 (long (Math/ceil (double (or ram 0)))))
        clamped {:cores (min cores total-cores) :ram (min ram total-ram)}]
    (when (not= clamped {:cores cores :ram ram})
      (log/resources-clamped! {:step (:label task) :requested {:cores cores :ram ram}
                               :clamped clamped
                               :budget {:cores total-cores :ram total-ram}}))
    clamped))

(defrecord LocalExecutor [total-cores total-ram ^ReentrantLock lock ^Condition freed
                          state ^ExecutorService threads]
  ex/Executor
  (submit! [this task]
    (let [fut (CompletableFuture.)
          id (:id task)
          req (clamp-request task total-cores total-ram)]
      (when (:shutdown? @state)
        (throw (ex-info "executor is shut down" {:task-id id})))
      (swap! state assoc-in [:tasks id] {:future fut :task task :cancelled? false})
      ;; the executor's threads don't inherit the run's bindings (event sink)
      (let [running! (bound-fn* #(log/task-running! {:step (:label task) :tag (:tag task)
                                                     :workdir (:dir task)}))]
        (.submit threads
                 ^Runnable
                 (fn []
                   (let [cancelled? #(get-in @state [:tasks id :cancelled?])
                         admitted? (volatile! false)]
                     (try
                     ;; admission: wait until the request fits the free budget
                       (.lock lock)
                       (try
                         (loop []
                           (let [{:keys [used-cores used-ram]} @state]
                             (cond
                               (cancelled?) (throw (CancellationException. (str "task " id " cancelled")))
                               (and (<= (+ used-cores (:cores req)) total-cores)
                                    (<= (+ used-ram (:ram req)) total-ram))
                               (do (swap! state #(-> % (update :used-cores + (:cores req))
                                                     (update :used-ram + (:ram req))))
                                   (vreset! admitted? true))
                               :else (do (.await freed) (recur)))))
                         (finally (.unlock lock)))
                       (running!)
                       (let [result (run-wrapper!
                                     task
                                     (fn [p]
                                       (swap! state assoc-in [:tasks id :process] p)
                                     ;; cancelled between admission and start
                                       (when (cancelled?) (stop-task! task p))))]
                         (if (cancelled?)
                           (.completeExceptionally fut (CancellationException. (str "task " id " cancelled")))
                           (.complete fut result)))
                       (catch Throwable t
                         (.completeExceptionally fut t))
                       (finally
                         (.lock lock)
                         (try
                           (swap! state (fn [s]
                                          (cond-> (update s :tasks dissoc id)
                                            @admitted? (-> (update :used-cores - (:cores req))
                                                           (update :used-ram - (:ram req))))))
                           (.signalAll freed)
                           (finally (.unlock lock)))))))))
      fut))

  (cancel! [this task-id]
    (let [entry (get-in @state [:tasks task-id])]
      (when entry
        (swap! state assoc-in [:tasks task-id :cancelled?] true)
        (.completeExceptionally ^CompletableFuture (:future entry)
                                (CancellationException. (str "task " task-id " cancelled")))
        (when-let [p (get-in @state [:tasks task-id :process])]
          (stop-task! (:task entry) p))
        (.lock lock)
        (try (.signalAll freed) (finally (.unlock lock))))
      nil))

  (shutdown! [this]
    (swap! state assoc :shutdown? true)
    (doseq [id (keys (:tasks @state))]
      (ex/cancel! this id))
    (.shutdown threads)
    nil))

(defn make-executor
  "A local executor. Options:
   - `:max-cores` total cores budget (default: the machine's processors)
   - `:max-ram`   total RAM budget in MiB (default: the machine's physical RAM)"
  ([] (make-executor {}))
  ([{:keys [max-cores max-ram]}]
   (let [lock (ReentrantLock.)]
     (->LocalExecutor (long (or max-cores (machine-cores)))
                      (long (or max-ram (machine-ram)))
                      lock
                      (.newCondition lock)
                      (atom {:used-cores 0 :used-ram 0 :tasks {} :shutdown? false})
                      (Executors/newVirtualThreadPerTaskExecutor)))))
