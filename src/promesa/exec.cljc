;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.exec
  "Executors & Schedulers facilities."
  (:refer-clojure :exclude [run! pmap await])
  (:require
   [promesa.protocols :as pt]
   [promesa.util :as pu]
   #?(:cljs [promesa.impl.promise :as pimpl]))
  #?(:clj
     (:import
      java.lang.AutoCloseable
      java.lang.Thread$UncaughtExceptionHandler
      java.time.Duration
      java.time.Instant
      java.time.temporal.TemporalAmount
      java.util.concurrent.BlockingQueue
      java.util.concurrent.Callable
      java.util.concurrent.CancellationException
      java.util.concurrent.CompletableFuture
      java.util.concurrent.CompletionException
      java.util.concurrent.CountDownLatch
      java.util.concurrent.ExecutionException
      java.util.concurrent.Executor
      java.util.concurrent.ExecutorService
      java.util.concurrent.Executors
      java.util.concurrent.ForkJoinPool
      java.util.concurrent.ForkJoinPool$ForkJoinWorkerThreadFactory
      java.util.concurrent.ForkJoinWorkerThread
      java.util.concurrent.Future
      java.util.concurrent.FutureTask
      java.util.concurrent.ScheduledExecutorService
      java.util.concurrent.ScheduledThreadPoolExecutor
      java.util.concurrent.SynchronousQueue
      java.util.concurrent.ThreadFactory
      java.util.concurrent.ThreadPoolExecutor
      java.util.concurrent.TimeUnit
      java.util.concurrent.TimeoutException
      java.util.concurrent.atomic.AtomicLong
      #?@(:bb [] :clj [java.util.concurrent.atomic.AtomicReference])
      java.util.function.Supplier)))

#?(:clj (set! *warn-on-reflection* true))

(declare scheduled-executor)
(declare current-thread-executor)

#?(:clj  (declare thread-factory))
#?(:clj  (declare thread-per-task-executor))
#?(:clj  (declare vthread-per-task-executor))
#?(:clj  (declare cached-executor))
#?(:cljs (declare microtask-executor))

(def ^:dynamic *default-scheduler* nil)
(def ^:dynamic *default-executor* nil)

(def virtual-threads-available?
  "Var that indicates the availability of virtual threads."
  #?(:clj (and (pu/has-method? Thread "ofVirtual")
               ;; the following should succeed with the `--enable-preview` java argument:
               ;; eval happens on top level = compile time, which is ok for GraalVM
               (pu/can-eval? '(Thread/ofVirtual)))
     :cljs false))

;; (def structured-task-scope-available?
;;   #?(:clj (and (pu/class-exists? "java.util.concurrent.StructuredTaskScope")
;;                (pu/can-eval? '(java.util.concurrent.StructuredTaskScope.)))
;;      :cljs false))

(def ^{:no-doc true} noop (constantly nil))

#?(:clj
   (defn get-available-processors
     []
     (.availableProcessors (Runtime/getRuntime))))

(defonce
  ^{:doc "Default scheduled executor instance."}
  default-scheduler
  (delay
    #?(:clj  (scheduled-executor :parallelism (min (int (* (get-available-processors) 0.2)) 2)
                                 :thread-factory {:prefix "promesa/default-scheduler/"})
       :cljs (scheduled-executor))))

(defonce
  ^{:doc "Default executor instance, ForkJoinPool/commonPool in JVM, MicrotaskExecutor on JS."}
  default-executor
  (delay
    #?(:clj  (ForkJoinPool/commonPool)
       :cljs (microtask-executor))))

;; Executor that executes the task in the calling thread
(def ^{:doc "Default Executor instance that runs the task in the same thread."}
  default-current-thread-executor
  (delay (current-thread-executor)))

(defonce
  ^{:doc "A global, cached thread executor service."
    :no-doc true}
  default-cached-executor
  (delay
    #?(:clj  (cached-executor)
       :cljs default-executor)))

(defonce
  ^{:doc "A global, thread per task executor service."
    :no-doc true}
  default-thread-executor
  #?(:clj (pu/with-compile-cond virtual-threads-available?
            (delay (thread-per-task-executor))
            default-cached-executor)
     :cljs default-executor))

(defonce
  ^{:doc "A global, virtual thread per task executor service."
    :no-doc true}
  default-vthread-executor
  #?(:clj  (pu/with-compile-cond virtual-threads-available?
             (delay (vthread-per-task-executor))
             default-cached-executor)
     :cljs default-executor))

(defn executor?
  "Returns true if `o` is an instane of Executor or satisfies IExecutor protocol."
  [o]
  #?(:clj  (or (instance? Executor o)
               (satisfies? pt/IExecutor o))
     :cljs (satisfies? pt/IExecutor o)))

#?(:clj
   (defn shutdown
     "Shutdowns the executor service."
     [^ExecutorService executor]
     (.shutdown executor)))

#?(:clj
   (defn shutdown-now
     "Shutdowns and interrupts the executor service."
     [^ExecutorService executor]
     (.shutdownNow executor)))

#?(:clj
   (defn shutdown?
     "Check if execitor is in shutdown state."
     [^ExecutorService executor]
     (.isShutdown executor)))

(defn resolve-executor
  {:no-doc true}
  ([] (resolve-executor nil))
  ([executor]
   (cond
     (executor? executor) executor
     (nil? executor)      @default-executor
     (delay? executor)    (resolve-executor @executor)

     :else
     (case executor
       :default            @default-executor
       :cached             @default-cached-executor
       (:platform :thread) @default-thread-executor
       (:virtual :vthread) @default-vthread-executor

       (:same-thread
        :current-thread)   @default-current-thread-executor

       (throw #?(:clj (IllegalArgumentException. "invalid executor")
                 :cljs (js/TypeError. "invalid executor")))))))

