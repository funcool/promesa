;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.exec.bulkhead
  "Legacy JVM concurrency limiter. Soft-deprecated; the existing API remains available."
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
   java.util.concurrent.atomic.AtomicBoolean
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

(declare enqueue-task drain-queue drain-loop)

(deftype Task [bulkhead f inst settler started inline-error]
  clojure.core/Inst
  (inst-ms* [_] inst)

  Runnable
  (run [this]
    (let [semaphore (:semaphore bulkhead)
          executor  (:executor bulkhead)]

      (log "cmd:" "Task/run" "f:" (hash f) "task:" (hash this) "done" done? "START")
      (.set ^AtomicBoolean started true)
      (try
        (.run ^Runnable f)
        (finally
          (psm/release semaphore :permits 1)
          (log "cmd:" "Task/run" "f:" (hash f)
               "task:" (hash this)
               "permits:" (.availablePermits ^Semaphore semaphore)
               "END")
          (drain-queue bulkhead))))))

(defrecord Bulkhead [^Executor executor
                     ^Semaphore semaphore
                     ^BlockingQueue queue
                     max-permits
                     max-queue
                     timeout
                     ^ThreadLocal drain-local]

  cp/Datafiable
  (datafy [_]
    {:permits (.availablePermits semaphore)
     :queue (.size queue)
     :max-permits max-permits
     :max-queue max-queue
     :timeout timeout})

  pt/IExecutor

  (-exec! [this f]
    (.execute ^Executor this ^Runnable f)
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
    (let [task           (FutureTask. ^Callable (pu/->Callable (px/wrap-bindings f)))
          dispatch-cause (atom nil)]
      (try
        (enqueue-task this
                      (fn [] (.run ^FutureTask task))
                      (fn [cause]
                        (reset! dispatch-cause cause)
                        (.cancel ^FutureTask task true)))
        (catch Throwable cause
          (throw (java.util.concurrent.ExecutionException. cause))))
      (try
        (.get ^FutureTask task)
        (catch InterruptedException cause
          (.cancel ^FutureTask task true)
          (.interrupt (Thread/currentThread))
          (throw cause))
        (catch java.util.concurrent.CancellationException cause
          (if-let [dc @dispatch-cause]
            (throw (java.util.concurrent.ExecutionException. dc))
            (throw cause))))))

  (-invoke [this f ms-or-duration]
    (let [timeout        (if (instance? Duration ms-or-duration)
                           (.toMillis ^Duration ms-or-duration)
                           (long ms-or-duration))
          task           (FutureTask. ^Callable (pu/->Callable (px/wrap-bindings f)))
          dispatch-cause (atom nil)]
      (try
        (enqueue-task this
                      (fn [] (.run ^FutureTask task))
                      (fn [cause]
                        (reset! dispatch-cause cause)
                        (.cancel ^FutureTask task true)))
        (catch Throwable cause
          (throw (java.util.concurrent.ExecutionException. cause))))
      (try
        (.get ^FutureTask task ^long timeout TimeUnit/MILLISECONDS)
        (catch java.util.concurrent.TimeoutException cause
          (.cancel ^FutureTask task true)
          (throw cause))
        (catch InterruptedException cause
          (.cancel ^FutureTask task true)
          (.interrupt (Thread/currentThread))
          (throw cause))
        (catch java.util.concurrent.CancellationException cause
          (if-let [dc @dispatch-cause]
            (throw (java.util.concurrent.ExecutionException. dc))
            (throw cause))))))

  Executor
  (execute [this f]
    ;; Record only this call's task failure on its caller thread. A
    ;; queued task may run after this call returns or on another caller.
    (let [caller (Thread/currentThread)
          error  (volatile! nil)]
      (enqueue-task this f nil
                    (fn [cause]
                      (when (identical? caller (Thread/currentThread))
                        (vreset! error cause))))
      (when-let [cause @error]
        (throw cause))))

  Runnable
  (run [this]
    (drain-loop this)))

