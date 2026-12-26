;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.tests.exec-bulkhead-v2-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.bulkhead-v2 :as bh]
   [promesa.util :as pu])
  (:import
   java.lang.Thread$UncaughtExceptionHandler
   java.time.Duration
   java.util.concurrent.CancellationException
   java.util.concurrent.CompletableFuture
   java.util.concurrent.CountDownLatch
   java.util.concurrent.ExecutionException
   java.util.concurrent.Executor
   java.util.concurrent.ExecutorService
   java.util.concurrent.RejectedExecutionException
   java.util.concurrent.ThreadFactory
   java.util.concurrent.ThreadPoolExecutor
   java.util.concurrent.ThreadPoolExecutor$CallerRunsPolicy
   java.util.concurrent.ThreadPoolExecutor$DiscardOldestPolicy
   java.util.concurrent.ThreadPoolExecutor$DiscardPolicy
   java.util.concurrent.TimeUnit
   java.util.concurrent.TimeoutException
   java.util.function.Function))

(defn- result
  [^CompletableFuture p]
  (.get p 5 TimeUnit/SECONDS))

(def ^:dynamic *value* nil)

(defn- with-controller-factory
  [init-thread f]
  (let [factory px/thread-factory]
    (with-redefs [px/thread-factory
                  (fn [& {:keys [virtual] :as opts}]
                    (let [^ThreadFactory inner (apply factory (mapcat identity opts))]
                      (if virtual
                        (reify ThreadFactory
                          (newThread [_ task]
                            (doto (.newThread inner task)
                              (init-thread))))
                        inner)))]
      (f))))