(defn resolve-scheduler
  {:no-doc true}
  ([] (resolve-scheduler nil))
  ([scheduler]
   (if (or (nil? scheduler) (= :default scheduler))
     @default-scheduler
     (pu/maybe-deref scheduler))))

;; Like clojure.core/binding-conveyor-fn, but restores the previous
;; frame after the call: clone the current frame, reset it whenever
;; the wrapped function runs (including later on the same thread
;; under different bindings), then restore the saved frame object so
;; same-thread synchronous execution stays compatible with enclosing
;; binding scopes.
#?(:clj
   (defn- binding-conveyor-fn
     [f]
     (let [frame (clojure.lang.Var/cloneThreadBindingFrame)]
       (fn
         ([]
          (let [prev (clojure.lang.Var/getThreadBindingFrame)]
            (clojure.lang.Var/resetThreadBindingFrame frame)
            (try (f)
                 (finally
                   (clojure.lang.Var/resetThreadBindingFrame prev)))))
         ([x]
          (let [prev (clojure.lang.Var/getThreadBindingFrame)]
            (clojure.lang.Var/resetThreadBindingFrame frame)
            (try (f x)
                 (finally
                   (clojure.lang.Var/resetThreadBindingFrame prev)))))
         ([x y]
          (let [prev (clojure.lang.Var/getThreadBindingFrame)]
            (clojure.lang.Var/resetThreadBindingFrame frame)
            (try (f x y)
                 (finally
                   (clojure.lang.Var/resetThreadBindingFrame prev)))))
         ([x y z]
          (let [prev (clojure.lang.Var/getThreadBindingFrame)]
            (clojure.lang.Var/resetThreadBindingFrame frame)
            (try (f x y z)
                 (finally
                   (clojure.lang.Var/resetThreadBindingFrame prev)))))
         ([x y z & args]
          (let [prev (clojure.lang.Var/getThreadBindingFrame)]
            (clojure.lang.Var/resetThreadBindingFrame frame)
            (try (apply f x y z args)
                 (finally
                   (clojure.lang.Var/resetThreadBindingFrame prev)))))))))

#?(:clj
   (defn- binding-conveyor-wrapper
     [f]
     (binding-conveyor-fn
      (fn
        ([]
         (cond
           (instance? clojure.lang.IFn f)
           (f)

           (instance? java.lang.Runnable f)
           (.run ^java.lang.Runnable f)

           (instance? java.util.concurrent.Callable f)
           (.call ^java.util.concurrent.Callable f)

           :else
           (throw (ex-info "Unsupported function type" {:f f :type (type f)}))))
        ([x]
         (cond
           (instance? clojure.lang.IFn f)
           (f x)

           (instance? java.util.function.Function f)
           (.apply ^java.util.function.Function f x)

           :else
           (throw (ex-info "Unsupported function type" {:f f :type (type f)}))))
        ([x y]
         (f x y))
        ([x y z]
         (f x y z))
        ([x y z & args]
         (apply f x y z args))))))

(defn wrap-bindings
  {:no-doc true}
  ;; Passes on local bindings from one thread to another. Compatible with `clojure.lang.IFn`,
  ;; `java.lang.Runnable`, `java.util.concurrent.Callable`, and `java.util.function.Function`.
  [f]
  #?(:cljs f
     :clj (binding-conveyor-wrapper f)))

#?(:clj
   (defn thread-factory?
     "Checks if `o` is an instance of ThreadFactory"
     [o]
     (instance? ThreadFactory o)))

#?(:clj
   (def ^{:no-doc true :dynamic true}
     *default-counter*
     (AtomicLong. 0)))

#?(:clj
   (defn get-next
     "Get next value from atomic long counter"
     {:no-doc true}
     ([] (.getAndIncrement ^AtomicLong *default-counter*))
     ([counter] (.getAndIncrement ^AtomicLong counter))))

#?(:clj
   (defn thread-factory
     "Create a new thread factory instance"
     [& {:keys [name daemon priority prefix virtual]}]
     (pu/with-compile-cond virtual-threads-available?
       (if virtual
         (let [thb (Thread/ofVirtual)
               thb (cond
                     (string? name)   (.name thb ^String name)
                     (string? prefix) (.name thb ^String prefix 0)
                     :else            thb)]
           (.factory thb))

         (let [thb (Thread/ofPlatform)
               thb (if (some? priority)
                     (.priority thb (int priority))
                     thb)
               thb (if (some? daemon)
                     (.daemon thb ^Boolean daemon)
                     (.daemon thb true))
               thb (cond
                     (string? name)   (.name thb ^String name)
                     (string? prefix) (.name thb ^String prefix 0)
                     :else            thb)]
           (.factory thb)))

       (let [counter (AtomicLong. 0)]
         (reify ThreadFactory
           (newThread [_this runnable]
             (let [thr (Thread. ^Runnable runnable)]
               (when (some? priority)
                 (.setPriority thr (int priority)))
               (when (some? daemon)
                 (.setDaemon thr ^Boolean daemon))
               (when (string? name)
                 (.setName thr ^String name))
               (when (string? prefix)
                 (.setName thr (str prefix (get-next counter))))
               thr)))))))

#?(:clj
   (defonce default-thread-factory
     (delay (thread-factory :prefix "promesa/platform/"))))

