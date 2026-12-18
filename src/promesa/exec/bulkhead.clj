;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.exec.bulkhead
  "Bulkhead pattern: limiter of concurrent executions."
  (:refer-clojure :exclude [run!])
  (:require
   [clojure.core.protocols :as cp]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.semaphore :as psm]
   [promesa.impl :as pi]
   [promesa.protocols :as pt]
   [promesa.util :as pu])
  (:import
   java.time.Duration
   java.util.concurrent.BlockingQueue
   java.util.concurrent.Callable
   java.util.concurrent.CompletableFuture
   java.util.concurrent.Executor
   java.util.concurrent.FutureTask
   java.util.concurrent.LinkedBlockingQueue
   java.util.concurrent.Semaphore
   java.util.concurrent.TimeUnit
   java.util.concurrent.atomic.AtomicLong
   java.util.concurrent.atomic.AtomicInteger
   java.util.function.Supplier))

(set! *warn-on-reflection* true)

(defmacro log
  [& params]
  ;; `(locking prn
  ;;    (prn ~@params))
  )

(defprotocol IQueue
  (-poll [_])
  (-offer [_ _] [_ _ _]))

(extend-type BlockingQueue
  IQueue
  (-poll [this] (.poll ^BlockingQueue this))
  (-offer
    ([this o] (.offer ^BlockingQueue this o))
    ([this o timeout] (.offer ^BlockingQueue this o (long timeout) TimeUnit/MILLISECONDS))))

(defn- instant
  []
  (System/currentTimeMillis))

(declare enqueue-task)

(deftype Task [bulkhead f inst settler]
  clojure.core/Inst
  (inst-ms* [_] inst)

  Runnable
  (run [this]
    (let [semaphore (:semaphore bulkhead)
          executor  (:executor bulkhead)]

      (log "cmd:" "Task/run" "f:" (hash f) "task:" (hash this) "done" done? "START")
      (try
        (.run ^Runnable f)
        (finally
          (psm/release semaphore :permits 1)
          (log "cmd:" "Task/run" "f:" (hash f)
               "task:" (hash this)
               "permits:" (.availablePermits ^Semaphore semaphore)
               "END")
          (.execute ^Executor executor ^Runnable bulkhead))))))

(defrecord Bulkhead [^Executor executor
                     ^Semaphore semaphore
                     ^BlockingQueue queue
                     max-permits
                     max-queue
                     timeout]

  cp/Datafiable
  (datafy [_]
    {:permits (.availablePermits semaphore)
     :queue (.size queue)
     :max-permits max-permits
     :max-queue max-queue
     :timeout timeout})

  pt/IExecutor

  (-exec! [this f]
    (enqueue-task this f nil)
    nil)

  (-run! [this f]
    (let [^CompletableFuture result (CompletableFuture.)]
      (enqueue-task this
                    (fn []
                      (when-not (.isCancelled result)
                        (try (f)
                             (.complete result nil)
                             (catch Throwable cause
                               (.completeExceptionally result cause)))))
                    (fn [cause]
                      (.completeExceptionally result cause)))
      result))

  (-submit! [this f]
    (let [^CompletableFuture result (CompletableFuture.)]
      (enqueue-task this
                    (fn []
                      (when-not (.isCancelled result)
                        (try (.complete result (f))
                             (catch Throwable cause
                               (.completeExceptionally result cause)))))
                    (fn [cause]
                      (.completeExceptionally result cause)))
      result))

  pt/IInvoke

  (-invoke [this f]
    (let [^CompletableFuture result (CompletableFuture.)
          runner (atom nil)
          wrapped (px/wrap-bindings f)]
      (try
        (enqueue-task this
                      (fn []
                        (when-not (.isCancelled result)
                          (reset! runner (Thread/currentThread))
                          (try (.complete result (wrapped))
                               (catch Throwable cause
                                 (.completeExceptionally result cause))
                               (finally
                                 (reset! runner nil)))))
                      (fn [cause]
                        (.completeExceptionally result cause)))
        (catch Throwable cause
          (throw (java.util.concurrent.ExecutionException. cause))))
      (try
        (.get result)
        (catch InterruptedException cause
          (.cancel result true)
          (when-let [thread @runner]
            (.interrupt ^Thread thread))
          (.interrupt (Thread/currentThread))
          (throw cause)))))

  (-invoke [this f ms-or-duration]
    (let [timeout (if (instance? Duration ms-or-duration)
                    (.toMillis ^Duration ms-or-duration)
                    (long ms-or-duration))
          ^CompletableFuture result (CompletableFuture.)
          runner (atom nil)
          wrapped (px/wrap-bindings f)]
      (try
        (enqueue-task this
                      (fn []
                        (when-not (.isCancelled result)
                          (reset! runner (Thread/currentThread))
                          (try (.complete result (wrapped))
                               (catch Throwable cause
                                 (.completeExceptionally result cause))
                               (finally
                                 (reset! runner nil)))))
                      (fn [cause]
                        (.completeExceptionally result cause)))
        (catch Throwable cause
          (throw (java.util.concurrent.ExecutionException. cause))))
      (try
        (.get result ^long timeout TimeUnit/MILLISECONDS)
        (catch java.util.concurrent.TimeoutException cause
          (.cancel result true)
          (when-let [thread @runner]
            (.interrupt ^Thread thread))
          (throw cause))
        (catch InterruptedException cause
          (.cancel result true)
          (when-let [thread @runner]
            (.interrupt ^Thread thread))
          (.interrupt (Thread/currentThread))
          (throw cause)))))

  Executor
  (execute [this f]
    (enqueue-task this f nil))

  Runnable
  (run [this]
    (log "cmd:" "Bulkhead/run" "queue:" (.size queue) "permits:" (.availablePermits semaphore))
    (loop []
      (log "cmd:" "Bulkhead/run$loop1" "queue:" (.size queue) "permits:" (.availablePermits semaphore))
      (when-let [^Task task (when (pt/-try-acquire semaphore)
                        (if-let [task (-poll queue)]
                          task
                          (pt/-release semaphore)))]
        (log "cmd:" "Bulkhead/run$loop2" "task:" (hash task) "available-permits:" (.availablePermits semaphore))
        (try
          (.execute ^Executor executor ^Runnable task)
          (catch Throwable cause
            (psm/release semaphore :permits 1)
            (when-let [settler (.-settler task)]
              (try (settler cause)
                   (catch Throwable _ignored)))))
        (recur)))))

(defn- enqueue-task
  "Offer a task on the bulkhead queue and dispatch the dispatcher. When
  `settler` is given, a dispatch failure removes the task from the queue
  and settles its promise with the rejection cause instead of throwing;
  without a settler the failure is thrown to the caller after removal."
  [bulkhead f settler]
  (let [task (Task. bulkhead f (instant) settler)
        ^BlockingQueue queue (:queue bulkhead)
        ^Executor executor (:executor bulkhead)
        timeout (:timeout bulkhead)
        res     (if timeout
                  (-offer queue task timeout)
                  (-offer queue task))]
    (when-not res
      (let [size  (.size queue)
            hint  (str "bulkhead: queue max capacity reached (" (:max-queue bulkhead) ")")
            props {:type :bulkhead-error
                   :code :capacity-limit-reached
                   :size size}]
        (throw (ex-info hint props))))
    (try
      (.execute executor ^Runnable bulkhead)
      (catch Throwable cause
        (when (.remove queue task)
          (when settler
            (settler cause))
          (when-not settler
            (throw cause)))))))

(ns-unmap *ns* '->Bulkhead)
(ns-unmap *ns* 'map->Bulkhead)
(ns-unmap *ns* '->Task)

(defrecord SemaphoreBulkhead [^Semaphore semaphore
                              ^AtomicInteger counter
                              max-permits
                              max-queue
                              timeout
                              ^Executor executor]
  cp/Datafiable
  (datafy [_]
    {:permits (.availablePermits semaphore)
     :queue (+ (long counter) (long max-permits))
     :max-permits max-permits
     :max-queue max-queue})

  pt/IInvoke

  (-invoke [this f]
    (let [wrapped (px/wrap-bindings f)
          task    (FutureTask. ^Callable (pu/->Callable
                                          (fn []
                                            (if (psm/acquire semaphore :permits 1 :timeout timeout)
                                              (try (wrapped)
                                                   (finally
                                                     (psm/release semaphore :permits 1)))
                                              (let [props {:type :bulkhead-error
                                                           :code :capacity-limit-reached
                                                           :timeout timeout}]
                                                (throw (ex-info "bulkhead: timeout" props)))))))]
      (px/execute-future-task executor task)
      (try
        (.get task)
        (catch InterruptedException cause
          (.cancel task true)
          (.interrupt (Thread/currentThread))
          (throw cause)))))

  (-invoke [this f ms-or-duration]
    (let [timeout-ms (if (instance? Duration ms-or-duration)
                       (.toMillis ^Duration ms-or-duration)
                       (long ms-or-duration))
          wrapped (px/wrap-bindings f)
          task    (FutureTask. ^Callable (pu/->Callable
                                          (fn []
                                            (if (psm/acquire semaphore :permits 1 :timeout timeout)
                                              (try (wrapped)
                                                   (finally
                                                     (psm/release semaphore :permits 1)))
                                              (let [props {:type :bulkhead-error
                                                           :code :capacity-limit-reached
                                                           :timeout timeout}]
                                                (throw (ex-info "bulkhead: timeout" props)))))))]
      (px/execute-future-task executor task)
      (try
        (.get task ^long timeout-ms TimeUnit/MILLISECONDS)
        (catch java.util.concurrent.TimeoutException cause
          (.cancel task true)
          (throw cause))
        (catch InterruptedException cause
          (.cancel task true)
          (.interrupt (Thread/currentThread))
          (throw cause)))))

  Executor
  (execute [this f]
    (let [nqueued (.incrementAndGet counter)]
      (when (> (long nqueued) (long max-queue))
        (let [hint  (str "bulkhead: queue max capacity reached (" max-queue ")")
              props {:type :bulkhead-error
                     :code :capacity-limit-reached
                     :size max-queue}]
          (.decrementAndGet counter)
          (throw (ex-info hint props))))

      (try
        (if (psm/acquire semaphore :permits 1 :timeout timeout)
          (try
            (.run ^Runnable f)
            (finally
              (psm/release semaphore)))
          (let [props {:type :bulkhead-error
                       :code :capacity-limit-reached
                       :timeout timeout}]
            (throw (ex-info "bulkhead: timeout" props))))
        (finally
          (.decrementAndGet counter))))))

(ns-unmap *ns* '->SemaphoreBulkhead)
(ns-unmap *ns* 'map->SemaphoreBulkhead)

;; --- PUBLIC API

(defn create
  "Create a bulkhead. The :async/:executor type runs tasks on the
  resolved :executor (or the default executor) behind the permit
  semaphore and its internal queue. The :sync/:semaphore type gates
  submit/execute on the caller thread; its invoke runs on the resolved
  executor (or the default) with FutureTask timeout semantics, while
  the configured :timeout bounds semaphore acquisition inside the
  worker."
  [& {:keys [type permits queue timeout] :as params}]
  (case type
    (:async :executor)
    (let [executor    (px/resolve-executor (:executor params))
          max-queue   (or queue Integer/MAX_VALUE)
          max-permits (or permits 1)
          queue       (LinkedBlockingQueue. (int max-queue))
          semaphore   (Semaphore. (int max-permits))]
      (Bulkhead. executor
                 semaphore
                 queue
                 max-permits
                 max-queue
                 timeout))

    (:sync :semaphore)
    (let [executor    (px/resolve-executor (:executor params))
          max-queue   (or queue Integer/MAX_VALUE)
          max-permits (or permits 1)
          counter     (AtomicInteger. (int (- max-permits)))
          semaphore   (Semaphore. (int max-permits))]
      (SemaphoreBulkhead. semaphore
                          counter
                          max-permits
                          max-queue
                          timeout
                          executor))))

(defn get-stats
  [instance]
  (cp/datafy instance))

(defn bulkhead?
  "Check if the provided object is a bulkhead (Bulkhead or
  SemaphoreBulkhead) instance."
  [o]
  (or (instance? Bulkhead o)
      (instance? SemaphoreBulkhead o)))

(defn invoke!
  {:deprecated "12.0.0"
   :no-doc true}
  ([context f]
   (px/invoke context f))
  ([context f ms-or-duration]
   (px/invoke context f ms-or-duration)))
