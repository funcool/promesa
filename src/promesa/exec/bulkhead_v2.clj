;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.exec.bulkhead-v2
  "Experimental JVM bulkhead dispatcher."
  (:require
   [promesa.exec :as px]
   [promesa.protocols :as pt])
  (:import
   java.lang.AutoCloseable
   java.time.Duration
   java.util.concurrent.Callable
   java.util.concurrent.CancellationException
   java.util.concurrent.CompletableFuture
   java.util.concurrent.CompletionException
   java.util.concurrent.ExecutionException
   java.util.concurrent.Executor
   java.util.concurrent.FutureTask
   java.util.concurrent.RejectedExecutionException
   java.util.concurrent.Semaphore
   java.util.concurrent.ThreadFactory
   java.util.concurrent.ThreadPoolExecutor
   java.util.concurrent.ThreadPoolExecutor$CallerRunsPolicy
   java.util.concurrent.ThreadPoolExecutor$DiscardOldestPolicy
   java.util.concurrent.ThreadPoolExecutor$DiscardPolicy
   java.util.concurrent.TimeUnit
   java.util.concurrent.TimeoutException))

(set! *warn-on-reflection* true)

(defn- resolve-worker-executor
  [executor]
  (let [workers
        (px/resolve-executor executor)]
    (when-not (instance? Executor workers)
      (throw (IllegalArgumentException. ":executor must resolve to a java.util.concurrent.Executor")))
    (when (instance? ThreadPoolExecutor workers)
      (let [handler
            (.getRejectedExecutionHandler ^ThreadPoolExecutor workers)]
        (when (or (instance? ThreadPoolExecutor$DiscardPolicy handler)
                  (instance? ThreadPoolExecutor$DiscardOldestPolicy handler)
                  (instance? ThreadPoolExecutor$CallerRunsPolicy handler))
          (throw (IllegalArgumentException. ":executor has a rejection policy that can silently discard tasks")))))
    workers))

(defn- execute-task
  [^Executor workers ^FutureTask task]
  (let [exited (CompletableFuture.)]
    (.execute workers (fn []
                        (try
                          (.run task)
                          (finally
                            (.complete exited nil)))))
    ;; FutureTask.get alone is not enough: cancel makes it return early,
    ;; even if the body catches or ignores interruption.
    (.join exited)
    (.get task)))

(defn- publish-result
  [^CompletableFuture result value cause]
  (if (some? result)
    (if (some? cause)
      (.completeExceptionally result
                              (if (instance? CancellationException cause)
                                (CompletionException. ^Throwable cause)
                                cause))
      (.complete result value))
    (when (some? cause)
      ;; No promise for exec: let the control thread's uncaught exception
      ;; handler report the dispatch or body failure.
      (throw cause))))

(defn- task-promise
  [^FutureTask task wake-controller]
  (proxy [CompletableFuture promesa.protocols.IAbortable] []
    (_abort []
      (.cancel ^CompletableFuture this true))
    (cancel [interrupt?]
      (if (or (.cancel task interrupt?) (.isCancelled task))
        (do
          (wake-controller)
          (or (.completeExceptionally ^CompletableFuture this (CancellationException.))
              (.isCancelled ^CompletableFuture this)))
        false))))

(defn- await-result
  [^CompletableFuture result ms]
  (try
    (if (some? ms)
      (.get result (long ms) TimeUnit/MILLISECONDS)
      (.get result))
    (catch TimeoutException cause
      (.cancel result true)
      (throw cause))
    (catch InterruptedException cause
      (try
        (.cancel result true)
        (finally
          (.interrupt (Thread/currentThread))))
      (throw cause))))

(defn create
  "Create an experimental JVM dispatcher for px/exec, px/run, px/submit and
  px/invoke. `:parallelism` bounds dispatched tasks (default 1). `:queue`
  is additional admission capacity (default 0). Admission never waits for
  capacity. Control threads dispatch tasks to `:executor` (Promesa's shared
  `:default` executor if omitted). It must execute accepted tasks and throw
  on rejection. The dispatcher never shuts it down."
  [& {:keys [parallelism queue executor]
      :or {parallelism 1 queue 0}
      :as options}]
  (when-not (every? #{:parallelism :queue :executor} (keys options))
    (throw (IllegalArgumentException. "Unknown bulkhead-v2 option")))
  (when-not (and (integer? parallelism) (<= 1 parallelism Integer/MAX_VALUE))
    (throw (IllegalArgumentException. ":parallelism must be a positive integer")))
  (when-not (and (integer? queue) (<= 0 queue Integer/MAX_VALUE))
    (throw (IllegalArgumentException. ":queue must be a non-negative integer")))
  (let [lock       (Object.)
        closed     (volatile! false)
        admitted   (volatile! 0)
        capacity   (+ parallelism queue)
        permits    (Semaphore. (int parallelism) true)

        ^ThreadFactory controls
        (px/thread-factory :virtual true
                           :daemon true
                           :prefix "promesa/bulkhead-v2/control/")

        workers
        (resolve-worker-executor executor)

        reserve-slot
        (fn []
          (locking lock
            (cond
              @closed (throw (RejectedExecutionException. "bulkhead-v2 is closed"))
              (= @admitted capacity)
              (throw (RejectedExecutionException. "bulkhead-v2 capacity exhausted"))
              :else (vswap! admitted inc))))

        release-slot
        (fn []
          (locking lock
            (vswap! admitted dec)))

        run-controller
        (fn [^FutureTask task result waiting]
          (let [[value cause]
                (try
                  (try
                    (.acquire permits)
                    (finally
                      (locking lock
                        (vreset! waiting false))))
                  (try
                    (when-not (.isCancelled task)
                      [(execute-task workers task) nil])
                    (finally
                      (.release permits)))
                  (catch ExecutionException cause
                    [nil (.getCause cause)])
                  (catch Throwable cause
                    [nil cause])
                  (finally
                    (release-slot)))]
            ;; Publish outside both limits: a synchronous callback may
            ;; submit more work or wait for it on the same dispatcher.
            (when-not (.isCancelled task)
              (publish-result @result value cause))))

        submit-task
        (fn [f observable?]
          (reserve-slot)
          (try
            (let [task
                  (FutureTask. ^Callable f)

                  result
                  (volatile! nil)

                  waiting
                  (volatile! true)

                  thread
                  (.newThread controls #(run-controller task result waiting))

                  wake
                  (fn []
                    ;; Only interrupt while it can be waiting for a permit,
                    ;; not while it publishes results and runs callbacks.
                    (locking lock
                      (when @waiting
                        (.interrupt thread))))

                  promise
                  (when observable?
                    (task-promise task wake))]
              (vreset! result promise)
              (.start thread)
              promise)
            (catch Throwable cause
              (release-slot)
              (throw cause))))]
    (reify
      AutoCloseable
      (close [_]
        (locking lock
          (vreset! closed true)))

      pt/IExecutor
      (-exec! [_ f]
        (submit-task f false))
      (-run! [_ f]
        (submit-task #(do (f) nil) true))
      (-submit! [_ f]
        (submit-task f true))

      pt/IInvoke
      (-invoke [_ f]
        (await-result (submit-task (px/wrap-bindings f) true) nil))
      (-invoke [_ f ms-or-duration]
        (let [ms
              (if (instance? Duration ms-or-duration)
                (.toMillis ^Duration ms-or-duration)
                (long ms-or-duration))]
          (await-result (submit-task (px/wrap-bindings f) true) ms))))))

(defn shutdown
  "Stop accepting work and let admitted tasks finish. Does not wait."
  [^AutoCloseable dispatcher]
  (.close dispatcher))