#?(:clj
   (defonce default-vthread-factory
     (delay (thread-factory :prefix "promesa/virtual/" :virtual true))))

#?(:clj
   (defn resolve-thread-factory
     {:no-doc true}
     ^ThreadFactory
     [tf]
     (cond
       (nil? tf)            nil
       (thread-factory? tf) tf
       (= :default tf)      @default-thread-factory
       (= :platform tf)     @default-thread-factory
       (= :virtual tf)      @default-vthread-factory
       (map? tf)            (thread-factory tf)
       (fn? tf)             (reify ThreadFactory
                              (^Thread newThread [_ ^Runnable runnable]
                               (tf runnable)))
       :else                (throw (ex-info "Invalid thread factory" {})))))

#?(:clj
   (defn- options->thread-factory
     {:no-doc true}
     (^ThreadFactory [options]
      (resolve-thread-factory
       (or (:thread-factory options)
           (:factory options))))

     (^ThreadFactory [options default]
      (resolve-thread-factory
       (or (:thread-factory options)
           (:factory options)
           default)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PUBLIC API
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- rejected
  [v]
  #?(:cljs (pimpl/rejected v)
     :clj (let [p (CompletableFuture.)]
            (.completeExceptionally ^CompletableFuture p v)
            p)))

(defn exec
  "Dispatch a task without a completion promise. A synchronous submission or
  inline task failure returns a rejected promise; otherwise the return value is
  executor-dependent. Asynchronous task failures follow the executor/runtime's
  error handling, not the return value. Use `run` to observe completion and
  task failures."
  ([f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-exec! (resolve-executor *default-executor*) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause))))
  ([executor f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-exec! (resolve-executor executor) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause)))))

(defn run
    "Run the task in the provided executor. Returns a Promise<nil>"
  ([f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-run! (resolve-executor *default-executor*) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause))))
  ([executor f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-run! (resolve-executor executor) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause)))))

(defn submit
  "Submit `f` to an executor and return a promise of its value. A synchronous
  submission failure rejects the promise.

  `promesa.core/cancel` does not interrupt a running task. On Clojure/JVM,
  use `promesa.core/abort` on the original promise from the Java Executor
  adapter to request interruption. Neither operation waits for the task to exit."
  ([f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-submit! (resolve-executor *default-executor*) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause))))
  ([executor f]
   (try
     (let [f (wrap-bindings f)]
       (pt/-submit! (resolve-executor executor) f))
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause)))))

(defn schedule
  "Exception safe version of `schedule!`. It always returns an promise instance."
  ([ms f]
   (try
     (pt/-schedule! (resolve-scheduler) ms f)
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause))))
  ([scheduler ms f]
   (try
     (pt/-schedule! (resolve-scheduler scheduler) ms f)
     (catch #?(:clj Throwable :cljs :default) cause
       (rejected cause)))))

#?(:clj
   (defn- resolve-invoke-context
     [context]
     (if (or (keyword? context) (delay? context))
       (resolve-executor context)
       context)))

#?(:clj
   (defn invoke
     "Execute a function `f` in a provided context and wait for its result,
  optionally with a timeout in milliseconds or as a `java.time.Duration`.

  The context is usually an executor, but executor keywords such as
  `:vthread` or `:cached` (see `resolve-executor`) are accepted too.
  Custom contexts satisfying `promesa.protocols/IInvoke` are used as-is.

  On executor contexts the task runs as a `FutureTask`: when the timeout
  expires, or the waiting thread is interrupted, the running task is
  cancelled with interruption so blocking operations can abort. A task
  exception propagates as `java.util.concurrent.ExecutionException`,
  mirroring `Future.get` semantics. On interruption the current thread's
  interrupt status is restored before rethrowing."
     ([context f]
      (pt/-invoke (resolve-invoke-context context) f))
     ([context f ms-or-duration]
      (pt/-invoke (resolve-invoke-context context) f ms-or-duration))))

;; --- Pool & Thread Factories

#?(:clj
   (defn forkjoin-thread-factory
     ^ForkJoinPool$ForkJoinWorkerThreadFactory
     [& {:keys [name daemon] :or {name "promesa/forkjoin/%s" daemon true}}]
     (let [counter (AtomicLong. 0)]
       (reify ForkJoinPool$ForkJoinWorkerThreadFactory
         (newThread [_ pool]
           (let [thread (.newThread ForkJoinPool/defaultForkJoinWorkerThreadFactory pool)
                 tname  (format name (get-next counter))]
             (.setName ^ForkJoinWorkerThread thread ^String tname)
             (.setDaemon ^ForkJoinWorkerThread thread ^Boolean daemon)
             thread))))))

#?(:clj
   (defn cached-executor
     "A cached thread executor pool constructor."
     [& {:keys [max-size keepalive]
         :or {keepalive 60000 max-size Integer/MAX_VALUE}
         :as options}]
     (let [factory (or (options->thread-factory options)
                       (deref default-thread-factory))
           queue  (SynchronousQueue.)]
       (ThreadPoolExecutor. 0
                            (long max-size)
                            (long keepalive)
                            TimeUnit/MILLISECONDS
                            ^BlockingQueue queue
                            ^ThreadFactory factory))))

#?(:clj
   (defn fixed-executor
     "A fixed thread executor pool constructor."
     [& {:keys [parallelism]
         :as options}]
     (if-let [factory (options->thread-factory options)]
       (Executors/newFixedThreadPool (int parallelism) ^ThreadFactory factory)
       (Executors/newFixedThreadPool (int parallelism)))))