(defn- dispatch-task
  "Hand one already-permitted task to the underlying executor. A
  failure before the task started releases the permit and settles the
  task exactly once; a failure after start (an inline executor
  propagating a body throw) must not release or settle again: the
  permit was already returned by Task/run and the body wrapper has
  already settled any promise it owns."
  [bulkhead ^Task task]
  (let [^Executor executor (:executor bulkhead)
        ^Semaphore semaphore (:semaphore bulkhead)]
    (try
      (.execute executor ^Runnable task)
      (catch Throwable cause
        (if (.get ^AtomicBoolean (.-started task))
          (when-let [inline-error (.-inline-error task)]
            (inline-error cause))
          (do
            (psm/release semaphore :permits 1)
            (if-let [settler (.-settler task)]
              (try (settler cause)
                   (catch Throwable _ignored))
              (when-let [inline-error (.-inline-error task)]
                (inline-error cause)))))))))

(defn- drain-loop
  [bulkhead]
  (let [^Semaphore semaphore (:semaphore bulkhead)
        ^BlockingQueue queue (:queue bulkhead)]
    (loop []
      (if (pt/-try-acquire semaphore)
        (if-let [^Task task (-poll queue)]
          (do
            (dispatch-task bulkhead task)
            (recur))
          ;; Queue was empty under this permit: release it, then
          ;; re-check --- work enqueued between the empty poll and
          ;; the release had its dispatcher fail to acquire and exit,
          ;; so this drainer must not leave it stranded.
          (do
            (pt/-release semaphore)
            (when (.peek queue)
              (recur))))
        nil))))

(defn- drain-queue
  "Dispatch queued tasks while permits are available. Called directly
  after a task releases its permit, so draining never depends on a
  further dispatcher submission that the executor might reject.
  Re-entry on the same thread (a finishing inline task) returns
  immediately and the active loop picks the work up iteratively
  without growing the stack; drains on other threads proceed
  concurrently and use any free permits, bounded by the semaphore.
  The dispatcher runnable itself always drains via drain-loop, so an
  invoke nested inside a running task can use a free permit."
  [bulkhead]
  (let [^ThreadLocal local (:drain-local bulkhead)]
    (when-not (true? (.get local))
      (.set local true)
      (try
        (drain-loop bulkhead)
        (finally
          (.remove local))))))

(defn- enqueue-task
  "Offer a task on the bulkhead queue and dispatch the dispatcher. When
  `settler` is given, a dispatch failure removes the task from the queue
  and settles its promise with the rejection cause instead of throwing;
  without a settler the failure is thrown to the caller after removal."
  ([bulkhead f settler]
   (enqueue-task bulkhead f settler nil))
  ([bulkhead f settler inline-error]
   (let [task (Task. bulkhead f (instant) settler (AtomicBoolean. false) inline-error)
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
             (throw cause))))))))

(ns-unmap *ns* '->Bulkhead)
(ns-unmap *ns* 'map->Bulkhead)
(ns-unmap *ns* '->Task)

(defrecord SemaphoreBulkhead [^Semaphore semaphore
                              ^AtomicInteger counter
                              max-permits
                              max-queue
                              timeout]
  cp/Datafiable
  (datafy [_]
    {:permits (.availablePermits semaphore)
     :queue (+ (long counter) (long max-permits))
     :max-permits max-permits
     :max-queue max-queue})

  pt/IInvoke

  (-invoke [this f]
    (let [result (volatile! nil)
          f'     (fn [] (vreset! result (f)))]
      (.execute ^Executor this
                ^Runnable f')
      (deref result)))

  (-invoke [this f ms-or-duration]
    (-> this
        (assoc :timeout ms-or-duration)
        (pt/-invoke f)))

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
  "Create a legacy bulkhead (soft-deprecated). The :async/:executor type runs tasks on the
  resolved :executor (or the default executor) behind the permit
  semaphore and its internal queue. The :sync/:semaphore type is
  unchanged: it runs tasks on the caller's thread, and the invoke
  duration bounds semaphore acquisition, not execution. For new code,
  consider the experimental promesa.exec.bulkhead-v2 dispatcher or the
  promesa.exec.semaphore primitives for caller-thread gates."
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
                 timeout
                 (ThreadLocal.)))

    (:sync :semaphore)
    (let [max-queue   (or queue Integer/MAX_VALUE)
          max-permits (or permits 1)
          counter     (AtomicInteger. (int (- max-permits)))
          semaphore   (Semaphore. (int max-permits))]
      (SemaphoreBulkhead. semaphore
                          counter
                          max-permits
                          max-queue
                          timeout))))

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
