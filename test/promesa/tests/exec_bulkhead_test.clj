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

(defn waiting-fn
  ([] (waiting-fn 200))
  ([ms] #(do
           (px/sleep ms)
           (rand-int 100))))

;; (t/deftest basic-operations-submit
;;   (let [instance (pbh/create {:permits 1 :type :executor})]
;;     (let [res (px/submit instance (timing-fn))]
;;       (t/is (p/promise? res))
;;       (t/is (< @res 10000000)))))

(t/deftest operations-with-executor-bulkhead
  (let [instance (pbh/create {:permits 1 :queue 2 :type :executor})
        res1     (px/submit instance (waiting-fn 1000))
        res2     (px/submit instance (waiting-fn 200))
        res3     (px/submit instance (waiting-fn 200))
        ]
    (t/is (p/promise? res1))
    (t/is (p/promise? res2))
    (t/is (p/promise? res3))

    (t/is (p/pending? res1))
    (t/is (p/pending? res2))
    (t/is (p/rejected? res3))

    (t/is (pos? (deref res1 2000 -1)))
    (t/is (pos? (deref res2 2000 -1)))

    (let [cause (pu/try! @res3)
          cause (pu/unwrap-exception cause)
          data  (ex-data cause)]
      (t/is (= :bulkhead-error (:type data)))
      (t/is (= :capacity-limit-reached (:code data))))))

(t/deftest operations-with-semaphore-bulkhead
  (let [instance (pbh/create {:permits 1 :queue 1 :type :semaphore})
        res1     (px/with-dispatch :thread
                   (p/await (px/submit instance (waiting-fn 2000))))
        _        (px/sleep 200)
        res2     (px/with-dispatch :thread
                   (p/await (px/submit instance (waiting-fn 2000))))
        _        (px/sleep 200)
        res3     (px/with-dispatch :thread
                   (p/await (px/submit instance (-> (waiting-fn 200)
                                                    (with-meta {:name "res3"})))))
        ]

    (t/is (p/promise? res1))
    (t/is (p/promise? res2))
    (t/is (p/promise? res3))

    (t/is (p/pending? res1))
    (t/is (p/pending? res2))

    (p/await res3)

    (t/is (p/rejected? res3))
    (t/is (pos? (deref res1 2200 -1)))
    (t/is (pos? (deref res2 2200 -1)))

    (t/is (thrown? java.util.concurrent.ExecutionException (deref res3)))

    (let [cause (p/extract res3)
          cause (pu/unwrap-exception cause)
          data  (ex-data cause)]
      (t/is (= :bulkhead-error (:type data)))
      (t/is (= :capacity-limit-reached (:code data))))))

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
        (t/is (= 1 (:permits (pbh/get-stats instance))))
        ;; Plain execute has no promise to settle, but the permit must return.
        (reset! reject-next true)
        (let [ran (atom false)]
          (.execute ^java.util.concurrent.Executor instance
                    ^Runnable (reify Runnable
                                (run [_] (reset! ran true))))
          (px/sleep 300)
          (t/is (false? @ran))
          (t/is (= 1 (:permits (pbh/get-stats instance)))))
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)
        (.shutdown pool)))))

(t/deftest sync-bulkhead-invoke-timeout-interrupts-task
  (let [instance    (pbh/create {:permits 1 :queue 2 :type :semaphore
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
      (t/is (= 42 (px/invoke instance (constantly 42) 2000)))
      (finally
        (.countDown release)))))

(t/deftest sync-bulkhead-invoke-wraps-task-exception
  (let [instance (pbh/create {:permits 1 :queue 2 :type :semaphore
                              :executor (px/cached-executor)})
        cause    (try
                   (px/invoke instance (fn [] (throw (ex-info "sync-boom" {}))))
                   (catch java.util.concurrent.ExecutionException e e))]
    (t/is (instance? java.util.concurrent.ExecutionException cause))
    (t/is (= "sync-boom" (ex-message (ex-cause cause))))))

(t/deftest sync-bulkhead-invoke-propagates-dispatch-rejection
  (let [rejecting (reify java.util.concurrent.Executor
                    (execute [_ _runnable]
                      (throw (java.util.concurrent.RejectedExecutionException. "nope"))))
        instance  (pbh/create {:permits 1 :queue 2 :type :semaphore :executor rejecting})
        cause     (try
                    (px/invoke instance (constantly 42))
                    (catch java.util.concurrent.ExecutionException e e))]
    (t/is (instance? java.util.concurrent.ExecutionException cause))
    (t/is (instance? java.util.concurrent.RejectedExecutionException (ex-cause cause)))))

(t/deftest sync-bulkhead-invoke-acquire-timeout
  (let [instance  (pbh/create {:permits 1 :queue 2 :type :semaphore :timeout 100
                               :executor (px/cached-executor)})
        semaphore (:semaphore instance)]
    (.acquire ^java.util.concurrent.Semaphore semaphore)
    (try
      (let [cause (try
                    (px/invoke instance (constantly 42) 2000)
                    (catch java.util.concurrent.ExecutionException e e))
            data  (ex-data (ex-cause cause))]
        (t/is (instance? java.util.concurrent.ExecutionException cause))
        (t/is (= :bulkhead-error (:type data)))
        (t/is (= :capacity-limit-reached (:code data))))
      (finally
        (.release ^java.util.concurrent.Semaphore semaphore)))
    (t/is (= 42 (px/invoke instance (constantly 42) 2000)))))

(t/deftest bulkhead-predicate
  (t/is (true? (pbh/bulkhead? (pbh/create {:type :executor}))))
  (t/is (true? (pbh/bulkhead? (pbh/create {:type :semaphore}))))
  (t/is (false? (pbh/bulkhead? nil)))
  (t/is (false? (pbh/bulkhead? {})))
  (t/is (false? (pbh/bulkhead? (px/cached-executor)))))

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
        (px/sleep 300)
        (t/is (false? @ran))
        (t/is (= 1 (:permits (pbh/get-stats instance))))
        (t/is (= 42 (deref (px/submit instance (constantly 42)) 5000 ::timeout))))
      (finally
        (.countDown release)))))