#?(:clj
   (defn single-executor
     "A single thread executor pool constructor."
     [& {:as options}]
     (if-let [factory (options->thread-factory options)]
       (Executors/newSingleThreadExecutor factory)
       (Executors/newSingleThreadExecutor))))

#?(:cljs
   (deftype Scheduler []
     pt/IScheduler
     (-schedule! [_ ms f]
       (let [df  (pimpl/deferred)
             tid (js/setTimeout
                  (fn []
                    (try
                      (pt/-resolve! df (f))
                      (catch :default cause
                        (pt/-reject! df cause))))
                  ms)]
         (.observe df
                   (fn [_ c]
                     (when (pimpl/isCancellationError c)
                       (js/clearTimeout tid)
                       ;; Cancellation is consumed by this timer; a
                       ;; failed task must remain visible to callers.
                       (.handle df (fn [_ _])))))
         df))))

(defn scheduled-executor
  "A scheduled thread pool constructor. A ScheduledExecutor (IScheduler
  in CLJS) instance allows execute asynchronous tasks some time later."
  [& {:keys [parallelism] :or {parallelism 1} :as options}]
  #?(:clj
     (let [parallelism (or parallelism (get-available-processors))
           factory     (options->thread-factory options)
           executor    (if factory
                         (ScheduledThreadPoolExecutor. (int parallelism) ^ThreadFactory factory)
                         (ScheduledThreadPoolExecutor. (int parallelism)))]
       (.setRemoveOnCancelPolicy executor true)
       executor)

     :cljs
     (->Scheduler)))

(defn current-thread-executor
  "Creates an executor instance that run tasks in the same thread."
  []
  #?(:clj
     (reify
       Executor
       (^void execute [_ ^Runnable f]
        (.run f)))

     :cljs
     (reify
       pt/IExecutor
       (-exec! [this f]
         (f)
         nil)

       (-run! [this f]
         (try
           (f)
           (pt/-promise nil)
           (catch :default cause
             (rejected cause))))

       (-submit! [this f]
         (try
           (pt/-promise (f))
           (catch :default cause
             (rejected cause)))))))

#?(:cljs
   (defn microtask-executor
     "An IExecutor that schedules tasks to be executed in the MicrotasksQueue."
     []
     (reify
       pt/IExecutor
       (-exec! [this f]
         (pimpl/nextTick f))

       (-run! [this f]
         (-> (pt/-promise nil)
             (pt/-fmap (fn [_] (f)))
             (pt/-fmap noop)))

       (-submit! [this f]
         (-> (pt/-promise nil)
             (pt/-fmap (fn [_] (f))))))))

#?(:clj
   (pu/with-compile-cond virtual-threads-available?
     (defn thread-per-task-executor
       [& {:as options}]
       (let [factory (or (options->thread-factory options)
                         (deref default-thread-factory))]
         (Executors/newThreadPerTaskExecutor ^ThreadFactory factory)))))

#?(:clj
   (pu/with-compile-cond virtual-threads-available?
     (defn vthread-per-task-executor
       []
       (Executors/newVirtualThreadPerTaskExecutor))))

#?(:clj
   (defn forkjoin-executor
     [& {:keys [factory async parallelism keepalive core-size max-size]
         :or {max-size 0x7fff async true keepalive 60000}}]
     (let [parallelism (or parallelism (get-available-processors))
           core-size   (or core-size parallelism)
           factory     (cond
                         (instance? ForkJoinPool$ForkJoinWorkerThreadFactory factory) factory
                         (nil? factory) (forkjoin-thread-factory)
                         :else (throw (UnsupportedOperationException. "Unexpected thread factory")))]
       (ForkJoinPool. (int parallelism)
                      ^ForkJoinPool$ForkJoinWorkerThreadFactory factory
                      nil
                      async
                      (int core-size)
                      (int max-size)
                      1,
                      nil
                      (long keepalive)
                      TimeUnit/MILLISECONDS))))

#?(:clj
   (defn work-stealing-executor
     "An alias for the `forkjoin-executor`."
     [& params]
     (apply forkjoin-executor params)))

#?(:clj
   (defn configure-default-executor
     [& params]
     (alter-var-root #'*default-executor*
                     (fn [executor]
                       (when (and (delay? executor) (realized? executor))
                         (.close ^AutoCloseable @executor))
                       (when (instance? AutoCloseable executor)
                         (.close ^AutoCloseable executor))
                       (apply forkjoin-executor params)))))

#?(:clj
   (defn future-task
     "Create a Java FutureTask for a zero-argument function without starting it.
  The caller owns execution and dynamic binding conveyance."
     ^FutureTask [f]
     (FutureTask. ^Callable (pu/->Callable f))))

#?(:clj
   (defn execute-future-task
     "Submit a `FutureTask` to the executor. Submission failures (for
  example a shut down executor) are reported as `ExecutionException`,
  mirroring the previous `CompletableFuture.supplyAsync` based `invoke`
  behavior."
     {:no-doc true}
     [^Executor executor ^FutureTask task]
     (try
       (.execute executor task)
       (catch Throwable cause
         (throw (ExecutionException. cause))))))