(deftest dispatcher-results
  (with-open [dispatcher (bh/create)]
    (is (not (instance? Executor dispatcher)))
    (is (= :bound (binding [*value* :bound]
                    (result (px/submit dispatcher (fn [] *value*))))))
    (is (nil? (result (px/run dispatcher (constantly :ignored)))))
    (is (= :ok (px/invoke dispatcher (constantly :ok))))
    (is (= :ok (px/invoke dispatcher (constantly :ok) (Duration/ofSeconds 5))))
    (is (thrown-with-msg? ExecutionException #"body failed"
                          (result (px/submit dispatcher
                                             #(throw (IllegalStateException. "body failed"))))))
    (let [task (px/submit dispatcher #(throw (CancellationException. "from body")))]
      (is (thrown-with-msg? ExecutionException #"from body" (result task)))
      (is (not (p/cancelled? task))))
    (let [stage (CompletableFuture.)]
      (is (identical? stage (result (px/submit dispatcher (constantly stage)))))
      (is (= :next (result (px/submit dispatcher (constantly :next))))))))

(deftest options-are-validated
  (is (thrown? IllegalArgumentException (bh/create :parallelism 0)))
  (is (thrown? IllegalArgumentException (bh/create :queue -1)))
  (is (thrown? IllegalArgumentException (bh/create :unknown true)))
  (with-open [dispatcher (bh/create :executor :default)]
    (is (thrown-with-msg? IllegalArgumentException #"java.util.concurrent.Executor"
                          (bh/create :executor dispatcher)))))

(deftest executor-policies-that-can-discard-are-rejected
  (let [^ThreadPoolExecutor worker
        (px/fixed-executor :parallelism 1)]
    (try
      (doseq [handler [(ThreadPoolExecutor$DiscardPolicy.)
                       (ThreadPoolExecutor$DiscardOldestPolicy.)
                       (ThreadPoolExecutor$CallerRunsPolicy.)]]
        (.setRejectedExecutionHandler worker handler)
        (is (thrown-with-msg? IllegalArgumentException #"discard"
                              (bh/create :executor worker))))
      (finally (.shutdown worker)))))

(deftest shared-executor-has-independent-limits-and-lifecycle
  (let [^ExecutorService workers
        (px/fixed-executor :parallelism 2
                           :factory (px/thread-factory :prefix "shared-workers/"))

        started
        (promise)

        finish
        (promise)]
    (try
      (with-open [a (bh/create :executor workers :parallelism 1)
                  b (bh/create :executor workers :parallelism 1)]
        (let [active
              (px/run a #(do (deliver started true) @finish))]
          (is (= true (deref started 5000 ::timeout)))
          (is (thrown-with-msg? ExecutionException #"capacity"
                                (result (px/submit a (constantly :extra)))))
          (is (re-find #"^shared-workers/" (result (px/submit b #(.getName (Thread/currentThread))))))
          (bh/shutdown a)
          (deliver finish true)
          (result active)
          (is (not (.isShutdown workers)))
          (is (= :ok (result (px/submit b (constantly :ok)))))))
      (finally
        (deliver finish :cleanup)
        (.shutdown workers)))))

(deftest bounded-admission-and-orderly-shutdown
  (let [started (promise)
        finish  (promise)
        queued  (promise)]
    (with-open [dispatcher (bh/create :parallelism 1 :queue 1)]
      (try
        (let [first-task (px/submit dispatcher #(do (deliver started true) @finish))]
          (is (= true (deref started 5000 ::timeout)))
          (let [next-task (px/run dispatcher #(deliver queued true))]
            (testing "one active task and one waiter fill this dispatcher"
              (is (not (realized? queued)))
              (is (thrown-with-msg? ExecutionException #"capacity"
                                    (result (px/run dispatcher #(throw (AssertionError.))))))
              (is (thrown? RejectedExecutionException
                           (px/invoke dispatcher #(throw (AssertionError.)) 5000))))
            (bh/shutdown dispatcher)
            (is (thrown-with-msg? ExecutionException #"closed"
                                  (result (px/run dispatcher #(throw (AssertionError.))))))
            (deliver finish :first)
            (is (= :first (result first-task)))
            (is (nil? (result next-task)))
            (is (= true (deref queued 5000 ::timeout)))))
        (finally (deliver finish :cleanup))))))

(deftest cancellation-before-execution
  (let [started    (promise)
        finish     (promise)
        calls      (atom [])
        controller (atom nil)]
    (with-open [dispatcher (with-controller-factory #(reset! controller %)
                             #(bh/create :parallelism 1 :queue 1))]
      (try
        (let [active (px/run dispatcher #(do (deliver started true) @finish))]
          (is (= true (deref started 5000 ::timeout)))
          (let [queued (px/run dispatcher #(swap! calls conj :cancelled))
                ^Thread thread @controller]
            (is (p/cancel queued))
            (is (p/cancelled? queued))
            (.join thread 5000)
            (is (not (.isAlive thread))))
          ;; The replacement was admitted even though the active task
          ;; has not finished: a capacity rejection would fail this check.
          (is (thrown? TimeoutException
                       (px/invoke dispatcher #(swap! calls conj :timed-out) 0)))
          (deliver finish true)
          (result active)
          (is (= [:next] (result (px/submit dispatcher #(swap! calls conj :next))))))
        (finally (deliver finish :cleanup))))))

(deftest running-cancellation-does-not-return-permits-early
  (doseq [[stop interrupt?] [[p/cancel false] [p/abort true]]]
    (let [started     (promise)
          interrupted (promise)
          outcome     (promise)
          finish      (CountDownLatch. 1)]
      (with-open [dispatcher (bh/create :queue 0)]
        (try
          (let [active (px/run dispatcher
                               (fn []
                                 (deliver started true)
                                 (deliver outcome
                                          (try
                                            (if (.await finish 5 TimeUnit/SECONDS)
                                              (if (.isInterrupted (Thread/currentThread))
                                                :interrupted
                                                :finished)
                                              ::timeout)
                                            (catch InterruptedException _
                                              (deliver interrupted true)
                                              (.await finish 5 TimeUnit/SECONDS)
                                              :interrupted)))))]
            (is (= true (deref started 5000 ::timeout)))
            (is (identical? active (stop active)))
            (is (p/cancelled? active))
            (when interrupt?
              (is (= true (deref interrupted 5000 ::timeout))))
            (is (thrown-with-msg? ExecutionException #"capacity"
                                  (result (px/run dispatcher #(throw (AssertionError.))))))
            (.countDown finish)
            (is (= (if interrupt? :interrupted :finished)
                   (deref outcome 5000 ::timeout))))
          (finally (.countDown finish)))))))

(deftest interrupting-invoke-cancels-the-worker
  (let [running (promise)
        stopped (promise)
        status  (promise)
        finish  (CountDownLatch. 1)]
    (with-open [dispatcher (bh/create)]
      (let [waiter (doto (Thread.
                          (fn []
                            (try
                              (px/invoke dispatcher
                                         (fn []
                                           (deliver running true)
                                           (try
                                             (.await finish)
                                             (catch InterruptedException _
                                               (deliver stopped true)))))
                              (catch InterruptedException _
                                (deliver status (.isInterrupted (Thread/currentThread)))))))
                     (.setDaemon true))]
        (try
          (.start waiter)
          (is (= true (deref running 5000 ::timeout)))
          (.interrupt waiter)
          (is (= true (deref status 5000 ::timeout)))
          (is (= true (deref stopped 5000 ::timeout)))
          (finally (.countDown finish)))))))

(deftest completion-callback-can-use-the-freed-slot
  (let [finish (promise)]
    (with-open [dispatcher (bh/create :queue 0)]
      (try
        (let [^CompletableFuture first-task (px/submit dispatcher #(deref finish))
              next-task (.thenApply first-task
                                    (reify Function
                                      (apply [_ _]
                                        (px/invoke dispatcher (constantly :next) 5000))))]
          (deliver finish :first)
          (is (= :next (result next-task))))
        (finally (deliver finish :cleanup))))))

(deftest controller-and-worker-are-separate
  (let [controller (promise)]
    (with-open [dispatcher (with-controller-factory #(deliver controller %) bh/create)]
      (let [worker (result (px/submit dispatcher #(Thread/currentThread)))
            thread (deref controller 5000 ::timeout)]
        (is (instance? Thread thread))
        (is (not (identical? thread worker)))
        (when (pu/has-method? Thread "isVirtual")
          (is (= px/virtual-threads-available?
                 (clojure.lang.Reflector/invokeInstanceMethod
                  thread "isVirtual" (object-array 0)))))))))

(deftest inline-executor-runs-on-the-control-thread
  (let [controller
        (promise)]
    (with-open [dispatcher (with-controller-factory #(deliver controller %)
                             #(bh/create :executor :current-thread))]
      (let [worker
            (result (px/submit dispatcher #(Thread/currentThread)))]
        (is (identical? (deref controller 5000 ::timeout) worker))
        (is (not (identical? (Thread/currentThread) worker)))))))

(deftest rejected-dispatch-settles-admitted-work
  (let [started (promise)
        finish  (promise)
        ^ExecutorService worker (px/fixed-executor :parallelism 1)]
    (try
      (with-open [dispatcher (bh/create :executor worker :queue 1)]
        (let [active (px/run dispatcher #(do (deliver started true) @finish))]
          (is (= true (deref started 5000 ::timeout)))
          (let [pending (px/submit dispatcher #(throw (AssertionError. "must not run")))]
            (is (not (.isDone ^CompletableFuture pending)))
            (.shutdown worker)
            (deliver finish true)
            (result active)
            (dotimes [i 3]
              (let [task  (if (zero? i) pending (px/submit dispatcher (constantly :unused)))
                    cause (try (result task)
                               (catch ExecutionException error (.getCause error)))]
                (is (instance? RejectedExecutionException cause))
                (is (not= "bulkhead-v2 capacity exhausted" (ex-message cause))))))))
      (finally
        (deliver finish :cleanup)
        (.shutdown worker)))))

(deftest exec-reports-failure-through-the-controller
  (let [failure (promise)
        cause   (IllegalStateException. "body failed")
        handler (reify Thread$UncaughtExceptionHandler
                  (uncaughtException [_ _ error]
                    (deliver failure error)))]
    (with-open [dispatcher (with-controller-factory
                             #(.setUncaughtExceptionHandler ^Thread % handler)
                             bh/create)]
      (is (nil? (px/exec dispatcher #(throw cause))))
      (is (identical? cause (deref failure 5000 ::timeout)))
      (is (= :next (result (px/submit dispatcher (constantly :next))))))))
