(ns promesa.tests.exec-test
  (:require
   [promesa.core :as p]
   [promesa.exec.bulkhead :as pbh]
   [promesa.exec :as px]
   [promesa.util :as pu]
   [promesa.protocols :as pt]
   [clojure.test :as t])
  (:import
   java.util.concurrent.Callable
   java.util.concurrent.CancellationException
   java.util.concurrent.CompletableFuture
   java.util.concurrent.CompletionException
   java.util.concurrent.ExecutionException
   java.util.concurrent.Executor
   java.util.concurrent.ExecutorService
   java.util.concurrent.FutureTask
   java.util.concurrent.RejectedExecutionException
   java.util.concurrent.ThreadFactory
   java.util.concurrent.atomic.AtomicReference))

(t/use-fixtures
  :each
  (fn [next]
    (binding [px/*default-executor* (px/forkjoin-executor)]
      (next)
      (.shutdown px/*default-executor*))))

(def ^:dynamic *my-dyn-var* nil)

(t/deftest interrupted-predicate-preserves-the-thread-interrupt-status
  (let [observed
        (try
          (px/interrupt)
          [(px/interrupted?)
           (px/interrupted? :current)
           (px/interrupted? (px/current-thread))]
          (finally
            (Thread/interrupted)))]
    (t/is (= [true true true] observed))))

(t/deftest clear-interrupt-returns-and-clears-the-current-thread-interrupt-status
  (let [observed
        (try
          (px/interrupt)
          [(px/clear-interrupt)
           (px/interrupted?)
           (px/clear-interrupt)]
          (finally
            (Thread/interrupted)))]
    (t/is (= [true false false] observed))))

(t/deftest future-task-defers-the-function-until-run
  (let [calls (atom 0)
        task  (px/future-task #(swap! calls inc))]
    (t/is (zero? @calls))
    (.run ^FutureTask task)
    (.run ^FutureTask task)
    (t/is (= 1 @calls (.get ^FutureTask task)))))

(t/deftest abort-prevents-a-created-future-task-from-running
  (let [ran  (atom false)
        task (px/future-task #(reset! ran true))]
    (p/abort task)
    (.run ^FutureTask task)
    (t/is (p/cancelled? task))
    (t/is (false? @ran))))

(t/deftest exec-fire-and-forget
  (let [called (atom false)
        cause (ex-info "inline" {})
        failure (px/exec :current-thread #(throw cause))]
    (t/is (nil? (px/exec :current-thread #(reset! called true))))
    (t/is @called)
    (t/is (p/rejected? failure))
    (t/is (identical? cause (pu/unwrap-exception (p/await failure)))))
  (let [cause (ex-info "submission" {})
        executor (reify java.util.concurrent.Executor
                   (execute [_ _] (throw cause)))
        failure (binding [px/*default-executor* executor]
                  (px/exec (constantly nil)))]
    (t/is (p/rejected? failure))
    (t/is (identical? cause (pu/unwrap-exception (p/await failure)))))
  (let [observed (promise)
        completed (promise)
        cause (ex-info "async" {})
        factory (reify java.util.concurrent.ThreadFactory
                  (newThread [_ task]
                    (doto (Thread. ^Runnable task)
                      (.setUncaughtExceptionHandler
                       (reify Thread$UncaughtExceptionHandler
                         (uncaughtException [_ _ error]
                           (deliver observed error)))))))
        executor (java.util.concurrent.Executors/newSingleThreadExecutor factory)]
    (try
      (binding [px/*default-executor* executor]
        (t/is (nil? (px/exec #(deliver completed true))))
        (t/is (= true (deref completed 5000 ::timeout)))
        (t/is (nil? (px/exec #(throw cause))))
        (t/is (identical? cause (deref observed 5000 ::timeout))))
      (finally
        (.shutdownNow executor)))))

(t/deftest check-dynamic-vars-with-dispatch
  (let [executor (px/single-executor)
        result   (binding [*my-dyn-var* 10]
                   (px/with-dispatch executor
                     (+ *my-dyn-var* 1)))]
    (t/is (= 11 @result))))

(t/deftest check-dynamic-vars-future
  (let [result (binding [*my-dyn-var* 10]
                 (p/future (+ *my-dyn-var* 1)))]
    (t/is (= 11 @result))))

(t/deftest check-dynamic-vars-thread
  (let [result (binding [*my-dyn-var* 10]
                 (p/thread (+ *my-dyn-var* 1)))]
    (t/is (= 11 @result))))

(when px/virtual-threads-available?
  (t/deftest check-dynamic-vars-vthread
    (let [result (binding [*my-dyn-var* 10]
                   (p/vthread (+ *my-dyn-var* 1)))]
      (t/is (= 11 @result)))))

(t/deftest with-executor-closes-pool-1
  (let [executor (px/single-executor)]
    (px/with-executor ^:interrupt executor
      (px/with-dispatch executor
        (Thread/sleep 1000)))

    (let [cause (p/await (px/submit executor (constantly nil)))
          cause (pu/unwrap-exception cause)]
      (t/is (instance? java.util.concurrent.RejectedExecutionException cause)))))

(t/deftest with-executor-closes-pool-2
  (let [executor (px/single-executor)]
    (pu/close executor)
    (let [cause (p/await (px/submit executor (constantly nil)))
          cause (pu/unwrap-exception cause)]
      (t/is (instance? java.util.concurrent.RejectedExecutionException cause)))))

(t/deftest pmap-sample-1
  (let [result (->> (range 5) (pmap inc) vec)]
    (t/is (= result [1 2 3 4 5]))))

(t/deftest pmap-sample-2
  (let [result (pmap + (range 5) (range 5))]
    (t/is (= result [0 2 4 6 8]))))


(def ^:dynamic *context* nil)

(defn- queued-executor
  [queued]
  (reify Executor
    (execute [_ command] (deliver queued command))))

(defn- thread-factory-with-interrupt
  [before-interrupt]
  (reify ThreadFactory
    (newThread [_ command]
      (proxy [Thread] [^Runnable command]
        (interrupt []
          (before-interrupt)
          (proxy-super interrupt))))))

(defn- unprintable-failure
  []
  (proxy [RuntimeException] ["unprintable failure"]
    (toString []
      (throw (IllegalStateException. "cannot format failure")))))

(t/deftest submit-cancel-and-abort-skip-queued-tasks
  (doseq [stop [p/cancel p/abort]]
    (let [queued (promise)
          ran    (promise)
          result (px/submit (queued-executor queued) #(deliver ran true))]
      (t/is (identical? result (stop result)))
      (let [command (deref queued 5000 ::timeout)]
        (when (t/is (instance? Runnable command))
          (.run ^Runnable command)))
      (t/is (not (realized? ran)))
      (t/is (p/cancelled? result)))))

(t/deftest submit-skips-queued-task-if-result-was-resolved-externally
  (let [queued (promise)
        ran    (promise)
        result (px/submit (queued-executor queued) #(deliver ran true))]
    (p/resolve result :external)
    (let [command (deref queued 5000 ::timeout)]
      (when (t/is (instance? Runnable command))
        (.run ^Runnable command)))
    (t/is (not (realized? ran)))
    (t/is (= :external (p/await result 5000 ::timeout)))))

(t/deftest cancel-does-not-interrupt-running-java-tasks
  (doseq [[kind dispatch]
          [[:submit px/submit]
           [:schedule (fn [executor f] (px/schedule executor 0 f))]
           [:future (fn [executor f]
                      (.submit ^ExecutorService executor ^Callable (pu/->Callable f)))]]]
    (t/testing (name kind)
      (let [executor (px/scheduled-executor)
            started  (promise)
            release  (promise)
            outcome  (promise)]
        (try
          (let [result (dispatch executor
                                 (fn []
                                   (deliver started true)
                                   (deliver outcome
                                            (try
                                              (let [value (deref release 5000 ::timeout)]
                                                (if (.isInterrupted (Thread/currentThread))
                                                  :interrupted
                                                  value))
                                              (catch InterruptedException _
                                                :interrupted)))))]
            (when (t/is (true? (deref started 5000 ::timeout)))
              (t/is (identical? result (p/cancel result)))
              (t/is (p/cancelled? result))
              (deliver release :released)
              (t/is (= :released (deref outcome 5000 ::timeout)))))
          (finally
            (deliver release :cleanup)
            (px/shutdown-now executor)))))))

(t/deftest submit-abort-interrupts-running-task
  (let [executor    (px/single-executor)
        started     (promise)
        interrupted (promise)
        release     (promise)
        submit      (fn []
                      (deliver started true)
                      (try
                        (deref release 5000 ::timeout)
                        (catch InterruptedException _
                          (deliver interrupted true)
                          (deref release 5000 ::timeout)))
                      :finished)]
    (try
      (let [result (px/submit executor submit)]
        (t/is (true? (deref started 5000 ::timeout)))
        (t/is (identical? result (p/abort result)))
        (t/is (true? (deref interrupted 2000 ::timeout)))
        (t/is (p/cancelled? result))
        (deliver release true)
        (let [next (px/submit executor #(.isInterrupted (Thread/currentThread)))]
          (t/is (false? (p/await next 5000 ::timeout))))
        (t/is (p/cancelled? result)))
      (finally
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest abort-does-not-interrupt-an-already-cancelled-submit-task
  (let [executor (px/single-executor)
        started  (promise)
        release  (promise)
        exited   (promise)]
    (try
      (let [result (px/submit executor
                              (fn []
                                (deliver started true)
                                (try
                                  (deref release 5000 ::timeout)
                                  (deliver exited :normal)
                                  (catch InterruptedException _
                                    (deliver exited :interrupted)))))]
        (t/is (true? (deref started 5000 ::timeout)))
        (t/is (identical? result (p/cancel result)))
        (t/is (identical? result (p/abort result)))
        (t/is (p/cancelled? result))
        (deliver release true)
        (t/is (= :normal (deref exited 5000 ::timeout))))
      (finally
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest abort-interrupts-running-java-future
  (let [executor    (px/single-executor)
        started     (promise)
        interrupted (promise)
        release     (promise)
        task        (pu/->Callable
                     (fn []
                       (deliver started true)
                       (try
                         (deref release 5000 ::timeout)
                         (catch InterruptedException _
                           (deliver interrupted true)))))]
    (try
      (let [result (.submit ^ExecutorService executor ^Callable task)]
        (t/is (true? (deref started 5000 ::timeout)))
        (t/is (identical? result (p/abort result)))
        (t/is (p/cancelled? result))
        (t/is (true? (deref interrupted 5000 ::timeout))))
      (finally
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest concurrent-cancel-publishes-cancellation-without-another-interrupt
  (let [started     (promise)
        release     (promise)
        interrupt   (promise)
        continue    (promise)
        interrupts  (atom 0)
        executor    (px/single-executor
                     :factory (thread-factory-with-interrupt
                               (fn []
                                 (when (= 1 (swap! interrupts inc))
                                   (deliver interrupt true)
                                   (deref continue 5000 ::timeout)))))]
    (try
      (let [result (p/thread-call executor
                                  (fn []
                                    (deliver started true)
                                    (deref release 5000 ::timeout)))]
        (t/is (true? (deref started 5000 ::timeout)))
        (let [canceller (future (.cancel ^CompletableFuture result true))]
          (t/is (true? (deref interrupt 5000 ::timeout)))
          (t/is (p/pending? result))
          (t/is (true? (.cancel ^CompletableFuture result true)))
          (t/is (p/cancelled? result))
          (t/is (= 1 @interrupts))
          (deliver continue true)
          (t/is (true? (deref canceller 5000 ::timeout)))))
      (finally
        (deliver continue true)
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest submit-abort-propagates-interrupt-failure-after-publishing-cancellation
  (let [started  (promise)
        release  (promise)
        exited   (promise)
        deny?    (atom true)
        failure  (SecurityException. "cannot interrupt worker")
        executor (px/single-executor
                  :factory (thread-factory-with-interrupt
                            (fn []
                              (when (compare-and-set! deny? true false)
                                (throw failure)))))]
    (try
      (let [result (px/submit executor
                              (fn []
                                (deliver started true)
                                (deref release 5000 ::timeout)
                                (deliver exited true)))]
        (t/is (true? (deref started 5000 ::timeout)))
        (let [thrown (try
                       (p/abort result)
                       nil
                       (catch SecurityException cause
                         cause))]
          (t/is (identical? failure thrown))
          (t/is (p/cancelled? result))
          (t/is (not (realized? exited))))
        (deliver release true)
        (t/is (true? (deref exited 5000 ::timeout))))
      (finally
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest submit-abort-preserves-interrupt-failure-if-a-callback-fails
  (let [started  (promise)
        release  (promise)
        called   (promise)
        deny     (atom true)
        failure  (SecurityException. "cannot interrupt worker")
        executor (px/single-executor
                  :factory (thread-factory-with-interrupt
                            (fn []
                              (when (compare-and-set! deny true false)
                                (throw failure)))))]
    (try
      (let [result (px/submit executor
                              (fn []
                                (deliver started true)
                                (deref release 5000 ::timeout)))]
        (when (t/is (true? (deref started 5000 ::timeout)))
          (.handle ^CompletableFuture result
                   (pu/->Function2
                    (fn [_ cause]
                      (deliver called (instance? CancellationException cause))
                      (throw (unprintable-failure)))))
          (let [thrown (try
                         (p/abort result)
                         nil
                         (catch Throwable cause
                           cause))]
            (t/is (true? (deref called 5000 ::timeout)))
            (t/is (identical? failure thrown))
            (t/is (p/cancelled? result)))))
      (finally
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest submit-cancel-cannot-replace-finished-task-before-publication
  (doseq [failure [nil (ex-info "task failure" {})]]
    (let [executor  (px/single-executor)
          ready     (promise)
          release   (promise)
          publish   @#'px/publish-task-result]
      (try
        (with-redefs-fn {#'px/publish-task-result
                         (fn [task result]
                           (deliver ready true)
                           (deref release 5000 ::timeout)
                           (publish task result))}
          (fn []
            (let [result (px/submit executor
                                    (fn []
                                      (if failure
                                        (throw failure)
                                        :finished)))]
              (t/is (true? (deref ready 5000 ::timeout)))
              (t/is (p/pending? result))
              (t/is (false? (.cancel ^CompletableFuture result true)))
              (deliver release true)
              (let [outcome (p/await result 5000 ::timeout)]
                (if failure
                  (do
                    (t/is (p/rejected? result))
                    (t/is (identical? failure (pu/unwrap-exception outcome))))
                  (t/is (= :finished outcome))))
              (t/is (false? (.cancel ^CompletableFuture result true))))))
        (finally
          (deliver release true)
          (px/shutdown-now executor))))))

(t/deftest submit-cancel-does-not-interrupt-externally-completed-result
  (doseq [failure [nil (ex-info "external failure" {})]]
    (let [executor (px/single-executor)
          started  (promise)
          release  (promise)
          exited   (promise)
          value    (Object.)]
      (try
        (let [result (px/submit executor
                                (fn []
                                  (deliver started true)
                                  (try
                                    (deref release 5000 ::timeout)
                                    (deliver exited :normal)
                                    (catch InterruptedException _
                                      (deliver exited :interrupted)))))]
          (t/is (true? (deref started 5000 ::timeout)))
          (if failure
            (p/reject result failure)
            (p/resolve result value))
          (t/is (false? (.cancel ^CompletableFuture result true)))
          (deliver release true)
          (t/is (= :normal (deref exited 5000 ::timeout)))
          (let [outcome (p/await result 5000 ::timeout)]
            (if failure
              (do
                (t/is (p/rejected? result))
                (t/is (identical? failure (pu/unwrap-exception outcome))))
              (t/is (identical? value outcome)))))
        (finally
          (deliver release true)
          (px/shutdown-now executor))))))

(t/deftest submit-cancel-cannot-overwrite-concurrent-external-completion
  (let [started     (promise)
        release     (promise)
        interrupt   (promise)
        continue    (promise)
        value       (Object.)
        executor    (px/single-executor
                     :factory (thread-factory-with-interrupt
                               (fn []
                                 (deliver interrupt true)
                                 (deref continue 5000 ::timeout))))]
    (try
      (let [result (px/submit executor
                              (fn []
                                (deliver started true)
                                (deref release 5000 ::timeout)))]
        (t/is (true? (deref started 5000 ::timeout)))
        (let [canceller (future (.cancel ^CompletableFuture result true))]
          (t/is (true? (deref interrupt 5000 ::timeout)))
          (t/is (p/pending? result))
          (p/resolve result value)
          (deliver continue true)
          (t/is (false? (deref canceller 5000 ::timeout)))
          (t/is (identical? value (p/await result 5000 ::timeout)))))
      (finally
        (deliver continue true)
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest submit-clears-private-task-link-after-worker-or-cancellation
  (doseq [cancel? [false true]]
    (let [executor (px/single-executor)
          started  (promise)
          release  (promise)
          link     (promise)
          factory  @#'px/task-promise]
      (try
        (with-redefs-fn {#'px/task-promise
                         (fn [task-ref]
                           (deliver link task-ref)
                           (factory task-ref))}
          (fn []
            (let [result (px/submit executor
                                    (fn []
                                      (deliver started true)
                                      (deref release 5000 ::timeout)
                                      :discarded))
                  task-ref (deref link 5000 ::timeout)]
              (t/is (true? (deref started 5000 ::timeout)))
              (when (t/is (instance? AtomicReference task-ref))
                (t/is (some? (.get ^AtomicReference task-ref)))
                (if cancel?
                  (do
                    (t/is (true? (.cancel ^CompletableFuture result false)))
                    (t/is (p/cancelled? result)))
                  (do
                    (p/resolve result :external)
                    (deliver release true)
                    ;; Wait for the worker Runnable, not just for the handler.
                    (t/is (nil? (p/await (px/run executor (constantly nil)) 5000 ::timeout)))
                    (t/is (= :external (p/await result 5000 ::timeout)))))
                (t/is (nil? (.get ^AtomicReference task-ref)))))))
        (finally
          (deliver release true)
          (px/shutdown-now executor))))))

(t/deftest submit-cancel-can-publish-after-worker-exits
  (let [started    (promise)
        release    (promise)
        publishing (promise)
        continue   (promise)
        interrupts (atom 0)
        executor   (px/single-executor
                    :factory (thread-factory-with-interrupt
                              (fn [] (swap! interrupts inc))))
        publish    @#'px/publish-task-cancellation]
    (try
      (with-redefs-fn {#'px/publish-task-cancellation
                       (fn [task-ref result]
                         (when (deliver publishing true)
                           (deref continue 5000 ::timeout))
                         (publish task-ref result))}
        (fn []
          (let [result (px/submit executor
                                  (fn []
                                    (deliver started true)
                                    (try
                                      (deref release 5000 ::timeout)
                                      (catch InterruptedException _
                                        (deref release 5000 ::timeout)))))]
            (t/is (true? (deref started 5000 ::timeout)))
            (let [canceller (future (.cancel ^CompletableFuture result true))]
              (t/is (true? (deref publishing 5000 ::timeout)))
              (deliver release true)
              (t/is (nil? (p/await (px/run executor (constantly nil)) 5000 ::timeout)))
              (t/is (p/pending? result))
              (t/is (true? (.cancel ^CompletableFuture result true)))
              (t/is (p/cancelled? result))
              (t/is (= 1 @interrupts))
              (deliver continue true)
              (t/is (true? (deref canceller 5000 ::timeout)))))))
      (finally
        (deliver continue true)
        (deliver release true)
        (px/shutdown-now executor)))))

(t/deftest submit-preserves-values-without-flattening-promises
  (let [inner  (p/resolved :nested)
        result (px/submit :current-thread (constantly inner))
        value  (ex-info "returned as a value" {})
        other  (px/submit :current-thread (constantly value))]
    (t/is (identical? inner (p/await result 5000 ::timeout)))
    (t/is (nil? (p/await (px/submit (constantly nil)) 5000 ::timeout)))
    (t/is (= :nested (p/await (p/mcat identity result) 5000 ::timeout)))
    (t/is (identical? value (p/await other 5000 ::timeout)))
    (t/is (p/resolved? other))))

(t/deftest submit-with-default-executor-conveys-bindings
  (let [result (binding [*context* :captured]
                 (px/submit (fn [] *context*)))]
    (t/is (= :captured (p/await result 5000 ::timeout)))))

(t/deftest submit-preserves-function-exceptions
  (doseq [cause [(ex-info "ordinary failure" {})
                 (AssertionError. "task assertion")
                 (ExecutionException. (ex-info "body execution exception" {}))
                 (CompletionException. (ex-info "body completion exception" {}))
                 (CancellationException. "body cancellation exception")]]
    (let [result (px/submit :current-thread #(throw cause))]
      (when (t/is (p/rejected? result))
        (t/is (not (p/cancelled? result)))
        (let [joined (try
                       (.join ^CompletableFuture result)
                       nil
                       (catch CompletionException error
                         error))
              caught (try
                       (.get ^CompletableFuture result)
                       nil
                       (catch ExecutionException error
                         error))]
          (if (instance? CompletionException cause)
            (do
              (t/is (identical? cause joined))
              (t/is (identical? (.getCause ^Throwable cause) (ex-cause caught))))
            (do
              (t/is (identical? cause (ex-cause joined)))
              (t/is (identical? cause (ex-cause caught))))))))))

(t/deftest submit-publishes-unprintable-completion-exception-by-identity
  (let [inner  (ex-info "inner cause" {})
        cause  (proxy [CompletionException] [^Throwable inner]
                 (toString []
                   (throw (IllegalStateException. "cannot format failure"))))
        result (px/submit :current-thread #(throw cause))]
    (when (t/is (true? (p/rejected? result)))
      (let [joined (try
                     (.join ^CompletableFuture result)
                     nil
                     (catch CompletionException error
                       error))
            caught (try
                     (.get ^CompletableFuture result)
                     nil
                     (catch ExecutionException error
                       error))]
        (t/is (true? (identical? cause joined)))
        (t/is (identical? inner (ex-cause caught)))))))

(t/deftest submit-publishes-unprintable-handler-failure
  (let [cause  (unprintable-failure)
        result (px/submit :current-thread #(throw cause))]
    (when (t/is (true? (p/rejected? result)))
      (let [joined (try
                     (.join ^CompletableFuture result)
                     nil
                     (catch CompletionException error
                       error))]
        (t/is (true? (identical? cause (ex-cause joined))))))))

(t/deftest submit-preserves-executor-rejection-contract
  (let [cause    (RejectedExecutionException. "rejected")
        executor (reify Executor (execute [_ _] (throw cause)))
        result   (px/submit executor (constantly :unused))]
    (when (t/is (p/rejected? result))
      (let [caught (try
                     (.get ^CompletableFuture result)
                     nil
                     (catch ExecutionException error
                       error))]
        (t/is (identical? cause (ex-cause caught)))))
    (let [caught (try
                   (px/submit! executor (constantly :unused))
                   nil
                   (catch RejectedExecutionException error
                     error))]
      (t/is (identical? cause caught)))))

(t/deftest submit-uses-the-result-of-a-custom-executor
  (let [result   (p/resolved :custom)
        executor (reify pt/IExecutor (-submit! [_ _] result))]
    (t/is (identical? result (px/submit executor (constantly :unused))))))

(t/deftest submit-with-context-1
  (let [context (reify
                  java.util.concurrent.Executor
                  (execute [_ f]
                    (.run ^Runnable f)))
        result (binding [*context* 11]
                 (px/submit context (fn []
                                      (binding [*context* (inc *context*)]
                                        *context*))))]
    (t/is (= @result 12))))

(t/deftest submit-with-context-2
  (let [context (px/single-executor)
        handler (fn []
                  (binding [*context* (inc *context*)]
                    *context*))
        result  (binding [*context* 11]
                  (px/submit context handler))]

    (t/is (= @result 12))))


(t/deftest submit-with-same-thread-executor
  (let [context (px/current-thread-executor)
        handler (fn []
                  (binding [*context* (inc *context*)]
                    *context*))
        result  (binding [*context* 11]
                  (px/submit :same-thread handler))]
    (t/is (= @result 12))))

(t/deftest create-with-cancelled-dispatch-rejects
  (let [called (atom false)
        ex     (reify pt/IExecutor
                 (-exec! [_ _task] nil)
                 (-run! [_ _task]
                   (let [cf (java.util.concurrent.CompletableFuture.)]
                     (.cancel cf true)
                     cf))
                 (-submit! [_ _task] nil))
        p1     (p/create (fn [resolve _]
                           (reset! called true)
                           (resolve 1))
                         ex)
        v1     (p/await p1 2000 ::timeout)
        cause  (if (instance? java.util.concurrent.CancellationException v1)
                 v1
                 (ex-cause v1))]
    (t/is (false? @called))
    (t/is (p/rejected? p1))
    (t/is (instance? java.util.concurrent.CancellationException cause))))

(t/deftest create-with-failed-minimal-dispatch-stage
  (let [called (atom false)
        boom   (ex-info "dispatch failed" {})
        cf     (java.util.concurrent.CompletableFuture.)
        _      (.completeExceptionally cf boom)
        ex     (reify pt/IExecutor
                 (-exec! [_ _task] nil)
                 (-run! [_ _task] (.minimalCompletionStage cf))
                 (-submit! [_ _task] nil))
        result (p/create (fn [_ _] (reset! called true)) ex)
        value  (p/await result 100 ::timeout)]
    (t/is (false? @called))
    (t/is (p/rejected? result))
    (t/is (identical? boom (ex-cause value)))))

(t/deftest all-and-any-accept-minimal-completion-stage
  (let [cf-ok  (java.util.concurrent.CompletableFuture.)
        ms-ok  (.minimalCompletionStage cf-ok)
        cf-ko  (java.util.concurrent.CompletableFuture.)
        ms-ko  (.minimalCompletionStage cf-ko)
        boom   (ex-info "minimal-boom" {})]
    (.complete cf-ok 42)
    (.completeExceptionally cf-ko boom)
    (t/is (= [42] (p/await (p/all [ms-ok] :fail-fast true) 2000 ::timeout)))
    (t/is (= 42 (p/await (p/any [ms-ok]) 2000 ::timeout)))
    (let [v (p/await (p/all [ms-ko] :fail-fast true) 2000 ::timeout)]
      (t/is (identical? boom (ex-cause v))))
    (t/is (= :good (p/await (p/any [ms-ko (p/resolved :good)]) 2000 ::timeout)))))

(t/deftest all-and-create-preserve-nested-cause-layer
  (let [e       (ex-info "nested" {})
        ee      (java.util.concurrent.ExecutionException. e)
        ce      (java.util.concurrent.CompletionException. ee)
        cf      (java.util.concurrent.CompletableFuture.)
        agg     (p/all [cf])
        agg-ff  (p/all [cf] :fail-fast true)
        ex      (reify pt/IExecutor
                  (-exec! [_ _task] nil)
                  (-run! [_ _task]
                    (let [d (java.util.concurrent.CompletableFuture.)]
                      (.completeExceptionally d ce)
                      d))
                  (-submit! [_ _task] nil))
        created (p/create (fn [_ _]) ex)]
    (.completeExceptionally cf ce)
    (t/is (identical? ee (ex-cause (p/await agg 2000 ::timeout))))
    (t/is (identical? ee (ex-cause (p/await agg-ff 2000 ::timeout))))
    (t/is (identical? ee (ex-cause (p/await created 2000 ::timeout))))))

(t/deftest wrap-bindings-captures-frame-on-same-thread
  ;; binding-conveyor-fn semantics replace the whole thread frame, but
  ;; promesa restores the previous frame object afterwards, so an
  ;; enclosing binding still exits normally on the same thread. Run
  ;; on one dedicated thread and observe the caller context after the
  ;; wrapped call, on both the return and throw paths.
  (let [result (promise)
        thread (Thread.
                (fn []
                  (binding [*context* ::caller]
                    (let [wrapped       (binding [*context* ::captured]
                                          (px/wrap-bindings (fn [] *context*)))
                          wrapped-throw (binding [*context* ::captured]
                                          (px/wrap-bindings
                                           (fn []
                                             (let [seen-throw *context*]
                                               (throw (ex-info "wrapped-boom" {:seen seen-throw}))))))
                          observations  (atom {})]
                      (binding [*context* ::other]
                        (swap! observations assoc :seen (wrapped)))
                      (swap! observations assoc :after-return *context*)
                      (try
                        (binding [*context* ::other]
                          (wrapped-throw))
                        (catch clojure.lang.ExceptionInfo e
                          (swap! observations assoc
                                 :threw true
                                 :throw-seen (:seen (ex-data e)))))
                      (swap! observations assoc :after-throw *context*)
                      (deliver result @observations)))))]
    (.start thread)
    (.join thread 5000)
    (t/is (false? (.isAlive thread)))
    (t/is (= {:seen         ::captured
              :after-return ::caller
              :threw        true
              :throw-seen   ::captured
              :after-throw  ::caller}
             (deref result 5000 ::timeout)))))

(t/deftest invoke-1
  (let [context (reify
                  java.util.concurrent.Executor
                  (execute [_ f]
                    (.run ^Runnable f)))
        result (px/invoke context (constantly 10))]
    (t/is (= result 10))))

(t/deftest invoke-2
  (let [context (px/single-executor)
        handler (fn []
                  (binding [*context* (inc *context*)]
                    *context*))

        result  (binding [*context* 11]
                  (px/invoke context handler))]

    (t/is (= result 12))))

(t/deftest invoke-on-shutdown-executor
  (let [executor (px/cached-executor)]
    (px/shutdown-now executor)
    (try
      (px/invoke executor (constantly 1))
      (t/is false "invoke should have thrown")
      (catch java.util.concurrent.ExecutionException e
        (t/is (instance? java.util.concurrent.RejectedExecutionException (.getCause e)))))))

(t/deftest invoke-bang-still-works
  (let [executor (px/cached-executor)]
    (try
      (t/is (= 10 (px/invoke! executor (constantly 10))))
      (finally
        (px/shutdown-now executor)))))

(t/deftest invoke-with-keyword-context
  (t/is (= 10 (px/invoke :cached (constantly 10)))))

(t/deftest invoke-propagates-task-exception
  (let [executor (px/cached-executor)]
    (try
      (px/invoke executor (fn [] (throw (ex-info "boom" {:code 1}))))
      (t/is false "invoke should have thrown")
      (catch java.util.concurrent.ExecutionException e
        (t/is (= "boom" (ex-message (.getCause e)))))
      (finally
        (px/shutdown-now executor)))))

(t/deftest invoke-timeout-interrupts-task
  (let [executor    (px/cached-executor)
        started     (java.util.concurrent.CountDownLatch. 1)
        interrupted (java.util.concurrent.CountDownLatch. 1)
        release     (java.util.concurrent.CountDownLatch. 1)]
    (try
      (try
        (px/invoke executor
                   (fn []
                     (.countDown started)
                     (try
                       (.await release)
                       (catch InterruptedException _
                         (.countDown interrupted))))
                   200)
        (t/is false "invoke should have thrown a timeout")
        (catch java.util.concurrent.TimeoutException _
          (t/is (zero? (.getCount started)) "task should have started")
          (t/is (.await interrupted 2 java.util.concurrent.TimeUnit/SECONDS)
                "running task should have been interrupted on timeout")))
      (finally
        (.countDown release)
        (px/shutdown-now executor)))))

(t/deftest invoke-waiter-interrupt-interrupts-task
  (let [executor       (px/cached-executor)
        started        (java.util.concurrent.CountDownLatch. 1)
        interrupted    (java.util.concurrent.CountDownLatch. 1)
        release        (java.util.concurrent.CountDownLatch. 1)
        waiter-error   (atom nil)
        waiter-flag    (atom nil)
        blocking-task  (fn []
                         (.countDown started)
                         (try
                           (.await release)
                           (catch InterruptedException _
                             (.countDown interrupted))))
        waiter         (px/fn->thread
                        (fn []
                          (try
                            (px/invoke executor blocking-task)
                            (catch InterruptedException e
                              (reset! waiter-flag (.isInterrupted (Thread/currentThread)))
                              (reset! waiter-error e)))))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS)
            "task should have started")
      (.interrupt ^Thread waiter)
      (.join ^Thread waiter 2000)
      (t/is (not (.isAlive ^Thread waiter)) "waiter thread should have finished")
      (t/is (instance? InterruptedException @waiter-error)
            "waiter should have received InterruptedException")
      (t/is (true? @waiter-flag)
            "interrupt status should be restored on the waiter thread")
      (t/is (.await interrupted 2 java.util.concurrent.TimeUnit/SECONDS)
            "running task should have been interrupted when the waiter was interrupted")
      (finally
        (.countDown release)
        (px/shutdown-now executor)
        ;; Clear any interrupt status leaked into this thread, if any.
        (Thread/interrupted)))))

(t/deftest sleep-supports-values-beyond-int-range
  (doseq [value [(inc (long Integer/MAX_VALUE))
                 (java.time.Duration/ofDays 30)]]
    (let [started  (java.util.concurrent.CountDownLatch. 1)
          finished (java.util.concurrent.CountDownLatch. 1)
          failure  (atom nil)
          thread   (Thread. (fn []
                              (.countDown started)
                              (try
                                (px/sleep value)
                                (catch InterruptedException _)
                                (catch Throwable e
                                  (reset! failure e)))
                              (.countDown finished)))]
      (.start thread)
      (try
        (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS)
              (str "sleep thread should start for " (pr-str value)))
        (.interrupt thread)
        (t/is (.await finished 2 java.util.concurrent.TimeUnit/SECONDS)
              (str "sleep should finish when interrupted for " (pr-str value)))
        (t/is (nil? @failure)
              (str "sleep should not fail for " (pr-str value)
                   ": " (some-> @failure str)))
        (finally
          (.join thread 2000))))))

(t/deftest sleep-rejects-negative-values
  (doseq [value [-1 -0.5
                 (java.time.Duration/ofMillis -1)
                 (java.time.Duration/ofNanos -1)]]
    (t/is (thrown? IllegalArgumentException (px/sleep value))
          (str "sleep should reject " (pr-str value)))))