#?(:bb nil
   :clj
   (do
     (defn- clear-completed-task
       [^AtomicReference task-ref ^CompletableFuture result]
       (when (.isDone result)
         (.set task-ref nil)))

     (defn- publish-task-cancellation
       [task-ref ^CompletableFuture result]
       (try
         (.completeExceptionally result (CancellationException.))
         (finally
           (clear-completed-task task-ref result))))

     (defn- cancel-task
       [^FutureTask task interrupt? task-ref result]
       (let [failure
             (try
               (.cancel task interrupt?)
               nil
               (catch Throwable cause
                 cause))]
         (try
           ;; FutureTask remains cancelled even if interrupt throws.
           (when (.isCancelled task)
             (publish-task-cancellation task-ref result))
           (finally
             ;; A completion callback must not hide an interrupt failure.
             (when failure
               (throw failure))))))

     (defn- task-promise
       [^AtomicReference task-ref]
       (proxy [CompletableFuture promesa.protocols.IAbortable] []
         (_abort []
           (.cancel ^CompletableFuture this true))
         (cancel [interrupt?]
           (when-not (.isDone ^CompletableFuture this)
             (when-let [task (.get task-ref)]
               (cancel-task task interrupt? task-ref this)))
           (.isCancelled ^CompletableFuture this))))

     (defn- task-outcome
       [f]
       ;; Carry failures as values so FutureTask.get does not format the cause.
       (try
         [true (f)]
         (catch Throwable cause
           [false cause])))

     (defn- task-completion-exception
       [^Throwable cause]
       (if (instance? CompletionException cause)
         cause
         (try
           (CompletionException. cause)
           (catch Throwable _
             (CompletionException. (.getName (class cause)) cause)))))

     (defn- publish-task-result
       [^FutureTask task ^CompletableFuture result]
       (when-let [[success? value]
                  (try
                    (.get task)
                    (catch CancellationException _
                      ;; The caller publishes cancellation, not the worker.
                      nil))]
         (if success?
           (.complete result value)
           (.completeExceptionally result (task-completion-exception value)))))))

#?(:clj
   (extend-type Executor
     pt/IExecutor
     (-exec! [this f]
       (.execute ^Executor this ^Runnable f))

     (-run! [this f]
       (CompletableFuture/runAsync ^Runnable f ^Executor this))

     (-submit! [this f]
       #?(:bb (CompletableFuture/supplyAsync ^Supplier (pu/->Supplier f) ^Executor this)
          :clj
          (let [task     (future-task #(task-outcome f))
                task-ref (AtomicReference. task)
                result   (task-promise task-ref)]
            ;; Like supplyAsync, runAsync applies the JDK's executor selection.
            (CompletableFuture/runAsync
             ^Runnable
             (fn []
               (try
                 (if (.isDone ^CompletableFuture result)
                   (.cancel task false)
                   (do
                     (.run task)
                     (publish-task-result task result)))
                 (finally
                   (clear-completed-task task-ref result))))
             ^Executor this)
            result)))

     pt/IInvoke
     (-invoke
       ([this f]
        (let [task (future-task (wrap-bindings f))]
          (execute-future-task this task)
          (try
            (.get task)
            (catch InterruptedException cause
              (.cancel task true)
              (.interrupt (Thread/currentThread))
              (throw cause)))))

       ([this f ms-or-duration]
        (let [timeout
              (if (instance? Duration ms-or-duration)
                (.toMillis ^Duration ms-or-duration)
                (long ms-or-duration))

              task
              (future-task (wrap-bindings f))]

          (execute-future-task this task)

          (try
            (.get task ^long timeout TimeUnit/MILLISECONDS)
            (catch TimeoutException cause
              (.cancel task true)
              (throw cause))
            (catch InterruptedException cause
              (.cancel task true)
              (.interrupt (Thread/currentThread))
              (throw cause))))))))

;; --- Scheduler

#?(:clj
   (extend-type ScheduledExecutorService
     pt/IScheduler
     (-schedule! [this ms f]
       (let [ms (if (instance? Duration ms)
                  (.toMillis ^Duration ms)
                  (long ms))
             df (CompletableFuture.)
             rf (fn []
                  (when-not (.isDone ^CompletableFuture df)
                    (try
                      (.complete ^CompletableFuture df (f))
                      (catch Throwable cause
                        (.completeExceptionally ^CompletableFuture df
                                                ^Throwable cause)))))
             sf (.schedule ^ScheduledExecutorService this
                           ^Runnable rf
                           ^long ms
                           TimeUnit/MILLISECONDS)]

         (pt/-hmap df
                   (fn [_ cause]
                     (when (instance? CancellationException cause)
                       (.cancel ^Future sf false))))
         df))))

(defmacro with-dispatch
  "Helper macro for dispatch execution of the body to an executor
  service. The returned promise is not cancellable (the body will be
  executed independently of the cancellation)."
  [executor & body]
  `(-> (submit ~executor (^:once fn* [] ~@body))
       (pt/-mcat pt/-promise)))

(defmacro with-dispatch!
  "Blocking version of `with-dispatch`. Useful when you want to
  dispatch a blocking operation to a separated thread and join current
  thread waiting for result; effective when current thread is virtual
  thread."
  [executor & body]
  (when (:ns &env)
    (throw (ex-info "cljs not supported on with-dispatch! macro" {})))
  `(-> (submit ~executor (^:once fn* [] ~@body))
       (pt/-mcat pt/-promise)
       (pt/-await!)))

