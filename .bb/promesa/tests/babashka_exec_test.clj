(ns promesa.tests.babashka-exec-test
  (:require
   [clojure.test :as t]
   [promesa.core :as p]
   [promesa.exec :as px]))

(t/deftest submit-returns-the-task-value
  (let [result (px/submit :default (constantly :submitted))]
    (t/is (= :submitted (p/await result 5000 ::timeout)))))

(t/deftest run-completes-without-the-task-value
  (let [ran    (atom false)
        result (px/run :default #(reset! ran true))]
    (t/is (nil? (p/await result 5000 ::timeout)))
    (t/is (true? @ran))))

(t/deftest invoke-returns-the-task-value
  (t/is (= :invoked (px/invoke :default (constantly :invoked) 5000))))

(t/deftest submit-cancellation-does-not-interrupt-the-task
  (let [started (promise)
        release (promise)
        outcome (promise)
        result  (px/submit :default
                           (fn []
                             (deliver started true)
                             (try
                               (let [value (deref release 5000 ::timeout)]
                                 (deliver outcome
                                          (if (.isInterrupted (Thread/currentThread))
                                            :interrupted
                                            value)))
                               (catch InterruptedException _
                                 (deliver outcome :interrupted)))))]
    (try
      (when (t/is (true? (deref started 5000 ::timeout)))
        (t/is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"does not support interruptive cancellation"
                                (p/abort result)))
        (t/is (p/pending? result))
        (t/is (identical? result (p/cancel result)))
        (t/is (p/cancelled? result))
        (deliver release :finished)
        (t/is (= :finished (deref outcome 5000 ::timeout))))
      (finally
        (deliver release :cleanup)))))

(t/deftest abort-interrupts-a-native-future
  (let [started     (promise)
        release     (promise)
        interrupted (promise)
        result      (future
                      (deliver started true)
                      (try
                        (deref release 5000 ::timeout)
                        (catch InterruptedException _
                          (deliver interrupted true))))]
    (try
      (when (t/is (true? (deref started 5000 ::timeout)))
        (t/is (identical? result (p/abort result)))
        (t/is (p/cancelled? result))
        (t/is (true? (deref interrupted 5000 ::timeout))))
      (finally
        (deliver release :cleanup)))))
