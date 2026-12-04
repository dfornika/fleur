(ns fleur.executor
  "The executor seam: where and how a task's `.command.run` is executed.

   An executor receives fully built tasks (see `fleur.task`; the work directory
   with `.command.run` already exists) and runs them, owning its own queueing and
   throttling. Implementations: `fleur.executor.local` (this machine, virtual
   threads, cores/RAM budget). SLURM / AWS Batch executors plug in here later.

   Result map (the value of the future returned by `submit!`):

     {:task-id     \"…\"          ; the task's :id
      :exit        0              ; exit code (from .exitcode, else the wrapper's)
      :dir         \"/…/work/ab/cd…\"
      :start-ms    <epoch ms>     ; when the task was admitted and started
      :end-ms      <epoch ms>
      :run-msecs   <ms>
      :timed-out?  false}         ; killed for exceeding its time limit

   A cancelled task's future completes exceptionally with a
   `java.util.concurrent.CancellationException`."
  (:import [java.util.concurrent CancellationException CompletableFuture
            ExecutionException]))

(defprotocol Executor
  (submit! [ex task]
    "Queue `task` for execution. Returns a `java.util.concurrent.CompletableFuture`
     of the result map (see the namespace doc).")
  (cancel! [ex task-id]
    "Cancel the task with `task-id`: drop it if still queued, kill it if running.
     Its future completes exceptionally with a CancellationException. No-op for
     an unknown or finished task.")
  (shutdown! [ex]
    "Stop accepting tasks, cancel everything queued or running, and release
     resources."))

(defn await-result
  "Block for the result of a `submit!` future, rethrowing the underlying cause
   (not an ExecutionException wrapper) on failure."
  [^CompletableFuture fut]
  (try
    (.get fut)
    (catch ExecutionException e
      (throw (or (.getCause e) e)))))

(defn cancellation?
  "True if `e` (or the exception it wraps) signals cancellation."
  [e]
  (or (instance? CancellationException e)
      (and (some? e) (some? (.getCause ^Throwable e))
           (not (identical? e (.getCause ^Throwable e)))
           (cancellation? (.getCause ^Throwable e)))))