(defmacro with-executor
  "Binds the *default-executor* var with the provided executor,
  executes the macro body. It also can optionally shutdown or shutdown
  and interrupt on termination if you provide `^:shutdown` and
  `^:interrupt` metadata.

  **EXPERIMENTAL API:** This function should be considered
  EXPERIMENTAL and may be changed or removed in future versions until
  this notification is removed."
  [executor & body]
  (let [interrupt?   (-> executor meta :interrupt)
        shutdown?    (-> executor meta :shutdown)
        executor-sym (gensym "executor")]
    `(let [~executor-sym ~executor
           ~executor-sym (if (fn? ~executor-sym) (~executor-sym) ~executor-sym)]
       (binding [*default-executor* ~executor-sym]
         (try
           ~@body
           (finally
             ~(when (or shutdown? interrupt?)
                (list (if interrupt? 'promesa.exec/shutdown-now! 'promesa.exec/shutdown!) executor-sym))))))))

#?(:clj
   (defn pmap
     "Analogous to the `clojure.core/pmap` with the exception that it allows
  use a custom executor (binded to *default-executor* var) The default
  clojure chunk size (32) is used for evaluation and the real
  parallelism is determined by the provided executor.

  **EXPERIMENTAL API:** This function should be considered
  EXPERIMENTAL and may be changed or removed in future versions until
  this notification is removed."
     {:experimental true}
     ([f coll]
      (let [executor (resolve-executor *default-executor*)
            bf       (binding-conveyor-fn f)]
        (->> coll
             (map (fn [o] (pt/-submit! executor #(bf o))))
             (clojure.lang.RT/iter)
             (clojure.lang.RT/chunkIteratorSeq)
             (map (fn [o] (.get ^CompletableFuture o))))))
     ([f coll & colls]
      (let [step-fn (fn step-fn [cs]
                      (lazy-seq
                       (let [ss (map seq cs)]
                         (when (every? identity ss)
                           (cons (map first ss) (step-fn (map rest ss)))))))]
        (pmap #(apply f %) (step-fn (cons coll colls)))))))

#?(:clj
   (defn fn->thread
     [f & {:keys [start] :or {start true} :as options}]
     (let [factory (or (options->thread-factory options)
                       (thread-factory options))
           f       (wrap-bindings f)
           thread  (.newThread ^ThreadFactory factory ^Runnable f)]
       (if start
         (.start ^Thread thread))
       thread)))

#?(:clj
   (defmacro thread
     "A low-level, not-pooled thread constructor, it accepts an optional
  map as first argument and the body. The options map is interepreted
  as options if a literal map is provided. The available options are:
  `:name`, `:priority`, `:daemon` and `:virtual`. The `:virtual`
  option is ignored if you are using a JVM that has no support for
  Virtual Threads."
     [opts & body]
     (let [[opts body] (if (map? opts) [opts body] [{} (cons opts body)])]
       `(fn->thread (^:once fn* [] ~@body) ~@(mapcat identity opts)))))

#?(:clj
   (defn thread-call
     "Advanced version of `p/thread-call` that creates and starts a thread
  configured with `opts`. No executor service is used, this will start
  a plain unpooled thread; returns a non-cancellable promise instance"
     [f & {:as opts}]
     (let [p (CompletableFuture.)]
       (fn->thread #(try
                      (pt/-resolve! p (f))
                      (catch Throwable cause
                        (pt/-reject! p cause)))
                   (assoc opts :start true))
       p)))

#?(:clj
   (defn current-thread
     "Return the current thread."
     []
     (Thread/currentThread)))

#?(:clj
   (defn set-thread-name
     ([name] (set-thread-name (current-thread) name))
     ([thread name] (.setName ^Thread thread ^String name))))

#?(:clj
   (defn get-name
     "Retrieve thread name"
     ([] (get-name (current-thread)))
     ([thread]
      (.getName ^Thread thread))))

#?(:clj
   (defn interrupted?
     "Check a thread's interrupt status without clearing it.
  With no argument or `:current`, check the current thread."
     ([]
      (interrupted? :current))
     ([thread]
      (if (= :current thread)
        (.isInterrupted (Thread/currentThread))
        (.isInterrupted ^Thread thread)))))

#?(:clj
   (defn clear-interrupt
     "Clear the current thread's interrupt status and return its previous value."
     []
     (Thread/interrupted)))

#?(:clj
   (defn get-thread-id
     "Retrieves the thread ID."
     ([]
      (.getId ^Thread (Thread/currentThread)))
     ([^Thread thread]
      (.getId thread))))

#?(:clj
   (defn interrupt
     "Interrupt a thread."
     ([]
      (.interrupt ^Thread (Thread/currentThread)))
     ([^Thread thread]
      (.interrupt thread))))

#?(:clj
   (defn thread?
     "Check if provided object is a thread instance."
     [t]
     (instance? Thread t)))

#?(:clj
   (defn sleep
     "Turn the current thread to sleep accept a number of milliseconds or
  Duration instance. Negative values are rejected."
     [ms]
     (let [ms (if (instance? Duration ms)
                (if (.isNegative ^Duration ms)
                  (throw (IllegalArgumentException. "sleep duration must not be negative"))
                  (.toMillis ^Duration ms))
                ms)]
       (if (neg? ms)
         (throw (IllegalArgumentException. "sleep duration must not be negative"))
         (Thread/sleep (long ms))))))

#?(:clj
   (defn throw-uncaught
     "Throw an exception to the current uncaught exception handler."
     [cause]
     (let [thr (current-thread)
           hdl (.getUncaughtExceptionHandler ^Thread thr)]
       (.uncaughtException ^Thread$UncaughtExceptionHandler hdl
                           ^Thread thr
                           ^Throwable cause))))

