(ns promesa.tests.exec-test
  (:require
   [promesa.core :as p]
   [promesa.exec.bulkhead :as pbh]
   [promesa.exec :as px]
   [promesa.util :as pu]
   [clojure.test :as t]))

(t/use-fixtures
  :each
  (fn [next]
    (binding [px/*default-executor* (px/forkjoin-executor)]
      (next)
      (.shutdown px/*default-executor*))))

(def ^:dynamic *my-dyn-var* nil)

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

(t/deftest wrap-bindings-captures-frame-on-same-thread
  ;; binding-conveyor-fn semantics replace the whole thread frame, which
  ;; clobbers an enclosing `binding` pop on the same thread (standard
  ;; clojure.core behavior too). Run wrap+invoke on one dedicated thread
  ;; and capture the observed value before that pop.
  (let [result (promise)
        thread (Thread.
                (fn []
                  (let [wrapped (binding [*context* ::captured]
                                  (px/wrap-bindings (fn [] *context*)))
                        seen    (atom nil)]
                    (try
                      (binding [*context* ::other]
                        (reset! seen (wrapped)))
                      (catch IllegalStateException _))
                    (deliver result @seen))))]
    (.start thread)
    (.join thread 5000)
    (t/is (= ::captured @result))))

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
