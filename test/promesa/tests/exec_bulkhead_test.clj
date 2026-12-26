(ns promesa.tests.exec-bulkhead-test
  (:require
   [promesa.core :as p]
   [promesa.exec.bulkhead :as pbh]
   [promesa.exec :as px]
   [promesa.util :as pu]
   [clojure.test :as t]))

(def ^:dynamic *context* 1)

(t/use-fixtures :each (fn [next]
                        (binding [px/*default-executor* (px/forkjoin-executor)]
                          ;; (prn "PRE" px/*default-executor*)
                          (next)
                          ;; (prn "POST" px/*default-executor*)
                          (.shutdown ^java.util.concurrent.ExecutorService px/*default-executor*))))

(defn timing-fn
  "Create a measurement checkpoint for time measurement of potentially
  asynchronous flow."
  []
  (let [p1 (System/nanoTime)]
    #(- (System/nanoTime) p1)))

(defn await-idle
  [instance permits]
  (let [^java.util.concurrent.Semaphore semaphore (:semaphore instance)
        ^java.util.concurrent.BlockingQueue queue (:queue instance)
        deadline (+ (System/nanoTime)
                    (.toNanos java.util.concurrent.TimeUnit/SECONDS 5))]
    (loop []
      ;; No producer adds work during this wait. Read the queue first:
      ;; a task removed from it must hold a permit until it completes.
      (let [stats {:queue (.size queue)
                   :permits (.availablePermits semaphore)}]
        (cond
          (and (zero? (:queue stats)) (= permits (:permits stats))) stats
          (>= (System/nanoTime) deadline) stats
          :else (do (Thread/yield) (recur)))))))

(defn- await-queue-size
  [instance expected]
  (let [deadline (+ (System/nanoTime)
                    (.toNanos java.util.concurrent.TimeUnit/SECONDS 5))]
    (loop []
      (let [size (:queue (pbh/get-stats instance))]
        (if (or (= expected size) (>= (System/nanoTime) deadline))
          size
          (do (Thread/yield) (recur)))))))

;; (t/deftest basic-operations-submit
;;   (let [instance (pbh/create {:permits 1 :type :executor})]
;;     (let [res (px/submit instance (timing-fn))]
;;       (t/is (p/promise? res))
;;       (t/is (< @res 10000000)))))

(t/deftest operations-with-executor-bulkhead
  (let [instance (pbh/create {:permits 1 :queue 1 :type :executor})
        started  (promise)
        release  (promise)]
    (try
      (let [res1 (px/submit instance
                            (fn []
                              (deliver started true)
                              (deref release 5000 ::timeout)))]
        (when (t/is (true? (deref started 5000 ::timeout)))
          (let [res2 (px/submit instance (constantly :second))
                res3 (px/submit instance (constantly :unexpected))]
            (doseq [result [res1 res2 res3]]
              (t/is (p/promise? result)))
            (t/is (p/pending? res1))
            (t/is (p/pending? res2))
            (t/is (p/rejected? res3))
            (let [cause (pu/unwrap-exception (p/await res3 5000 ::timeout))
                  data  (ex-data cause)]
              (t/is (= :bulkhead-error (:type data)))
              (t/is (= :capacity-limit-reached (:code data))))
            (deliver release :first)
            (t/is (= :first (deref res1 5000 ::timeout)))
            (t/is (= :second (deref res2 5000 ::timeout))))))
      (finally
        (deliver release :cleanup)))))

(t/deftest operations-with-semaphore-bulkhead
  (let [instance (pbh/create {:permits 1 :queue 1 :type :semaphore})
        started  (promise)
        release  (promise)]
    (try
      (let [res1 (px/with-dispatch :thread
                   (px/submit instance
                              (fn []
                                (deliver started true)
                                (deref release 5000 ::timeout))))]
        (when (t/is (true? (deref started 5000 ::timeout)))
          (let [res2 (px/with-dispatch :thread
                       (px/submit instance (constantly :second)))]
            ;; The semaphore bulkhead reports both the active task and the waiter.
            (when (t/is (= 2 (await-queue-size instance 2)))
              (let [res3  (px/with-dispatch :thread
                            (px/submit instance (constantly :unexpected)))
                    cause (pu/unwrap-exception (p/await res3 5000 ::timeout))
                    data  (ex-data cause)]
                (doseq [result [res1 res2 res3]]
                  (t/is (p/promise? result)))
                (t/is (p/pending? res1))
                (t/is (p/pending? res2))
                (t/is (p/rejected? res3))
                (t/is (= :bulkhead-error (:type data)))
                (t/is (= :capacity-limit-reached (:code data)))
                (deliver release :first)
                (t/is (= :first (deref res1 5000 ::timeout)))
                (t/is (= :second (deref res2 5000 ::timeout))))))))
      (finally
        (deliver release :cleanup)))))

(t/deftest bulkhead-with-invoke-1
  (let [instance (pbh/create {:permits 1 :queue 1 :type :semaphore})
        handler  (fn []
                   (binding [*context* (inc *context*)]
                     *context*))
        result1  (px/invoke instance handler)
        result2  (binding [*context* 11]
                   (px/invoke instance handler))]

    (t/is (= 2 result1))
    (t/is (= 12 result2))))

(t/deftest bulkhead-invoke-timeout-interrupts-task
  (let [instance    (pbh/create {:permits 1 :queue 2 :type :executor
                                 :executor (px/cached-executor)})
        started     (java.util.concurrent.CountDownLatch. 1)
        interrupted (java.util.concurrent.CountDownLatch. 1)
        release     (java.util.concurrent.CountDownLatch. 1)]
    (try
      (try
        (px/invoke instance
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
      ;; The permit must have been released by the interrupted task.
      (t/is (= 42 (px/invoke instance (constantly 42) 2000)))
      (finally
        (.countDown release)))))

(t/deftest bulkhead-invoke-wraps-cancellation-exception-from-body
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                               :executor (px/cached-executor)})
        thrower  (fn [] (throw (java.util.concurrent.CancellationException. "body-cancel")))]
    (let [cause (try
                  (px/invoke instance thrower)
                  (catch java.util.concurrent.ExecutionException e e))]
      (t/is (instance? java.util.concurrent.CancellationException (.getCause cause))))
    (let [cause (try
                  (px/invoke instance thrower 2000)
                  (catch java.util.concurrent.ExecutionException e e))]
      (t/is (instance? java.util.concurrent.CancellationException (.getCause cause))))))

(t/deftest bulkhead-invoke-cancel-before-start-does-not-run-body
  (let [instance (pbh/create {:permits 1 :queue 10 :type :executor
                               :executor (px/cached-executor)})
        started  (java.util.concurrent.CountDownLatch. 1)
        release  (java.util.concurrent.CountDownLatch. 1)
        res-a    (px/submit instance (fn []
                                       (.countDown started)
                                       (.await release)
                                       :a))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [ran    (atom false)
            exited (java.util.concurrent.CountDownLatch. 1)
            fut    (future (try (px/invoke instance (fn []
                                                      (reset! ran true)
                                                      :b))
                                (finally (.countDown exited))))]
        (loop [n 0]
          (when (and (< n 200) (not= 1 (:queue (pbh/get-stats instance))))
            (px/sleep 10)
            (recur (inc n))))
        (t/is (= 1 (:queue (pbh/get-stats instance))))
        (.cancel fut true)
        (t/is (.await exited 2 java.util.concurrent.TimeUnit/SECONDS))
        (.countDown release)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
        (t/is (false? @ran))
        (t/is (= 42 (px/invoke instance (constantly 42) 2000))))
      (finally
        (.countDown release)))))

(t/deftest bulkhead-with-invoke-2
  (let [executor (px/single-executor)
        instance (pbh/create {:permits 1 :queue 1 :type :executor :executor executor})
        handler  (fn []
                   (binding [*context* (inc *context*)]
                     *context*))
        result1  (px/invoke instance handler)
        result2  (binding [*context* 11]
                   (px/invoke instance handler))]
    (t/is (= 2 result1))
    (t/is (= 12 result2))))

(t/deftest bulkhead-dispatch-rejection-settles-submit
  (let [pool         (px/cached-executor)
        reject-next  (atom false)
        rejecting    (reify java.util.concurrent.Executor
                       (execute [_ runnable]
                         (if (and @reject-next
                                  (= "promesa.exec.bulkhead.Task"
                                     (.getName (class runnable))))
                           (do (reset! reject-next false)
                               (throw (java.util.concurrent.RejectedExecutionException. "test-reject")))
                           (.execute ^java.util.concurrent.ExecutorService pool ^Runnable runnable))))
        instance     (pbh/create {:permits 1 :queue 10 :type :executor :executor rejecting})
        started      (java.util.concurrent.CountDownLatch. 1)
        release      (java.util.concurrent.CountDownLatch. 1)
        res-a        (px/submit instance (fn []
                                           (.countDown started)
                                           (.await release)
                                           :a))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [res-b (px/submit instance (constantly :b))
            res-c (px/submit instance (constantly :c))]
        (reset! reject-next true)
        (.countDown release)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        (let [v (p/await res-b 5000 ::timeout)]
          (t/is (pu/execution-exception? v))
          (t/is (instance? java.util.concurrent.RejectedExecutionException (ex-cause v))))
        (t/is (= :c (deref res-c 5000 ::timeout)))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
        ;; Plain execute has no promise to settle, but the permit must return.
        (reset! reject-next true)
        (let [ran (atom false)
              rejected-again (java.util.concurrent.CountDownLatch. 1)]
          ;; Observe rejection independently from the result-free task.
          (add-watch reject-next ::rejected
                     (fn [_ _ old new]
                       (when (and old (not new)) (.countDown rejected-again))))
          (.execute ^java.util.concurrent.Executor instance
                    ^Runnable (reify Runnable
                                (run [_] (reset! ran true))))
          (t/is (.await rejected-again 5 java.util.concurrent.TimeUnit/SECONDS))
          (remove-watch reject-next ::rejected)
          (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
          (t/is (false? @ran)))
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)
        (.shutdown pool)))))

(t/deftest sync-bulkhead-invoke-acquire-timeout
  (let [instance  (pbh/create {:permits 1 :queue 2 :type :semaphore :timeout 100
                               :executor (px/cached-executor)})
        semaphore (:semaphore instance)]
    (.acquire ^java.util.concurrent.Semaphore semaphore)
    (try
      (let [cause (try
                    (px/invoke instance (constantly 42) 100)
                    (catch clojure.lang.ExceptionInfo e e))
            data  (ex-data cause)]
        (t/is (instance? clojure.lang.ExceptionInfo cause))
        (t/is (= :bulkhead-error (:type data)))
        (t/is (= :capacity-limit-reached (:code data))))
      (finally
        (.release ^java.util.concurrent.Semaphore semaphore)))
    (t/is (= 42 (px/invoke instance (constantly 42) 2000)))))

(t/deftest sync-bulkhead-invoke-runs-on-caller-thread
  (let [rejecting (reify java.util.concurrent.Executor
                    (execute [_ _runnable]
                      (throw (java.util.concurrent.RejectedExecutionException. "nope"))))
        instance  (pbh/create {:permits 1 :queue 2 :type :semaphore :executor rejecting})]
    (t/is (identical? (Thread/currentThread)
                      (px/invoke instance (fn [] (Thread/currentThread)))))
    (t/is (= 42 (px/invoke instance (constantly 42))))))

(t/deftest sync-bulkhead-invoke-throws-raw-task-exception
  (let [instance (pbh/create {:permits 1 :queue 2 :type :semaphore})
        cause    (try
                   (px/invoke instance (fn [] (throw (ex-info "sync-boom" {}))))
                   (catch clojure.lang.ExceptionInfo e e))]
    (t/is (instance? clojure.lang.ExceptionInfo cause))
    (t/is (= "sync-boom" (ex-message cause)))))

(t/deftest bulkhead-predicate
  (t/is (true? (pbh/bulkhead? (pbh/create {:type :executor}))))
  (t/is (true? (pbh/bulkhead? (pbh/create {:type :semaphore}))))
  (t/is (false? (pbh/bulkhead? nil)))
  (t/is (false? (pbh/bulkhead? {})))
  (t/is (false? (pbh/bulkhead? (px/cached-executor)))))

(t/deftest bulkhead-inline-executor-execute-throw-keeps-permit
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                                :executor (px/current-thread-executor)})
        cause    (ex-info "execute-boom" {})
        caught   (try
                   (.execute ^java.util.concurrent.Executor instance
                             ^Runnable (reify Runnable
                                         (run [_] (throw cause))))
                   (catch Throwable e e))]
    (t/is (identical? cause caught))
    (t/is (= 1 (:permits (pbh/get-stats instance))))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))
    (t/is (= 1 (:permits (pbh/get-stats instance))))))

(t/deftest bulkhead-exec-inline-body-failure-is-rejected
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                              :executor (px/current-thread-executor)})
        cause    (ex-info "inline exec failure" {})
        result   (px/exec instance #(throw cause))]
    (t/is (p/rejected? result))
    (t/is (identical? cause (pu/unwrap-exception (pu/try! @result))))
    (t/is (= {:permits 1 :queue 0} (select-keys (pbh/get-stats instance) [:permits :queue])))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))))

(t/deftest bulkhead-inline-task-dispatch-rejection-reaches-original-caller
  (let [cause    (java.util.concurrent.RejectedExecutionException. "task rejected")
        reject?  (atom true)
        executor (reify java.util.concurrent.Executor
                   (execute [_ runnable]
                     (if (and (= "promesa.exec.bulkhead.Task" (.getName (class runnable)))
                              (compare-and-set! reject? true false))
                       (throw cause)
                       (.run ^Runnable runnable))))
        instance (pbh/create {:permits 1 :queue 2 :type :executor :executor executor})
        ran      (atom false)
        caught   (try
                   (.execute ^java.util.concurrent.Executor instance
                             ^Runnable (reify Runnable (run [_] (reset! ran true))))
                   (catch Throwable e e))]
    (t/is (identical? cause caught))
    (t/is (false? @ran))
    (t/is (= {:permits 1 :queue 0} (select-keys (pbh/get-stats instance) [:permits :queue])))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))
    (t/is (= 1 (:permits (pbh/get-stats instance))))))

(t/deftest bulkhead-exec-inline-task-dispatch-rejection-is-rejected
  (let [cause    (java.util.concurrent.RejectedExecutionException. "task rejected")
        reject?  (atom true)
        executor (reify java.util.concurrent.Executor
                   (execute [_ runnable]
                     (if (and (= "promesa.exec.bulkhead.Task" (.getName (class runnable)))
                              (compare-and-set! reject? true false))
                       (throw cause)
                       (.run ^Runnable runnable))))
        instance (pbh/create {:permits 1 :queue 2 :type :executor :executor executor})
        ran      (atom false)
        result   (px/exec instance #(reset! ran true))]
    (t/is (p/rejected? result))
    (t/is (identical? cause (pu/unwrap-exception (pu/try! @result))))
    (t/is (false? @ran))
    (t/is (= {:permits 1 :queue 0} (select-keys (pbh/get-stats instance) [:permits :queue])))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))))

(t/deftest bulkhead-inline-dispatch-rejection-reaches-java-future-caller
  (let [cause    (java.util.concurrent.RejectedExecutionException. "task rejected")
        reject?  (atom true)
        executor (reify java.util.concurrent.Executor
                   (execute [_ runnable]
                     (if (and (= "promesa.exec.bulkhead.Task" (.getName (class runnable)))
                              (compare-and-set! reject? true false))
                       (throw cause)
                       (.run ^Runnable runnable))))
        instance (pbh/create {:permits 1 :queue 2 :type :executor :executor executor})
        ran      (atom false)
        caught   (try
                   (java.util.concurrent.CompletableFuture/supplyAsync
                    ^java.util.function.Supplier (reify java.util.function.Supplier
                                                   (get [_] (reset! ran true)))
                    ^java.util.concurrent.Executor instance)
                   (catch Throwable e e))]
    (t/is (identical? cause caught))
    (t/is (false? @ran))
    (t/is (= {:permits 1 :queue 0} (select-keys (pbh/get-stats instance) [:permits :queue])))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))))

(t/deftest bulkhead-late-same-thread-task-rejection-does-not-escape
  (let [cause    (java.util.concurrent.RejectedExecutionException. "late rejection")
        reject?  (atom false)
        executor (reify java.util.concurrent.Executor
                   (execute [_ runnable]
                     (if (and (= "promesa.exec.bulkhead.Task" (.getName (class runnable)))
                              (compare-and-set! reject? true false))
                       (throw cause)
                       (.run ^Runnable runnable))))
        instance (pbh/create {:permits 1 :queue 3 :type :executor :executor executor})
        events   (atom [])]
    (.execute ^java.util.concurrent.Executor instance
              ^Runnable
              (reify Runnable
                (run [_]
                  (.execute ^java.util.concurrent.Executor instance
                            ^Runnable (reify Runnable (run [_] (swap! events conj :rejected))))
                  (.execute ^java.util.concurrent.Executor instance
                            ^Runnable (reify Runnable (run [_] (swap! events conj :later))))
                  (reset! reject? true)
                  (swap! events conj :outer))))
    (t/is (= [:outer :later] @events))
    (t/is (= {:permits 1 :queue 0} (select-keys (pbh/get-stats instance) [:permits :queue])))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))))

(t/deftest bulkhead-remains-compatible-with-executors-and-combinators
  (let [instance (pbh/create {:permits 1 :queue 3 :type :executor
                              :executor (px/current-thread-executor)})
        ran      (atom false)]
    (t/is (instance? java.util.concurrent.Executor instance))
    (t/is (nil? (px/exec instance #(reset! ran true))))
    (t/is (true? @ran))
    (t/is (nil? (deref (px/run instance (fn [])) 2000 ::timeout)))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))
    (t/is (= 43 (px/invoke instance (constantly 43))))
    (t/is (= 44 (.get (java.util.concurrent.CompletableFuture/supplyAsync
                       ^java.util.function.Supplier (reify java.util.function.Supplier
                                                      (get [_] 44))
                       ^java.util.concurrent.Executor instance)
                      2 java.util.concurrent.TimeUnit/SECONDS)))
    (t/is (= 45 (deref (p/then (p/resolved 44) inc instance) 2000 ::timeout)))))

(t/deftest bulkhead-promesa-operations-preserve-body-failure
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                              :executor (px/current-thread-executor)})
        cause    (ex-info "body failure" {})
        thrower  #(throw cause)]
    (doseq [result [(px/run instance thrower) (px/submit instance thrower)]]
      (t/is (identical? cause (pu/unwrap-exception (pu/try! @result)))))
    (let [failure (try (px/invoke instance thrower)
                       (catch java.util.concurrent.ExecutionException e e))]
      (t/is (identical? cause (.getCause ^java.util.concurrent.ExecutionException failure))))
    (t/is (= 42 (px/invoke instance (constantly 42))))
    (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))))

(t/deftest bulkhead-queued-inline-failure-does-not-escape-unrelated-execute
  (let [instance (pbh/create {:permits 1 :queue 3 :type :executor
                              :executor (px/current-thread-executor)})
        events   (atom [])
        cause    (ex-info "queued-boom" {})]
    (.execute ^java.util.concurrent.Executor instance
              ^Runnable
              (reify Runnable
                (run [_]
                  (.execute ^java.util.concurrent.Executor instance
                            ^Runnable (reify Runnable
                                        (run [_]
                                          (swap! events conj :failed)
                                          (throw cause))))
                  (.execute ^java.util.concurrent.Executor instance
                            ^Runnable (reify Runnable
                                        (run [_] (swap! events conj :later))))
                  (swap! events conj :outer))))
    (t/is (= [:outer :failed :later] @events))
    (t/is (= 1 (:permits (pbh/get-stats instance))))
    (t/is (= 0 (:queue (pbh/get-stats instance))))))

(t/deftest bulkhead-inline-failure-still-drains-accepted-work
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                              :executor (px/current-thread-executor)})
        cause    (ex-info "outer-boom" {})
        ran      (atom false)
        caught   (try
                   (.execute ^java.util.concurrent.Executor instance
                             ^Runnable
                             (reify Runnable
                               (run [_]
                                 (.execute ^java.util.concurrent.Executor instance
                                           ^Runnable (reify Runnable
                                                       (run [_] (reset! ran true))))
                                 (throw cause))))
                   (catch Throwable e e))]
    (t/is (identical? cause caught))
    (t/is (true? @ran))
    (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))))

(t/deftest bulkhead-inline-drain-large-backlog-completes
  (let [instance (pbh/create {:permits 1 :queue 10000 :type :executor
                               :executor (px/current-thread-executor)})
        started  (java.util.concurrent.CountDownLatch. 1)
        release  (java.util.concurrent.CountDownLatch. 1)
        blocker  (future (px/submit instance (fn []
                                               (.countDown started)
                                               (.await release)
                                               :blocker)))
        counter  (atom 0)]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [results (loop [n 6000
                           acc []]
                      (if (zero? n)
                        acc
                        (recur (dec n)
                               (conj acc (px/submit instance
                                                    (fn []
                                                      (swap! counter inc)
                                                      :done))))))]
        (.countDown release)
        (t/is (= :blocker (deref (deref blocker 5000 ::timeout) 5000 ::timeout)))
        (t/is (= 6000 (count (deref (p/all results) 10000 ::timeout))))
        (t/is (= 6000 @counter))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue]))))
      (finally
        (.countDown release)))))

(t/deftest bulkhead-second-thread-dispatches-while-first-blocked
  (let [instance (pbh/create {:permits 2 :queue 10 :type :executor
                               :executor (px/current-thread-executor)})
        started  (java.util.concurrent.CountDownLatch. 1)
        release  (java.util.concurrent.CountDownLatch. 1)
        blocker  (future (px/submit instance (fn []
                                               (.countDown started)
                                               (.await release)
                                               :blocker)))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (t/is (= :second (deref (px/submit instance (constantly :second)) 2000 ::timeout)))
      (.countDown release)
      (t/is (= :blocker (deref (deref blocker 5000 ::timeout) 5000 ::timeout)))
      (t/is (= 2 (:permits (pbh/get-stats instance))))
      (finally
        (.countDown release)))))

(t/deftest bulkhead-nested-invoke-uses-free-permit
  (let [instance (pbh/create {:permits 2 :queue 10 :type :executor
                               :executor (px/current-thread-executor)})]
    (t/is (= :inner (px/invoke instance
                               (fn [] (px/invoke instance (fn [] :inner) 2000))
                               2000)))
    (t/is (= 2 (:permits (pbh/get-stats instance))))))

(t/deftest bulkhead-inline-executor-body-throw-keeps-permit
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor
                               :executor (px/current-thread-executor)})
        res      (px/submit instance (fn [] (throw (ex-info "body-boom" {}))))]
    (t/is (p/rejected? res))
    (t/is (= "body-boom" (ex-message (pu/unwrap-exception (pu/try! @res)))))
    (t/is (= 1 (:permits (pbh/get-stats instance))))
    (t/is (= 42 (deref (px/submit instance (constantly 42)) 2000 ::timeout)))
    (t/is (= 1 (:permits (pbh/get-stats instance))))))

(t/deftest bulkhead-reactivation-rejection-settles-queued
  (let [pool        (px/cached-executor)
        rejecting?  (atom false)
        rejecting   (reify java.util.concurrent.Executor
                      (execute [_ runnable]
                        (if @rejecting?
                          (throw (java.util.concurrent.RejectedExecutionException. "shutdown"))
                          (.execute ^java.util.concurrent.ExecutorService pool ^Runnable runnable))))
        instance    (pbh/create {:permits 1 :queue 10 :type :executor :executor rejecting})
        started     (java.util.concurrent.CountDownLatch. 1)
        release     (java.util.concurrent.CountDownLatch. 1)
        res-a       (px/submit instance (fn []
                                          (.countDown started)
                                          (.await release)
                                          :a))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [res-b    (px/submit instance (constantly :b))
            res-c    (px/run instance (constantly :c))
            future-d (future (try (px/invoke instance (constantly :d))
                                  (catch java.util.concurrent.ExecutionException e e)))]
        (loop [n 0]
          (when (and (< n 200) (not= 3 (:queue (pbh/get-stats instance))))
            (px/sleep 10)
            (recur (inc n))))
        (t/is (= 3 (:queue (pbh/get-stats instance))))
        (reset! rejecting? true)
        (.countDown release)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        (let [v (p/await res-b 2000 ::timeout)]
          (t/is (pu/execution-exception? v))
          (t/is (instance? java.util.concurrent.RejectedExecutionException (ex-cause v))))
        (let [v (p/await res-c 2000 ::timeout)]
          (t/is (pu/execution-exception? v))
          (t/is (instance? java.util.concurrent.RejectedExecutionException (ex-cause v))))
        (let [e (deref future-d 2000 ::timeout)]
          (t/is (instance? java.util.concurrent.ExecutionException e))
          (t/is (instance? java.util.concurrent.RejectedExecutionException (.getCause e))))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
        (reset! rejecting? false)
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)
        (.shutdown pool)))))

(t/deftest bulkhead-last-drainer-rechecks-queue-after-empty-poll
  ;; Regression for the lost wake-up: the last drainer acquires the
  ;; only permit, polls an empty queue and pauses before releasing
  ;; it. Work enqueued in that window gets a dispatcher that cannot
  ;; acquire and exits. Once the drainer releases the permit it must
  ;; re-check the queue and dispatch that work itself, with no
  ;; further submission needed. The stages are synchronized so the
  ;; paused drainer is the finishing task's own thread, never the
  ;; still-running first dispatcher.
  (let [pool             (px/cached-executor)
        first-done       (java.util.concurrent.CountDownLatch. 1)
        second-done      (java.util.concurrent.CountDownLatch. 1)
        dispatchers-seen (atom 0)
        executor         (reify java.util.concurrent.Executor
                           (execute [_ r]
                             (.execute ^java.util.concurrent.ExecutorService pool
                                       ^Runnable (reify Runnable
                                                   (run [_]
                                                     (try (.run ^Runnable r)
                                                          (finally
                                                            (when (= "promesa.exec.bulkhead.Bulkhead"
                                                                     (.getName (class r)))
                                                              (let [n (swap! dispatchers-seen inc)]
                                                                (when (= 1 n)
                                                                  (.countDown first-done))
                                                                (when (= 2 n)
                                                                  (.countDown second-done)))))))))))
        base             (pbh/create {:permits 1 :queue 10 :type :executor :executor executor})
        blocked-once     (atom false)
        at-release       (java.util.concurrent.CountDownLatch. 1)
        continue-release (java.util.concurrent.CountDownLatch. 1)
        started-a        (java.util.concurrent.CountDownLatch. 1)
        release-a        (java.util.concurrent.CountDownLatch. 1)
        ;; drain-loop releases through the no-arg release after an
        ;; empty poll; Task/run uses release(int). Block only the
        ;; first no-arg release so the drainer pauses with the permit
        ;; still held, exactly in the lost-wake-up window.
        semaphore        (proxy [java.util.concurrent.Semaphore] [(int 1)]
                           (release
                             ([] (when (compare-and-set! blocked-once false true)
                                   (.countDown at-release)
                                   (.await continue-release 5 java.util.concurrent.TimeUnit/SECONDS))
                                 (proxy-super release))
                             ([n] (proxy-super release (int n)))))
        instance         (assoc base :semaphore semaphore)]
    (try
      (let [res-a (px/submit instance (fn []
                                       (.countDown started-a)
                                       (.await release-a)
                                       :a))]
        (t/is (.await started-a 2 java.util.concurrent.TimeUnit/SECONDS))
        ;; The dispatcher for :a exits while :a still holds the permit.
        (t/is (.await first-done 2 java.util.concurrent.TimeUnit/SECONDS))
        (.countDown release-a)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        ;; The finishing task's thread is now the drainer paused after
        ;; polling the empty queue, still holding the permit.
        (t/is (.await at-release 2 java.util.concurrent.TimeUnit/SECONDS))
        (let [res-b (px/submit instance (constantly :b))]
          (t/is (= 1 (:queue (pbh/get-stats instance))))
          ;; The dispatcher for :b ran and exited without acquiring.
          (t/is (.await second-done 2 java.util.concurrent.TimeUnit/SECONDS))
          (.countDown continue-release)
          (t/is (= :b (deref res-b 2000 ::timeout)))
          (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))))
      (finally
        (.countDown release-a)
        (.countDown continue-release)
        (.shutdown pool)))))

(t/deftest bulkhead-cancelled-queued-submit-does-not-run
  (let [instance (pbh/create {:permits 1 :queue 10 :type :executor
                              :executor (px/cached-executor)})
        started  (java.util.concurrent.CountDownLatch. 1)
        release  (java.util.concurrent.CountDownLatch. 1)
        res-a    (px/submit instance (fn []
                                       (.countDown started)
                                       (.await release)
                                       :a))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [ran   (atom false)
            res-b (px/submit instance (fn []
                                        (reset! ran true)
                                        :b))]
        (p/cancel! res-b)
        (t/is (p/cancelled? res-b))
        (.countDown release)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
        (t/is (false? @ran))
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)))))

(t/deftest bulkhead-cancelled-queued-run-does-not-run
  (let [instance (pbh/create {:permits 1 :queue 10 :type :executor
                               :executor (px/cached-executor)})
        started  (java.util.concurrent.CountDownLatch. 1)
        release  (java.util.concurrent.CountDownLatch. 1)
        res-a    (px/submit instance (fn []
                                       (.countDown started)
                                       (.await release)
                                       :a))]
    (try
      (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
      (let [ran   (atom false)
            res-b (px/run instance (fn []
                                     (reset! ran true)))]
        (p/cancel! res-b)
        (t/is (p/cancelled? res-b))
        (.countDown release)
        (t/is (= :a (deref res-a 5000 ::timeout)))
        (t/is (= {:permits 1 :queue 0} (select-keys (await-idle instance 1) [:permits :queue])))
        (t/is (false? @ran))
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)))))