#?(:clj
   (extend-protocol pt/IJoinable
     Thread
     (-join
       ([it] (.join ^Thread it))
       ([it duration]
        (if (instance? Duration duration)
          (.join ^Thread it ^Duration duration)
          (.join ^Thread it (int duration)))))

     CountDownLatch
     (-join
       ([it]
        (.await ^CountDownLatch it))
       ([it duration]
        (let [timeout (if (instance? Duration duration)
                        (.toMillis ^Duration duration)
                        (long duration))]
          (.await ^CountDownLatch it ^long timeout TimeUnit/MILLISECONDS))))))

;; #?(:clj
;;    (defn structured-task-scope
;;      ([]
;;       (pu/with-compile-cond structured-task-scope-available?
;;         (java.util.concurrent.StructuredTaskScope.)
;;         (throw (IllegalArgumentException. "implementation not available"))))
;;      ([& {:keys [name preset] :as options}]
;;       (pu/with-compile-cond structured-task-scope-available?
;;         (let [tf (options->thread-factory options :virtual)]
;;           (case preset
;;             :shutdown-on-success
;;             (java.util.concurrent.StructuredTaskScope$ShutdownOnSuccess.
;;              ^String name ^ThreadFactory tf)

;;             :shutdown-on-failure
;;             (java.util.concurrent.StructuredTaskScope$ShutdownOnFailure.
;;              ^String name ^ThreadFactory tf)

;;             (java.util.concurrent.StructuredTaskScope.
;;              ^String name ^ThreadFactory tf)))

;;         (throw (IllegalArgumentException. "implementation not available"))))))

;; #?(:clj
;;    (pu/with-compile-cond structured-task-scope-available?
;;      (extend-type java.util.concurrent.StructuredTaskScope$Subtask
;;        pt/IState
;;        (-extract
;;          ([it]
;;           (let [state (.state ^java.util.concurrent.StructuredTaskScope$Subtask it)]
;;             (case (str state)
;;               "UNAVAILABLE" nil
;;               "FAILED"      (.exception ^java.util.concurrent.StructuredTaskScope$Subtask it)
;;               "SUCCESS"     (.get ^java.util.concurrent.StructuredTaskScope$Subtask it))))
;;          ([it default]
;;           (or (pt/-extract it) default)))

;;        (-pending? [it]
;;          (let [state (.state ^java.util.concurrent.StructuredTaskScope$Subtask it)]
;;            (not= state java.util.concurrent.StructuredTaskScope$Subtask$State/UNAVAILABLE)))
;;        (-rejected? [it]
;;          (let [state (.state ^java.util.concurrent.StructuredTaskScope$Subtask it)]
;;            (= state java.util.concurrent.StructuredTaskScope$Subtask$State/FAILED)))
;;        (-resolved? [it]
;;          (let [state (.state ^java.util.concurrent.StructuredTaskScope$Subtask it)]
;;            (= state java.util.concurrent.StructuredTaskScope$Subtask$State/SUCCESS))))))

;; #?(:clj
;;    (pu/with-compile-cond structured-task-scope-available?
;;      (extend-type java.util.concurrent.StructuredTaskScope
;;        pt/IAwaitable
;;        (-await!
;;          ([it] (.join ^java.util.concurrent.StructuredTaskScope it))
;;          ([it duration]
;;           (let [duration (if (instance? Duration duration)
;;                            duration
;;                            (Duration/ofMillis duration))
;;                 deadline (Instant/now)
;;                 deadline (.plus ^Instant deadline
;;                                 ^TemporalAmount duration)]
;;             (.joinUntil ^java.util.concurrent.StructuredTaskScope it
;;                         ^Instant deadline))))

;;        pt/ICloseable
;;        (-closed? [it]
;;          (.isShutdown ^java.util.concurrent.StructuredTaskScope it))

;;        (-close!
;;          ([it]
;;           (.close ^java.util.concurrent.StructuredTaskScope it))
;;          ([it reason]
;;           (.close ^java.util.concurrent.StructuredTaskScope it)))

;;        pt/IExecutor
;;        (-exec! [it task]
;;          (let [task (wrap-bindings task)]
;;            (.fork ^java.util.concurrent.StructuredTaskScope it ^Callable task)
;;            nil))
;;        (-run! [it task]
;;          (let [task (wrap-bindings task)]
;;            (.fork ^java.util.concurrent.StructuredTaskScope it ^Callable task)))
;;        (-submit! [it task]
;;          (let [task (wrap-bindings task)]
;;            (.fork ^java.util.concurrent.StructuredTaskScope it ^Callable task))))))

;; #?(:clj
;;    (pu/with-compile-cond structured-task-scope-available?
;;      (extend-type java.util.concurrent.StructuredTaskScope$ShutdownOnFailure
;;        pt/IAwaitable
;;        (-await!
;;          ([it]
;;           (.join ^java.util.concurrent.StructuredTaskScope$ShutdownOnFailure it)
;;           (.throwIfFailed ^java.util.concurrent.StructuredTaskScope$ShutdownOnFailure it))
;;          ([it duration]
;;           (let [duration (if (instance? Duration duration)
;;                            duration
;;                            (Duration/ofMillis duration))
;;                 deadline (Instant/now)
;;                 deadline (.plus ^Instant deadline
;;                                 ^TemporalAmount duration)]
;;             (.joinUntil ^java.util.concurrent.StructuredTaskScope$ShutdownOnFailure it ^Instant deadline)
;;             (.throwIfFailed ^java.util.concurrent.StructuredTaskScope$ShutdownOnFailure it)))))))

;; #?(:clj
;;    (defn managed-blocker
;;      {:no-doc true}
;;      [f]
;;      (let [state (volatile! nil)]
;;        (reify
;;          ForkJoinPool$ManagedBlocker
;;          (block [_]
;;            (try
;;              (vreset! state (.call ^Callable f))
;;              (catch Throwable cause#
;;                (vreset! state cause#)))
;;            true)
;;          (isReleasable [_]
;;            false)

;;          clojure.lang.IDeref
;;          (deref [_]
;;            (let [v @state]
;;              (if (instance? Throwable v)
;;                (throw v)
;;                v)))))))

;; (defmacro blocking
;;   {:no-doc true}
;;   [& body]
;;   `(let [f# (^:once fn* [] ~@body)
;;          m# (managed-blocker f#)]
;;      (ForkJoinPool/managedBlock m#)
;;      (deref m#)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; DEPRECATED | BACKWARD COMPATIBILITY
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

#?(:clj
   (extend-protocol pt/IAwaitable
     Object
     (-await!
       ([it] (pt/-join it))
       ([it duration] (pt/-join it duration)))))

#?(:clj
   (defn await!
     "Generic await operation. Block current thread until some operatiomn terminates.
     The return value is implementation specific.

     DEPRECATED: use `promesa.core/await`"
     {:deprecated "12.0.0"
      :no-doc true}
     ([resource]
      (pt/-join resource))
     ([resource duration]
      (pt/-join resource duration))))

#?(:clj
   (defn shutdown!
     "Shutdowns the executor service.

  DEPRECATED: replaced by `shutdown`"
     {:deprecated "12.0.0"
      :no-doc true}
     [^ExecutorService executor]
     (.shutdown executor)))

#?(:clj
   (defn shutdown-now!
     "Shutdowns and interrupts the executor service.

  DEPRECATED: replaced by `shutdown`"
     {:deprecated "12.0.0"
      :no-doc true}
     [^ExecutorService executor]
     (.shutdownNow executor)))

(defn exec!
  "Run the task in the provided executor, returns `nil`. Analogous to
  the `(.execute executor f)`. Fire and forget.

  Exception unsafe, can raise exceptions if the executor
  rejects the task.

  DEPRECATED: use `exec`"
  {:deprecated "12.0.0"
   :no-doc true}
  ([f]
   (let [f (wrap-bindings f)]
     (pt/-exec! (resolve-executor *default-executor*) f)))
  ([executor f]
   (let [f (wrap-bindings f)]
     (pt/-exec! (resolve-executor executor) f))))

(defn run!
  "Run the task in the provided executor.

  Exception unsafe, can raise exceptions if the executor
  rejects the task.

  DEPRECATED: use `run`"
  {:deprecated "12.0.0"
   :no-doc true}
  ([f]
   (let [f (wrap-bindings f)]
     (pt/-run! (resolve-executor *default-executor*) f)))
  ([executor f]
   (let [f (wrap-bindings f)]
     (pt/-run! (resolve-executor executor) f))))

(defn submit!
  "Submit a task to be executed in a provided executor
  and return a promise that will be completed with
  the return value of a task.

  Exception unsafe, can raise exceptions if the executor
  rejects the task.

  DEPRECATED: use `submit`"
  {:deprecated "12.0.0"
   :no-doc true}
  ([f]
   (let [f (wrap-bindings f)]
     (pt/-submit! (resolve-executor *default-executor*) f)))
  ([executor f]
   (let [f (wrap-bindings f)]
     (pt/-submit! (resolve-executor executor) f))))

(defn schedule!
  "Schedule a callable to be executed after the `ms` delay
  is reached.

  In JVM it uses a scheduled executor service and in JS
  it uses the `setTimeout` function.

  Exception unsafe, can raise exceptions if the executor
  rejects the task.

  DEPRECATED: use `schedule`"
  {:deprecated "12.0.0"
   :no-doc true}
  ([ms f]
   (pt/-schedule! (resolve-scheduler) ms f))
  ([scheduler ms f]
   (pt/-schedule! (resolve-scheduler scheduler) ms f)))

#?(:clj
   (defn invoke!
     "Invoke a function to be executed in the provided executor
  or the default one, and waits for the result. Useful for using
  in virtual threads.

  DEPRECATED"
     {:deprecated "12.0.0"
      :no-doc true}
     ([f]
      (invoke *default-executor* f))
     ([executor f]
      (invoke executor f))))

#?(:clj
   (defn configure-default-executor!
     {:deprecated "12.0.0"
      :no-doc true}
     [& params]
     (apply configure-default-executor params)))

#?(:clj
   (defn set-name!
     "Rename thread."
     {:deprecated "12.0.0"
      :no-doc true}
     ([name] (set-name! (current-thread) name))
     ([thread name] (.setName ^Thread thread ^String name))))

#?(:clj
   (defn thread-id
     "Retrieves the thread ID."
     {:deprecated "11.0.0"
      :no-doc true}
     ([]
      (.getId ^Thread (Thread/currentThread)))
     ([^Thread thread]
      (.getId thread))))

#?(:clj
   (defn interrupt!
     "Interrupt a thread.

  DEPRECATED: replaced by `interrupt`"
     {:deprecated "12.0.0"
      :no-doc true}
     ([]
      (.interrupt (Thread/currentThread)))
     ([^Thread thread]
      (.interrupt thread))))

#?(:clj
   (defn throw-uncaught!
     "Throw an exception to the current uncaught exception handler.

  DEPRECATED: replaced by `throw-uncaught`"
     {:deprecated "12.0.0"
      :no-doc true}
     [cause]
     (throw-uncaught cause)))

(defn close!
  {:no-doc true
   :deprecated true}
  ([o]
   (pt/-close o))
  ([o reason]
   (pt/-close o reason)))
