(ns promesa.tests.core-test
  (:require
   [clojure.test :as t]
   [promesa.tests.util :refer [promise-ok promise-ko normalize-to-value]]
   [promesa.core :as p :include-macros true]
   [promesa.protocols :as pt]
   [promesa.impl :as impl]
   [promesa.util :as pu]
   [promesa.exec :as px]
   #?(:cljs [promesa.tests.exec-error-fixture :as exec-error-fixture]))
  #?(:cljs
     (:import goog.Promise)))

;; --- Core Interface Tests

(t/deftest abort-rejects-an-unsupported-resource-without-cancelling-it
  (let [result (p/deferred)]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #?(:clj #"does not support interruptive cancellation"
                               :cljs #"No protocol method.*IAbortable")
                            (p/abort result)))
    (t/is (p/pending? result))))

(t/deftest abort-without-a-protocol-implementation
  (t/is (thrown-with-msg? #?(:clj IllegalArgumentException :cljs js/Error)
                          #"IAbortable"
                          (p/abort :unsupported))))

(t/deftest predicates
  (t/is (string? (pr-str (p/promise nil))))
  (t/is (false? (p/promise? {})))
  (t/is (false? (p/promise? nil)))
  (t/is (p/promise? (pt/-promise nil)))
  (t/is (false? (p/promise? #?(:cljs #js {} :clj (Object.)))))
  (t/is (false? (p/promise? [])))
  (t/is (false? (p/promise? #{})))
  (t/is (true? (p/promise? (p/promise nil))))
  (t/is (true? (p/promise? (p/promise 1)))))

(t/deftest inspect
  (let [p (p/promise :foo)]
    (t/is (p/promise? p))
    (t/is (= :foo @p)))

  (let [d (p/deferred)]
    (t/is (p/promise? d))
    (t/is (p/deferred? d))
    (t/is (p/pending? d))
    (t/is (nil? #?(:clj (deref d 200 nil)
                   :cljs (deref d)))))

  (let [d (p/deferred)]
    (t/is (= :no-val (p/extract d :no-val)))
    (p/resolve! d :foo)
    (t/is (not (p/pending? d)))
    (t/is (p/done? d))
    (t/is (= :foo (deref d)))
    (t/is (= :foo (p/extract d))))
  )

(t/deftest rejected-and-catch
  (let [p1 (-> (p/promise (ex-info "foo" {}))
               (p/catch ex-message))]
    #?(:clj
       (t/is (= "foo" @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= "foo" v))
                         (done)))))))

#?(:cljs
   (t/deftest catch-and-finally-1
     (t/async done
       (let [p1 (p/deferred)
             p3 (p/finally p1 (fn [a b]
                                (t/is (= b "boom"))
                                ))
             p2 (p/catch p1 (fn [v]
                              (t/is (= v "boom"))
                              v))
             ]

         (p/finally p2
                    (fn [v c]
                      (t/is (nil? c))
                      (t/is (= v "boom"))))

         (->> (p/wait-all p2 p1)
              (p/fnly done))

         (p/reject! p1 "boom")))))

#?(:cljs
   (t/deftest catch-and-finally-2
     (t/async done
       (let [p1 (p/deferred)
             p2 (p/catch p1 (fn [e]
                              (let [msg (str "wrap (" (ex-message e) ")")]
                                (throw (ex-info msg {})))))
             p3 (p/catch p2 (fn [e]
                              (let [msg (str "wrap (" (ex-message e) ")")]
                                (p/rejected (ex-info msg {})))))
             ]

         (p/finally p3 (fn [v c]
                         (t/is (= (ex-message c) "wrap (wrap (boom))"))
                         (done)))

         (p/reject! p1 (ex-info "boom" {}))))))

#?(:cljs
   (t/deftest independent-chains-from-nil-do-not-share-outcome
     ;; (p/resolved nil) returns a shared instance, so both chains are
     ;; queued on the same promise; the exception of the first chain
     ;; should not leak into the second one.
     (t/async done
       (let [a  (p/then (p/resolved nil) (fn [_] (throw (ex-info "A" {}))))
             b  (p/then (p/resolved nil) (fn [_] "b-ok"))
             a' (.catch ^js a (fn [_] nil))]
         (->> (p/wait-all a' b)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? a))
                        (t/is (= "A" (ex-message (p/extract a))))
                        (t/is (p/resolved? b))
                        (t/is (= "b-ok" (p/extract b)))
                        (done))))))))

#?(:cljs
   (t/deftest throw-in-then-recover-in-catch-and-continue
     (t/async done
       (let [c (-> ^js (p/resolved nil)
                   (.then (fn [_] (throw (ex-info "C" {}))))
                   (.catch (fn [e] (str "recovered:" (ex-message e))))
                   (.then (fn [v] (str v ":continued"))))
             d (p/then (p/resolved nil) (fn [_] "d-ok"))]
         (->> (p/wait-all c d)
              (p/fnly (fn [_ _]
                        (t/is (p/resolved? c))
                        (t/is (= "recovered:C:continued" (p/extract c)))
                        (t/is (p/resolved? d))
                        (t/is (= "d-ok" (p/extract d)))
                        (done))))))))

(t/deftest rejected-and-wrap-on-catch
  (let [p1 (p/rejected (ex-info "foobar" {}))
        p2 (p/catch p1 (fn [cause]
                         (p/resolved (ex-message cause))))
        p3 (p/then p2 (fn [message]
                        (str message "111")))
        p4 (p/then p3 (fn [message]
                        (str "111" message)))]

    #?(:clj
       (do
         (t/is (= "foobar" @p2))
         (t/is (= "foobar111" @p3))
         (t/is (= "111foobar111" @p4)))

       :cljs
       (t/async done
         (->> (p/all [p2 p3 p4])
              (p/fnly (fn [[v2 v3 v4] c]
                        (t/is (nil? c))
                        (t/is (= "foobar" v2))
                        (t/is (= "foobar111" v3))
                        (t/is (= "111foobar111" v4))
                        (done))))))))


(t/deftest throw-on-then
  (let [p1 (-> (p/promise 111)
               (p/then #(throw (ex-info "foo" {:v %})))
               (p/catch ex-message))]

    #?(:clj
       (t/is (= "foo" @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= "foo" v))
                         (done)))))))

(t/deftest throw-on-fmap-and-catch-with-merr
  (let [p1 (->> (p/promise 1)
                (p/fmap #(throw (ex-info "foo" {:v %})))
                (p/merr (fn [cause]
                          (p/resolved (ex-message cause)))))]
    #?(:clj
       (t/is (= "foo" @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= "foo" v))
                         (done)))))))

(t/deftest throw-on-fmap-and-catch-with-merr-2
  (let [p1 (->> (p/promise 1)
                (p/fmap #(throw (ex-info "foo" {:v %})))
                (p/merr (fn [cause]
                          (ex-message cause))))]
    #?(:clj
       (let [v1 (p/await p1)]
         (t/is (instance? Throwable v1)))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (instance? js/TypeError c))
                         (t/is (= "expected thenable" (ex-message c)))
                         (t/is (nil? v))
                         (done)))
         ;; Do not return the rejected promise from the test fn: the
         ;; runner adopts returned promises, and this intentional
         ;; rejection would surface as an unhandled rejection and crash
         ;; the whole-suite run (it passes in isolation only by timing).
         nil))))


(t/deftest promise-multiple-wrapping-and-mcat
  (let [p1 (->> (p/promise 1)
                (p/fmap (fn [v] (p/resolved (p/resolved (p/resolved (inc v))))))
                (p/mcat identity)
                (p/mcat identity)
                (p/mcat identity))]

    #?(:clj
       (t/is (= 2 @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 2 v))
                         (done)))))))

(t/deftest hmap-with-wraped-value
  (let [p1 (->> (p/promise 1)
                (p/hmap (fn [v c] (p/resolved (+ 1 v))))
                (p/mcat identity))]

    #?(:clj
       (t/is (= 2 @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 2 v))
                         (done)))))))


(t/deftest hmap-with-wrapped-exception
  (let [p1 (->> (p/promise 1)
                (p/hmap (fn [v c]
                          (p/rejected (ex-info "foobar" {}))))
                (p/mcat identity)
                (p/merr (fn [cause]
                          (p/resolved (ex-message cause)))))]

    #?(:clj
       (t/is (= "foobar" @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= "foobar" v))
                         (done)))))))

(t/deftest with-dispatch-with-plain-value
  (let [p1 (px/with-dispatch :default
             (+ 1 1))]

    #?(:clj
       (t/is (= 2 @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 2 v))
                         (done)))))))


(t/deftest with-dispatch-with-wrapped-value
  (let [p1 (px/with-dispatch :default
             (p/resolved (+ 1 1)))]
    #?(:clj
       (t/is (= 2 @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 2 v))
                         (done)))))))


(t/deftest with-dispatch-with-throw
  (let [p1 (-> (px/with-dispatch :default
                 (throw (ex-info "foobar" {})))
               (p/catch ex-message))]
    #?(:clj
       (t/is (= "foobar" @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= "foobar" v))
                         (done)))))))


(t/deftest deferred
  (let [p1 (p/deferred)]
    #?(:cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= v 1))
                         (done)))
         (p/resolve! p1 1))

       :clj
       (do
         (px/schedule! 200 #(p/resolve! p1 1))
         (t/is (= 1 (deref p1 1000 nil)))))))

(t/deftest promise-from-nil-value
  (let [p1 (p/promise nil)]
    #?(:clj
       (t/is (= nil @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (nil? v))
                         (done)))))))


(t/deftest promise-from-factory-resolve
  (let [p1 (p/create (fn [resolve _] (resolve 1)))]
    #?(:clj
       (t/is (= 1 @p1))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 1 v))
                         (done)))))))


(t/deftest promise-from-factory-reject
  (let [p1 (p/create (fn [_ reject] (reject (ex-info "foobar" {}))))]
    #?(:clj
       (let [v1 (p/await p1)]
         (t/is (p/rejected? p1))
         (t/is (pu/execution-exception? v1))
         (t/is (= "clojure.lang.ExceptionInfo: foobar {}" (ex-message v1)))
         (t/is (= "foobar" (ex-message (ex-cause v1)))))
       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? v))
                         (t/is (instance? cljs.core.ExceptionInfo c))
                         (t/is (instance? js/Error c))
                         (t/is (p/rejected? p1))
                         (t/is (= "foobar" (ex-message c)))
                         (done)))
         nil))))

(t/deftest promise-from-async-factory
  (let [p1 (p/create (fn [resolve _]
                       (px/schedule! 100 #(resolve 1))))]
    #?(:clj
       (do
         (t/is (p/pending? p1))
         (t/is (= 1 @p1)))
       :cljs
       (t/async done
         (t/is (p/pending? p1))
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 1 v))
                         (done)))))))


(t/deftest promise-from-promise
  (let [p1 (p/promise 1)
        p2 (p/promise p1)]
    (t/is (identical? p1 p2))))

(t/deftest promise-wrapping
  (let [p1 (p/promise 1)
        p2 (p/resolved p1)]
    (t/is (not (identical? p1 p2)))
    (t/is (identical? p1 @p2))))

(t/deftest compose-with-all-two-promises-1
  (let [p1 (-> (p/all [(promise-ok 100 "ok1")
                       (promise-ok 110 "ok2")])
               (normalize-to-value))]
    #?(:cljs
       (t/async done
         (->> (p/then p1
                      (fn [r]
                        (t/is (= ["ok1" "ok2"] r))))
              (p/fnly done)))
       :clj
       (t/is (= ["ok1" "ok2"] @p1)))))

(t/deftest compose-with-all-two-promises-2
  (let [p1 (-> (p/all [(promise-ok 100 :ok)
                       (promise-ko 100 :fail)])
               (normalize-to-value))]

    #?(:cljs
       (t/async done
         (->> (p/then p1
                      (fn [r]
                        (t/is (= :fail r))))
              (p/fnly done)))
       :clj
       (t/is (= :fail @p1)))))

(t/deftest compose-with-race-1
  (let [p1 (-> (p/race [(promise-ok 100 :ok)
                        (promise-ko 120 :fail)])
               (normalize-to-value))]

    #?(:clj (t/is (= :ok @p1))
       :cljs
       (t/async done
         (->> p1
              (p/fmap (fn [r]
                        (t/is (= r :ok))))
              (p/fnly done))))))

(t/deftest compose-with-race-2
  (let [p1 (-> (p/race [(promise-ok 200 :ok)
                        (promise-ko 190 :fail)])
               (normalize-to-value))]
    #?(:clj
       (t/is (= :fail @p1))
       :cljs

       (t/async done
         (->> p1
              (p/fmap (fn [r]
                        (t/is (= r :fail))))
              (p/fnly done))))))

(t/deftest all-with-error-element
  (let [p1 (p/all [(p/resolved 1) (ex-info "x" {})])]
    #?(:clj
       (let [v1 (p/await p1)]
         (t/is (p/rejected? p1))
         (t/is (pu/execution-exception? v1))
         (t/is (= "x" (ex-message (ex-cause v1)))))
       :cljs
       (t/async done
         (p/finally p1 (fn [_ c]
                         (t/is (p/rejected? p1))
                         (t/is (= "x" (ex-message c)))
                         (done)))
         nil))))

(t/deftest all-waits-for-all-before-rejecting
  (let [d1  (p/deferred)
        d2  (p/deferred)
        agg (p/all [d1 d2])]
    (p/reject! d2 (ex-info "second" {}))
    #?(:clj
       (do
         (t/is (= ::pending (p/await agg 100 ::pending)))
         (p/resolve! d1 :one)
         (let [v (p/await agg 2000 ::timeout)]
           (t/is (p/rejected? agg))
           (t/is (= "second" (ex-message (ex-cause v))))))
       :cljs
       (t/async done
         (->> (p/delay 50)
              (p/fnly (fn [_ _]
                        (t/is (p/pending? agg))
                        (p/resolve! d1 :one)
                        (->> (p/delay 10)
                             (p/fnly (fn [_ _]
                                       (t/is (p/rejected? agg))
                                       (t/is (= "second"
                                                (ex-message (p/extract agg))))
                                       (done)))))))
         nil))))

(t/deftest all-rejection-cause-is-first-in-array
  (let [d1  (p/deferred)
        d2  (p/deferred)
        agg (p/all [d1 d2])]
    (p/reject! d2 (ex-info "second-chrono" {}))
    (p/reject! d1 (ex-info "first-array" {}))
    #?(:clj
       (let [v (p/await agg 2000 ::timeout)]
         (t/is (p/rejected? agg))
         (t/is (= "first-array" (ex-message (ex-cause v)))))
       :cljs
       (t/async done
         (->> (p/delay 20)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? agg))
                        (t/is (= "first-array"
                                 (ex-message (p/extract agg))))
                        (done))))
         nil))))

(t/deftest all-fail-fast-rejects-early
  (let [d1     (p/deferred)
        d2     (p/deferred)
        agg    (p/all [d1 d2] :fail-fast true :fail-in-order false)
        agg-ok (p/all [(p/resolved 2) (p/resolved 1)] :fail-fast true)]
    (p/reject! d2 (ex-info "second" {}))
    #?(:clj
       (let [v (p/await agg 2000 ::timeout)]
         (t/is (p/rejected? agg))
         (t/is (= "second" (ex-message (ex-cause v))))
         (t/is (p/pending? d1))
         (p/resolve! d1 :one)
         (t/is (= :one (p/await d1 2000 ::timeout)))
         (t/is (= [2 1] (p/await agg-ok 2000 ::timeout))))
       :cljs
       (t/async done
         (->> (p/delay 20)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? agg))
                        (t/is (= "second"
                                 (ex-message (p/extract agg))))
                        (t/is (p/pending? d1))
                        (p/resolve! d1 :one)
                        (->> (p/delay 10)
                             (p/fnly (fn [_ _]
                                       (t/is (p/resolved? d1))
                                       (t/is (= :one (p/extract d1)))
                                       (t/is (= [2 1] (p/extract agg-ok)))
                                       (done)))))))
         nil))))

(t/deftest all-empty-resolves-empty
  (let [aggregates [(p/all [])
                    (p/all [] :fail-fast true)
                    (p/all [] :fail-in-order true)]]
    #?(:clj
       (doseq [agg aggregates]
         (t/is (= [] (p/await agg 2000 ::timeout))))
       :cljs
       (t/async done
         (js/setTimeout
          (fn []
            (doseq [agg aggregates]
              (t/is (p/resolved? agg))
              (t/is (= [] (p/extract agg))))
            (done))
          0)
         nil))))

(t/deftest all-rejects-conflicting-options-before-reading-inputs
  (let [read-inputs (atom 0)
        converted   (atom 0)
        factory     (reify pt/IPromiseFactory
                      (-promise [_]
                        (swap! converted inc)
                        (p/resolved :value)))
        inputs      (lazy-seq
                     (swap! read-inputs inc)
                     (list factory))]
    (doseq [promises [[] inputs [factory]]]
      (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                              #":fail-fast.*:fail-in-order"
                              (p/all promises :fail-fast true :fail-in-order true))))
    (t/is (zero? @read-inputs))
    (t/is (zero? @converted))))

(t/deftest all-fail-in-order-rejects-before-pending-suffix
  (let [a     (p/deferred)
        b     (p/deferred)
        cause (ex-info "first" {})
        agg   (p/all [a b] :fail-in-order true :fail-fast false)
        check (fn []
                (t/is (p/rejected? agg))
                (t/is (identical? cause (p/extract agg)))
                (t/is (p/pending? b))
                (t/is (not (p/cancelled? b)))
                (p/resolve b :still-running)
                (t/is (= :still-running (p/extract b))))]
    #?(:cljs (p/handle agg (fn [_ _] nil)))
    (p/reject a cause)
    #?(:clj (check)
       :cljs
       (t/async done
         (js/setTimeout (fn [] (check) (done)) 0)
         nil))))

(t/deftest all-fail-in-order-prefers-the-first-rejection-in-input-order
  (let [cases (mapv (fn [reject-a?]
                      (let [a       (p/deferred)
                            b       (p/deferred)
                            c       (p/deferred)
                            cause-a (ex-info "A" {})
                            cause-b (ex-info "B" {})
                            agg     (p/all [a b c] :fail-in-order true)]
                        #?(:cljs (p/handle agg (fn [_ _] nil)))
                        (p/reject b cause-b)
                        {:a a :c c :agg agg
                         :rejection (when reject-a? cause-a)
                         :expected (if reject-a? cause-a cause-b)}))
                    [true false])
        finish-a (fn []
                   (doseq [{:keys [a agg rejection]} cases]
                     (t/is (p/pending? agg))
                     (if rejection
                       (p/reject a rejection)
                       (p/resolve a :ok))))
        check    (fn []
                   (doseq [{:keys [c agg expected]} cases]
                     (t/is (p/rejected? agg))
                     (t/is (identical? expected (p/extract agg)))
                     (t/is (p/pending? c))))]
    #?(:clj (do (finish-a) (check))
       :cljs
       (t/async done
         (js/setTimeout
          (fn []
            (finish-a)
            (js/setTimeout (fn [] (check) (done)) 0))
          0)
         nil))))

(t/deftest all-fail-in-order-preserves-success-values-in-input-order
  (let [a      (p/deferred)
        b      (p/deferred)
        c      (p/deferred)
        nested (p/deferred)
        agg    (p/all [a b c] :fail-in-order true)
        check  (fn []
                 (t/is (p/resolved? agg))
                 (t/is (= [nil false nested] (p/extract agg)))
                 (t/is (vector? (p/extract agg)))
                 (t/is (p/pending? nested)))]
    (p/resolve c nested)
    (p/resolve b false)
    (p/resolve a nil)
    #?(:clj (check)
       :cljs
       (t/async done
         (js/setTimeout (fn [] (check) (done)) 0)
         nil))))

#?(:clj
   (t/deftest all-fail-in-order-with-adjacent-inputs-on-distinct-threads
     (let [a        (p/deferred)
           b        (p/deferred)
           cause-a  (ex-info "A" {})
           cause-b  (ex-info "B" {})
           agg      (p/all [a b] :fail-in-order true)
           ready    (promise)
           release  (promise)
           worker-a (future
                      (deliver ready true)
                      (when (= :go (deref release 2000 ::timeout))
                        (p/reject a cause-a)
                        (Thread/currentThread)))]
       (let [thread-b
             (try
               (t/is (true? (deref ready 2000 ::timeout)))
               (let [worker-b (future
                                (p/reject b cause-b)
                                (Thread/currentThread))]
                 (deref worker-b 2000 ::timeout))
               (finally
                 (t/is (p/pending? agg))
                 (deliver release :go)))
             thread-a
             (deref worker-a 2000 ::timeout)]
         (t/is (instance? Thread thread-a))
         (t/is (instance? Thread thread-b))
         (t/is (not (identical? thread-a thread-b)))
         (t/is (identical? cause-a (ex-cause (p/await agg 2000 ::timeout))))))))

#?(:cljs
   (t/deftest all-fail-in-order-preserves-falsy-rejections
     (t/async done
       (let [cases (mapv (fn [cause]
                           (let [agg (p/all [(p/resolved :ok)
                                             (p/rejected cause)
                                             (p/deferred)]
                                            :fail-in-order true)]
                             (p/handle agg (fn [_ _] nil))
                             [cause agg]))
                         [nil false])]
         (js/setTimeout
          (fn []
            (doseq [[cause agg] cases]
              (t/is (p/rejected? agg))
              (t/is (identical? cause (p/extract agg))))
            (done))
          0)
         nil))))

#?(:cljs
   (t/deftest all-fail-in-order-observes-inputs-before-and-after-aggregate-rejection
     (t/async done
       (let [reports   (atom [])
             previous  (pu/set-unhandled-rejection-handler!
                        (fn [cause _] (swap! reports conj cause)))
             a         (p/deferred)
             b         (p/deferred)
             c         (p/deferred)
             cause     (ex-info "B" {})
             agg       (p/all [a b c] :fail-in-order true)
             early     (p/rejected (ex-info "early" {}))
             later     (p/deferred)
             early-agg (p/all [early later] :fail-in-order true)]
         (p/handle agg (fn [_ _] nil))
         (p/handle early-agg (fn [_ _] nil))
         (p/reject b cause)
         (-> (p/let [_ (p/delay 0)
                     _ (do (t/is (empty? @reports))
                           (t/is (p/pending? agg))
                           (t/is (p/rejected? early-agg))
                           (p/resolve a :ok)
                           (p/delay 0))
                     _ (do (t/is (p/rejected? agg))
                           (t/is (identical? cause (p/extract agg)))
                           (p/reject c (ex-info "C" {}))
                           (p/reject later (ex-info "late" {}))
                           (p/delay 0))]
               (t/is (empty? @reports)))
             (p/handle (fn [_ error]
                         (pu/set-unhandled-rejection-handler! previous)
                         (t/is (nil? error))
                         (done))))
         nil))))

#?(:cljs
   (t/deftest all-assimilates-foreign-thenables
     (t/async done
       (let [cause            (js/Error. "foreign")
             resolve-thenable #js {:then (fn [resolve _]
                                           (js/queueMicrotask #(resolve :value)))}
             reject-thenable  #js {:then (fn [_ reject]
                                           (js/queueMicrotask #(reject cause)))}
             wrapped          (p/resolved resolve-thenable)
             factory          (reify pt/IPromiseFactory
                                (-promise [_] (p/resolved :factory)))
             _                (aset factory "then" (fn [resolve _] (resolve :wrong)))
             native           (js/Promise.resolve :native)
             modes            [[:fail-fast false] [:fail-fast true] [:fail-in-order true]]
             success          (mapv #(apply p/all [resolve-thenable wrapped factory native] %) modes)
             failed           (mapv #(apply p/all [reject-thenable] %) modes)]
         (doseq [p failed]
           (p/handle p (fn [_ _] nil)))
         (t/is (every? p/pending? success))
         (js/setTimeout
          (fn []
            (doseq [p success]
              (t/is (= :value (first (p/extract p))))
              (t/is (identical? resolve-thenable (second (p/extract p))))
              (t/is (= :factory (nth (p/extract p) 2)))
              (t/is (= :native (nth (p/extract p) 3))))
            (doseq [p failed]
              (t/is (p/rejected? p))
              (t/is (identical? cause (p/extract p))))
            (done))
          0)
         nil))))

(t/deftest all-with-both-options-false-waits-for-all
  (let [d1  (p/deferred)
        d2  (p/deferred)
        agg (p/all [d1 d2] :fail-fast false :fail-in-order false)]
    (p/reject! d2 (ex-info "second" {}))
    #?(:clj
       (do
         (t/is (= ::pending (p/await agg 100 ::pending)))
         (p/resolve! d1 :one)
         (let [v (p/await agg 2000 ::timeout)]
           (t/is (p/rejected? agg))
           (t/is (= "second" (ex-message (ex-cause v))))))
       :cljs
       (t/async done
         (->> (p/delay 50)
              (p/fnly (fn [_ _]
                        (t/is (p/pending? agg))
                        (p/resolve! d1 :one)
                        (->> (p/delay 10)
                             (p/fnly (fn [_ _]
                                       (t/is (p/rejected? agg))
                                       (t/is (= "second"
                                                (ex-message (p/extract agg))))
                                       (done)))))))
         nil))))

(t/deftest compose-with-any
  (let [p1 (p/any [(promise-ko 100 :fail1)
                   (promise-ko 200 :fail2)
                   (promise-ok 150 :ok)])]
    #?(:cljs
       (t/async done
         (p/then p1 (fn [v]
                      (t/is (= v :ok))
                      (done))))
       :clj
       (t/is (= @p1 :ok)))))

#?(:cljs
   (t/deftest compose-with-any-falsy-rejections
     (t/async done
       (let [p1 (p/any [(p/rejected nil) (p/resolved :good)])
             p2 (p/any [(p/rejected false) (p/resolved :good2)])]
         (->> (p/wait-all p1 p2)
              (p/fnly (fn [_ _]
                        (t/is (p/resolved? p1))
                        (t/is (= :good (p/extract p1)))
                        (t/is (p/resolved? p2))
                        (t/is (= :good2 (p/extract p2)))
                        (done))))
         nil))))

(t/deftest serial-execution-with-run
  (let [state (atom [])
        f     (fn [i]
                (p/then (p/delay 1)
                        (fn [_]
                          (swap! state conj i)
                          nil)))
        p1    (p/run! f [1 2 3 4 5 6])]
    #?(:clj
       (do
         @p1
         (t/is (= [1 2 3 4 5 6] @state)))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? v))
                         (t/is (nil? c))
                         (t/is (= [1 2 3 4 5 6] @state))
                         (done)))))))

(t/deftest chain-with-then-with-unwrapping
  (let [p (-> (p/resolved 5)
              (p/then (comp p/resolved inc))
              (p/then (comp p/resolved inc)))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))

(t/deftest chain-with-then-with-unwrapping-2
  (let [p (-> (p/resolved 5)
              (p/then (fn [v] (-> v p/resolved p/resolved p/resolved))))]
    #?(:clj (t/is (= @p 5))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 5))
                        (done)))))))

(t/deftest chain-with-fmap-and-map
  (let [p (->> (p/resolved 5)
               (p/fmap inc)
               (p/map inc))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))

(t/deftest chain-with-then'
  (let [p (-> (p/resolved 5)
              (p/then' inc)
              (p/then' inc))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))

(t/deftest chain-with-mapcat-and-mcat-and-fnly
  (let [p (->> (p/resolved 5)
               (p/mcat (comp p/wrap inc))
               (p/mapcat (comp p/wrap inc)))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/fnly (fn [v]
                   (t/is (= v 7))
                   (done))
                 p)))))

(t/deftest chain-with-handle
  (let [p (-> (p/resolved 5)
              (p/handle (fn [v _] (inc v)))
              (p/handle (fn [v _] (inc v))))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))


(t/deftest handle-returning-exception-rejects-with-it
  ;; https://github.com/funcool/promesa/issues/171: on CLJS, a handle fn
  ;; returning a Throwable must reject with that exception, not with an
  ;; internal wrapper promise.
  (let [p (-> (p/rejected (ex-info "via-handle" {}))
              (p/handle (fn [result error] (or error result))))]
    #?(:clj  (let [cause (pu/unwrap-exception (pu/try! @p))]
               (t/is (= "via-handle" (ex-message cause))))
       :cljs (t/async done
               (p/catch p (fn [e]
                            (t/is (= "via-handle" (ex-message e)))
                            (t/is (instance? js/Error e))
                            (done)))))))

(t/deftest chain-with-hmap
  (let [p (->> (p/resolved 5)
               (p/hmap (fn [v _] (inc v)))
               (p/hmap (fn [v _] (inc v))))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))

(t/deftest chain-with-hcat
  (let [p (->> (p/resolved 5)
               (p/hcat (fn [v _]
                         (p/resolved (inc v))))
               (p/hcat (fn [v _]
                         (p/resolved (inc v)))))]
    #?(:clj (t/is (= @p 7))
       :cljs
       (t/async done
         (p/finally p (fn [v]
                        (t/is (= v 7))
                        (done)))))))


(t/deftest simple-delay
  (let [p (p/delay 100 5)]
    #?(:clj (t/is (= @p 5))
       :cljs
       (t/async done
         (p/fnly (fn [v c]
                   (t/is (nil? c))
                   (t/is (= v 5))
                   (done))
                 p)))))


(t/deftest timeout-test-1
  (let [p1 (-> (p/delay 100 :value)
               (p/timeout 50))]
    #?(:clj
       (let [v1 (p/await p1)]
         (t/is (pu/execution-exception? v1))
         (t/is (pu/timeout-exception? (ex-cause v1))))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? v))
                         (t/is (instance? p/TimeoutException c))
                         (done)))
         nil))))


(t/deftest chain-with-chain
  (let [p (-> (p/resolved 5)
              (p/chain inc inc inc inc inc))]
    #?(:clj (t/is (= @p 10))
       :cljs
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (= v 10))
                        (done)))))))


(t/deftest chain-with-chain-2
  (let [f (fn [v] (p/resolved (inc v)))
        p (-> (p/resolved 5)
              (p/chain f f f f f))]
    #?(:clj (t/is (= @p 10))
       :cljs
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (= v 10))
                        (done)))))))

(t/deftest chain-with-chain'
  (let [p (-> (p/resolved 5)
              (p/chain' inc inc inc inc inc))]
    #?(:clj (t/is (= @p 10))
       :cljs
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (= v 10))
                        (done)))))))

(t/deftest promisify
  (let [func1 (fn [x cb] (cb (inc x)))
        func2 (p/promisify func1)
        p1    (func2 2)]
  #?(:clj
     (t/is (= 3 @p1))
     :cljs
     (t/async done
       (p/finally p1 (fn [v c]
                       (t/is (nil? c))
                       (t/is (= v 3))
                       (done)))))))

(defmulti unwrap-caught identity)
(defmethod unwrap-caught :default [x]
  (-> x ex-data :x))

(t/deftest catch-with-ifn
  (let [p (-> (p/create
               (fn [_ reject] (reject (ex-info "foobar" {:x ::value}))))
              (p/catch unwrap-caught))]
    #?(:cljs
       (t/async done
         (p/then p (fn [x]
                     (t/is (= x ::value))
                     (done))))
       :clj
       (t/is (= @p ::value)))))

;; --- let (async let) tests

(t/deftest async-let
  (let [p1 (p/let [a (promise-ok 50 1)
                   b 2
                   c 3
                   d (promise-ok 100 4)]
             (+ a b c d))]

  #?(:clj
     (t/is (= @p1 10))
     :cljs
     (t/async done
       (p/finally p1 (fn [v c]
                       (t/is (nil? c))
                       (t/is (= v 10))
                       (done)))))))

;; --- Do Expression tests

(t/deftest do-expression
  (let [err (ex-info "error" {})
        p2  (p/do! (promise-ko 10 :ko))
        p3  (p/do! (promise-ok 10 :ok1)
                   (promise-ok 10 :ok2))]
    #?(:clj
       (do
         @(p/wait-all p2 p3)
         (t/is (p/rejected? p2))
         (t/is (p/resolved? p3)))

       :cljs
       (->> (p/wait-all p2 p3)
            (p/fnly (fn [_ _]
                      (t/is (p/rejected? p2))
                      (t/is (p/resolved? p3))))))))

(t/deftest run-helper
  (let [s (atom [])
        f (fn [i]
            (->> (p/delay i)
                 (p/fmap (constantly i))
                 (p/fnly (fn [v c]
                           (swap! s conj v)))))
        p (p/run! f [10 20 30])]

  #?(:clj
     (do
       @p
       (t/is (= @s [10 20 30])))

     :cljs
     (t/async done
       (p/finally p (fn [v c]
                      (t/is (nil? c))
                      (t/is (nil? v))
                      (t/is (= [10 20 30] @s))
                      (done)))))))

(t/deftest reduce-operation
  (let [f (fn [result i]
            (->> (p/delay i)
                 (p/fmap (constantly i))
                 (p/fmap (fn [i]
                           (conj result (inc i))))))
        p (p/reduce f [] [101 201 301 401])]

  #?(:clj
     (let [res (p/await p)]
       (t/is (= res [102 202 302 402])))

     :cljs
     (t/async done
       (p/finally p (fn [res]
                      (t/is (= res [102 202 302 402]))
                      (done)))))))

(t/deftest future-macro
  (let [p1 (p/future (+ 1 2 3))]
    #?(:clj
       (t/is (= 6 @p1))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 6 v))
                         (done)))))))

#?(:clj
   (t/deftest create-with-executor-rejects-on-error
     (let [p1 (p/create (fn [_ _] (throw (AssertionError. "boom"))) :cached)
           p2 (p/create (fn [_ _] (throw (AssertionError. "boom"))))
           v1 (p/await p1 2000 ::timeout)
           v2 (p/await p2 2000 ::timeout)]
       (t/is (p/rejected? p1))
       (t/is (pu/execution-exception? v1))
       (t/is (instance? AssertionError (ex-cause v1)))
       (t/is (p/rejected? p2))
       (t/is (pu/execution-exception? v2))
       (t/is (instance? AssertionError (ex-cause v2))))))

#?(:clj
   (t/deftest create-with-shutdown-executor-rejects
     (let [ex (px/cached-executor)]
       (.shutdown ^java.util.concurrent.ExecutorService ex)
       (let [p1 (p/create (fn [resolve _] (resolve 1)) ex)
             v1 (p/await p1 2000 ::timeout)]
         (t/is (p/rejected? p1))
         (t/is (pu/execution-exception? v1))
         (t/is (= "java.util.concurrent.RejectedExecutionException"
                 (.getName (class (ex-cause v1)))))))))

(t/deftest loop-and-recur
  (let [p1 (p/loop [a (p/delay 50 0)]
             (if (= a 5)
               a
               (p/recur (p/delay 50 (inc a)))))
        p2 (p/race [p1 (p/delay 1000 10)])]

    #?(:clj
       (do
         (t/is (= 5 @p1))
         (t/is (= 5 @p2)))

       :cljs
       (t/async done
         (->> (p/all [p1 p2])
              (p/fnly (fn [[v1 v2] c]
                        (t/is (nil? c))
                        (t/is (= 5 v1))
                        (t/is (= 5 v2))
                        (done))))))))


#?(:cljs
   (t/deftest loop-falsy-throw-rejects
     (t/async done
       (let [init  (p/loop [x (throw nil)] x)
             body  (p/loop [x 1] (throw nil))
             doseq (p/async-doseq [x (js* "(async function*(){ yield 1; })()")]
                       (throw nil))]
         (->> (p/wait-all init body doseq)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? init))
                        (t/is (nil? (p/extract init)))
                        (t/is (p/rejected? body))
                        (t/is (nil? (p/extract body)))
                        (t/is (p/rejected? doseq))
                        (t/is (nil? (p/extract doseq)))
                        (done))))
         nil))))

(t/deftest loop-failures-reject
  (let [init  (p/loop [x (throw (ex-info "init" {}))] x)
        arity (p/loop [x 1] (p/recur 1 2))]
    #?(:clj
       (let [v1 (p/await init 2000 ::timeout)
             v2 (p/await arity 2000 ::timeout)]
         (t/is (p/rejected? init))
         (t/is (= "init" (ex-message (ex-cause v1))))
         (t/is (p/rejected? arity))
         (t/is (= "loop recur arity mismatch" (ex-message (ex-cause v2))))
         (t/is (= {:expected 1 :actual 2}
                  (select-keys (ex-data (ex-cause v2)) [:expected :actual]))))
       :cljs
       (t/async done
         (->> (p/wait-all init arity)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? init))
                        (t/is (= "init" (ex-message (p/extract init))))
                        (t/is (p/rejected? arity))
                        (t/is (= "loop recur arity mismatch"
                                 (ex-message (p/extract arity))))
                        (t/is (= {:expected 1 :actual 2}
                                 (select-keys (ex-data (p/extract arity))
                                              [:expected :actual])))
                        (done))))
         nil))))


(t/deftest chain-with-no-forms
  #?(:clj
     (do
       (t/is (= 1 @(p/-> 1)))
       (t/is (= 1 @(p/->> (p/resolved 1))))
       (t/is (= 1 @(p/chain (p/resolved 1)))))
     :cljs
     (t/async done
       (let [p1 (p/-> 1)
             p2 (p/->> (p/resolved 1))
             p3 (p/chain (p/resolved 1))]
         (->> (p/all [p1 p2 p3])
              (p/fnly (fn [vs c]
                        (t/is (nil? c))
                        (t/is (= [1 1 1] vs))
                        (done))))
         nil))))


;; --- Threading tests

(defn future-inc [x]
  (p/future (inc x)))

(t/deftest thread-first-macro
  (let [p1 (p/-> (p/future (+ 1 2 3)) (* 2) future-inc)]
    #?(:clj
       (t/is (= 13 @p1))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 13 v))
                         (done)))))))

(t/deftest thread-last-macro
  (let [p1 (p/->> (p/future [1 2 3]) (map inc))]
    #?(:clj
       (t/is (= [2 3 4] @p1))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= [2 3 4] v))
                         (done)))))))


(t/deftest thread-as-last-macro
  (let [p1 (p/as-> (p/future [1 2 3]) <>
             (reduce + 8 <>)
             (/ <> 2)
             (future-inc <>))]

    #?(:clj
       (t/is (= 8 @p1))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 8 v))
                         (done)))))))

;; Create some test variables and a test fn
;; These must be defined here as locals do not work

(def redefs-var :original)
(defn redefs-async-fn
  []
  (p/resolved "original"))

(t/deftest with-redefs-macro
  (let [original-fn redefs-async-fn
        p1 (p/with-redefs [redefs-async-fn  (fn [] (p/resolved "mocked"))
                           redefs-var :mocked]
             (p/then (redefs-async-fn)
                     (fn [v]
                       ;; NOTE: this value is unused - should it be removed?
                       ;; Reported by clj-kondo
                       (not= redefs-async-fn original-fn)
                       [v redefs-var])))]

    #?(:clj
       (let [res @p1]
         (t/is (= res ["mocked" :mocked]))
         (t/is (= redefs-async-fn original-fn)))

       :cljs
       (t/async done
         (p/finally p1 (fn [v c]
                         (t/is (= v ["mocked" :mocked]))
                         (t/is (= redefs-async-fn original-fn))
                         (t/is (nil? c))
                         (done)))))))

(t/deftest doseq-test
  (let [s (atom [])
        p (p/doseq [x [10 20 30]]
            (p/delay (- 100 x))
            (swap! s conj x))]

    #?(:clj
       (do
         @p
         (t/is (= [10 20 30] @s)))

       :cljs
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (nil? v))
                        (t/is (= [10 20 30] @s))
                        (done)))))))

#?(:cljs
   (t/deftest create-with-falsy-foreign-dispatch-rejections
     (t/async done
       (let [remaining (atom 2)]
         (doseq [reason [nil false]]
           (let [called (atom false)
                 ex     (reify pt/IExecutor
                          (-exec! [_ _] nil)
                          (-run! [_ _] (js/Promise.reject reason))
                          (-submit! [_ _] nil))
                 result (p/create (fn [_ _] (reset! called true)) ex)]
             (p/handle result
                       (fn [_ cause]
                         (t/is (p/rejected? result))
                         (t/is (identical? reason cause))
                         (t/is (false? @called))
                         (when (zero? (swap! remaining dec))
                           (done))))))
       nil))))

#?(:cljs
   (t/deftest async-doseq-test
     ;; https://github.com/funcool/promesa/issues/150
     (let [s        (atom [])
           events   (atom [])
           iterable (js* "(async function*(){ yield 1; yield 2; yield 3; })()")
           p        (p/async-doseq [x iterable]
                      (swap! events conj [:start x])
                      (p/let [_ (p/delay (- 30 (* 10 x)))]
                        (swap! events conj [:end x])
                        (swap! s conj x)))]
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (nil? v))
                        (t/is (= [1 2 3] @s))
                        (t/is (= [[:start 1] [:end 1]
                                  [:start 2] [:end 2]
                                  [:start 3] [:end 3]] @events))
                        (done)))))))

#?(:cljs
   (t/deftest doseq-with-async-metadata-test
     (let [s        (atom [])
           iterable (js* "(async function*(){ yield \"a\"; yield \"b\"; })()")
           p        (p/doseq [x ^:async iterable]
                      (swap! s conj x))]
       (t/async done
         (p/finally p (fn [v c]
                        (t/is (nil? c))
                        (t/is (= ["a" "b"] @s))
                        (done)))))))

#?(:cljs
   (t/deftest async-doseq-cleans-iterator-on-error
     (let [cleaned  (atom false)
           iterator (js-obj
                     "next" (fn [] (js/Promise.resolve #js {:done false :value 1}))
                     "return" (fn []
                                (reset! cleaned true)
                                (js/Promise.resolve #js {:done true})))
           iterable (js-obj)
           _        (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
           p        (p/async-doseq [x iterable]
                      (throw (ex-info "boom" {})))]
       (t/async done
         (p/handle p (fn [_ c]
                       (t/is (= "boom" (ex-message c)))
                       (t/is (true? @cleaned))
                       (done)))))))

#?(:cljs
   (t/deftest async-doseq-success-does-not-call-return
     (let [return-calls (atom 0)
           iterator     (js-obj
                         "next" (fn [] (js/Promise.resolve #js {:done true}))
                         "return" (fn []
                                    (swap! return-calls inc)
                                    (js/Promise.resolve #js {:done true})))
           iterable     (js-obj)
           _            (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
           p            (p/async-doseq [x iterable] x)]
       (t/async done
         (p/handle p (fn [v c]
                       (t/is (nil? c))
                       (t/is (nil? v))
                       (t/is (= 0 @return-calls))
                       (done)))))))

#?(:cljs
   (t/deftest async-doseq-awaits-async-cleanup
     (let [cleaned  (atom false)
           iterator (js-obj
                     "next" (fn [] (js/Promise.resolve #js {:done false :value 1}))
                     "return" (fn []
                                (js/Promise. (fn [resolve]
                                               (js/setTimeout (fn []
                                                                  (reset! cleaned true)
                                                                  (resolve #js {:done true}))
                                                              20)))))
           iterable (js-obj)
           _        (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
           p        (p/async-doseq [x iterable]
                      (throw (ex-info "boom" {})))]
       (t/async done
         (p/handle p (fn [_ c]
                       (t/is (= "boom" (ex-message c)))
                       (t/is (true? @cleaned))
                       (done)))))))

#?(:cljs
   (defn- check-foreign-cleanup-thenables [done]
       (let [remaining (atom 2)]
         (doseq [reject? [false true]]
           (let [boom     (ex-info "body failed" {})
                 result   (atom nil)
                 thenable (js-obj "then"
                                  (fn [resolve reject]
                                    (js/setTimeout
                                     (fn []
                                       (t/is (p/pending? @result))
                                       (if reject?
                                         (reject (js/Error. "cleanup failed"))
                                         (resolve #js {:done true})))
                                     0)))
                 iterator (js-obj "next" (fn [] (js/Promise.resolve #js {:done false :value 1}))
                                  "return" (fn [] thenable))
                 iterable (js-obj)
                 _        (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
                 p        (p/async-doseq [x iterable] (throw boom))]
             (reset! result p)
             (p/handle p (fn [_ cause]
                           (t/is (identical? boom cause))
                           (when (zero? (swap! remaining dec))
                             (done))))))
       nil)))

#?(:cljs
   (t/deftest async-doseq-awaits-foreign-cleanup-thenables
     (t/async done
       (check-foreign-cleanup-thenables done)
       nil)))

#?(:cljs
   (t/deftest async-doseq-cleanup-failure-does-not-mask-error
     (let [iterator (js-obj
                     "next" (fn [] (js/Promise.resolve #js {:done false :value 1}))
                     "return" (fn []
                                (js/Promise.reject (js/Error. "cleanup-fail"))))
           iterable (js-obj)
           _        (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
           p        (p/async-doseq [x iterable]
                      (throw (ex-info "boom" {})))]
       (t/async done
         (p/handle p (fn [_ c]
                       (t/is (= "boom" (ex-message c)))
                       (done)))))))

#?(:cljs
   (t/deftest async-doseq-cleanup-throwing-pending-promise-does-not-hang
     (let [iterator (js-obj
                     "next" (fn [] (js/Promise.resolve #js {:done false :value 1}))
                     "return" (fn []
                                (throw (js/Promise. (fn [])))))
           iterable (js-obj)
           _        (aset iterable (.-asyncIterator js/Symbol) (fn [] iterator))
           p        (p/async-doseq [x iterable]
                      (throw (ex-info "boom" {})))]
       (t/async done
         (p/handle (p/race [p (p/delay 200 ::timeout)])
                   (fn [_ c]
                     (t/is (= "boom" (ex-message c)))
                     (done)))))))

(t/deftest unhandled-rejection-handler-api-test
  (let [handler (fn [_ _])]
    (t/is (nil? (pu/set-unhandled-rejection-handler! handler)))
    (t/is (identical? handler (pu/unhandled-rejection-handler)))
    (t/is (identical? handler (pu/set-unhandled-rejection-handler! nil)))
    (t/is (nil? (pu/unhandled-rejection-handler)))))

#?(:cljs
   (t/deftest unhandled-rejection-is-reported-test
     ;; https://github.com/funcool/promesa/issues/108
     (let [reports   (atom [])
           _         (pu/set-unhandled-rejection-handler!
                      (fn [cause _] (swap! reports conj cause)))
           unhandled (p/deferred)
           handled   (p/deferred)]
       (p/reject handled (ex-info "handled" {}))
       (p/catch handled (constantly nil))
       (p/reject unhandled (ex-info "boom" {}))
       (t/async done
         (js/setTimeout
          (fn []
            (t/is (= 1 (count @reports)))
            (t/is (= "boom" (ex-message (first @reports))))
            (pu/set-unhandled-rejection-handler! nil)
            (done))
          20)))))

#?(:cljs
   (t/deftest unhandled-rejection-transfers-to-derived-test
     (let [reports    (atom [])
           _          (pu/set-unhandled-rejection-handler!
                       (fn [cause _] (swap! reports conj cause)))
           _handled   (-> (p/rejected (ex-info "chain" {}))
                          (p/then inc)
                          (p/catch (constantly nil)))
           _discarded (-> (p/rejected (ex-info "discarded" {}))
                          (p/then inc))
           _direct    (p/rejected (ex-info "direct" {}))]
       (t/async done
         (js/setTimeout
          (fn []
            (t/is (= 2 (count @reports)))
            (t/is (= #{"discarded" "direct"}
                     (set (map ex-message @reports))))
            (pu/set-unhandled-rejection-handler! nil)
            (done))
          20)))))

#?(:cljs
   (t/deftest all-handled-rejections-do-not-report
     (let [reports (atom [])
           _       (pu/set-unhandled-rejection-handler!
                    (fn [cause _] (swap! reports conj cause)))
           r1      (p/all [(p/rejected (ex-info "err-first" {})) (p/resolved 1)])
           _       (p/catch r1 (constantly nil))
           r2      (p/all [(p/resolved 1) (p/rejected (ex-info "err-second" {}))])
           _       (p/catch r2 (constantly nil))
           r3      (p/all [(p/resolved 1) (ex-info "err-bare" {})])
           _       (p/catch r3 (constantly nil))]
       (t/async done
         (js/setTimeout
          (fn []
            (t/is (p/rejected? r1))
            (t/is (= "err-first" (ex-message (p/extract r1))))
            (t/is (p/rejected? r2))
            (t/is (= "err-second" (ex-message (p/extract r2))))
            (t/is (p/rejected? r3))
            (t/is (= "err-bare" (ex-message (p/extract r3))))
            (t/is (empty? @reports))
            (pu/set-unhandled-rejection-handler! nil)
            (done))
          20)))))

#?(:cljs
   (t/deftest internal-observers-do-not-report-unhandled
     (let [reports (atom [])
           _       (pu/set-unhandled-rejection-handler!
                    (fn [cause _] (swap! reports conj cause)))
           _wait   (p/wait-all (p/rejected (ex-info "wait-input" {})))
           _loop   (-> (p/loop [] (throw (ex-info "loop-boom" {})))
                       (p/catch (constantly nil)))
           timer   (px/schedule 1000 (fn [] :late))
           _       (p/cancel timer)
           _disc   (p/rejected (ex-info "discarded" {}))]
       (t/async done
         (js/setTimeout
          (fn []
            (t/is (= ["discarded"] (mapv ex-message @reports)))
            (pu/set-unhandled-rejection-handler! nil)
            (done))
          30)))))

#?(:cljs
   (t/deftest wait-all-accepts-native-and-plain-values
     (t/async done
       (let [agg (p/wait-all (js/Promise.resolve 1)
                             (js/Promise.reject (js/Error. "native-boom"))
                             3)]
         (->> agg
              (p/fnly (fn [_ c]
                        (t/is (nil? c))
                        (t/is (p/resolved? agg))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest native-promise-coerce
     (let [p1 (js/Promise. (fn [resolve reject]
                             (px/schedule! 100 #(resolve 1))))
           p2 (p/promise p1)]
       (t/is (not (identical? p1 p2))))))

#?(:cljs
   (t/deftest native-promise-coerce-2
     (let [p1 (js/Promise. (fn [resolve reject]
                             (px/schedule! 100 #(resolve 1))))
           p2 (->> p1
                   (p/fmap inc)
                   (p/mcat #(p/resolved (inc %))))]
       (t/async done
         (p/finally p2 (fn [v c]
                         (t/is (nil? c))
                         (t/is (= 3 v))
                         (t/is (p/resolved? p2))
                         (done)))))))

#?(:cljs
   (t/deftest async-let-with-undefined
     (let [f (constantly (js* "void 0"))
           p (p/let [a (p/resolved 1)
                     b (p/resolved 2)
                     c (f 3)]
               (+ a b))]
       (p/finally p (fn [v c]
                      (t/is (nil? c)))))))

#?(:bb nil
   :clj
   (t/deftest let-syntax-test
     (t/is (thrown? clojure.lang.Compiler$CompilerException
                    (eval `(p/let* [uneven#]))))
     (t/is (thrown? clojure.lang.Compiler$CompilerException
                    (eval `(p/let [uneven#]))))
     (t/is (thrown? clojure.lang.Compiler$CompilerException
                    (eval `(p/plet [uneven#]))))))


(t/deftest cancel-scheduled-task
  (let [value (volatile! nil)
        c1 (px/schedule! 200 #(vreset! value 1))
        c2 (px/schedule! 200 #(vreset! value 2))]
    (p/cancel! c1)

    #?(:clj
       (let [v1 (p/await c1)
             v2 (p/await c2)]

         (t/is (p/cancelled? c1))
         (t/is (p/resolved? c2))
         (t/is (p/rejected? c1))
         (t/is (= @c2 2))
         (t/is (= v2 2))
         (t/is (pu/cancellation-exception? v1)))

       :cljs
       (t/async done
         (->> (p/wait-all c1 c2)
              (p/fnly (fn [v c]
                        (t/is (nil? v))
                        (t/is (nil? c))
                        (t/is (p/cancelled? c1))
                        (t/is (p/resolved? c2))
                        (t/is (p/rejected? c1))
                        (t/is (= @c2 2))
                        (done))))))))

#?(:cljs
   (impl/extend-promise! Promise))

#?(:cljs
   (t/deftest check-thenable-compatibility
     (t/async done
       (let [thenable (new Promise (fn [resolve reject]
                                     (resolve 1)))]
         (->> thenable
              (p/fmap inc)
              (p/fnly (fn [r]
                        (t/is (= r 2))
                        (done))))))))

#?(:cljs
   (t/deftest falsy-rejection-and-throw-propagate
     (t/async done
       (let [a (->> (p/rejected 0) (p/fmap inc))
             b (-> (p/rejected nil) (p/then inc))
             c (->> (p/rejected false) (p/mcat #(p/resolved (inc %))))
             d (p/race [(p/rejected "") (p/deferred)])
             e (-> (p/resolved 1) (p/then (fn [_] (throw nil))))
             f (->> (p/resolved 1) (p/fmap (fn [_] (throw 0))))]
         (->> (p/wait-all a b c d e f)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? a))
                        (t/is (= 0 (p/extract a)))
                        (t/is (p/rejected? b))
                        (t/is (nil? (p/extract b)))
                        (t/is (p/rejected? c))
                        (t/is (= false (p/extract c)))
                        (t/is (p/rejected? d))
                        (t/is (= "" (p/extract d)))
                        (t/is (p/rejected? e))
                        (t/is (nil? (p/extract e)))
                        (t/is (p/rejected? f))
                        (t/is (= 0 (p/extract f)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest evil-thenable-assimilation
     (t/async done
       (let [evil-then (js* "({then: function (_res, _rej) { throw new Error('evil-then'); }})")
             evil-getter (js* "Object.defineProperty({}, 'then', {get: function () { throw new Error('evil-getter'); }})")
             double (js* "({then: function (res, rej) { res(1); rej(new Error('late')); res(2); }})")
             a (-> (p/resolved 1) (p/then (fn [_] evil-then)))
             b (impl/coerce evil-getter)
             c (-> (p/resolved 1) (p/then (fn [_] double)))
             d (impl/coerce evil-then)]
         (->> (p/wait-all a b c d)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? a))
                        (t/is (= "evil-then" (ex-message (p/extract a))))
                        (t/is (p/rejected? b))
                        (t/is (= "evil-getter" (ex-message (p/extract b))))
                        (t/is (p/resolved? c))
                        (t/is (= 1 (p/extract c)))
                        (t/is (p/rejected? d))
                        (t/is (= "evil-then" (ex-message (p/extract d))))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest finally-throw-does-not-orphan-siblings
     (t/async done
       (let [d  (p/deferred)
             f1 (p/finally d (fn [_ _] (throw (ex-info "cleanup" {}))))
             s1 (p/then d inc)]
         (p/resolve! d 1)
         (->> (p/wait-all f1 s1)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? f1))
                        (t/is (= "cleanup" (ex-message (p/extract f1))))
                        (t/is (p/resolved? s1))
                        (t/is (= 2 (p/extract s1)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest finally-callback-throw-semantics
     (t/async done
       (let [ok (p/finally (p/resolved 1)
                           (fn [_ _] (throw (ex-info "cb" {}))))
             ko (p/finally (p/rejected (ex-info "src" {}))
                           (fn [_ _] (throw (ex-info "cb2" {}))))]
         (->> (p/wait-all ok ko)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? ok))
                        (t/is (= "cb" (ex-message (p/extract ok))))
                        (t/is (p/rejected? ko))
                        (t/is (= "src" (ex-message (p/extract ko))))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest js-finally-semantics
     (t/async done
       (let [source    (p/resolved 1)
             rejected  (.finally source (fn []
                                          (js/Promise.reject (js/Error. "js-cb"))))
             preserved (.finally (p/resolved 2) (fn []
                                                  (js/Promise.resolve nil)))
             kept      (.finally (p/rejected (ex-info "src" {})) (fn [] nil))
             superseded (.finally (p/rejected (ex-info "src2" {}))
                                  (fn [] (throw (js/Error. "cb-supersedes"))))]
         (->> (p/wait-all rejected preserved kept superseded)
              (p/fnly (fn [_ _]
                        (t/is (not (identical? rejected source)))
                        (t/is (p/rejected? rejected))
                        (t/is (= "js-cb" (ex-message (p/extract rejected))))
                        (t/is (p/resolved? preserved))
                        (t/is (= 2 (p/extract preserved)))
                        (t/is (p/rejected? kept))
                        (t/is (= "src" (ex-message (p/extract kept))))
                        (t/is (p/rejected? superseded))
                        (t/is (= "cb-supersedes" (ex-message (p/extract superseded))))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest rejected-cause-is-not-assimilated
     (t/async done
       (let [cause-promise (p/resolved 42)
             then-cause    (js-obj)
             _             (js/Object.defineProperty
                            then-cause "then"
                            #js {:get (fn [] (throw (js/Error. "getter")))} )
             via-then      (-> (p/rejected cause-promise) (p/then inc))
             via-finally   (.finally (p/rejected cause-promise) (fn [] nil))
             via-getter    (-> (p/rejected then-cause) (p/then inc))]
         (->> (p/wait-all via-then via-finally via-getter)
              (p/fnly (fn [_ _]
                        (t/is (p/rejected? via-then))
                        (t/is (identical? cause-promise (p/extract via-then)))
                        (t/is (p/rejected? via-finally))
                        (t/is (identical? cause-promise (p/extract via-finally)))
                        (t/is (p/rejected? via-getter))
                        (t/is (identical? then-cause (p/extract via-getter)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest js-finally-non-callable-passes-through
     (t/async done
       (let [cause   (ex-info "src" {})
             nested  (p/deferred)
             kept    (.finally (p/resolved 2) nil)
             kept-nested (.finally (p/resolved nested) nil)
             kept-rj (.finally (p/rejected cause) nil)]
         (->> (p/wait-all kept kept-nested kept-rj)
              (p/fnly (fn [_ _]
                        (t/is (p/resolved? kept))
                        (t/is (= 2 (p/extract kept)))
                        (t/is (p/resolved? kept-nested))
                        (t/is (identical? nested (p/extract kept-nested)))
                        (t/is (p/pending? nested))
                        (t/is (p/rejected? kept-rj))
                        (t/is (identical? cause (p/extract kept-rj)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest cljs-exec-fire-and-forget
     (let [called (atom false)
           cause (js/Error. "inline")
           rejected (px/exec :current-thread #(throw cause))
           submission (js/Error. "submission")
           executor (reify pt/IExecutor
                      (-exec! [_ _] (throw submission))
                      (-run! [_ _] nil)
                      (-submit! [_ _] nil))
           failed (binding [px/*default-executor* executor]
                    (px/exec (constantly nil)))]
       (t/is (nil? (px/exec :current-thread #(reset! called true))))
       (t/is @called)
       (t/is (p/rejected? rejected))
       (t/is (identical? cause (p/extract rejected)))
       (t/is (p/rejected? failed))
       (t/is (identical? submission (p/extract failed)))
       ;; Mark these rejected promises handled for the global rejection handler.
       (p/catch rejected (constantly nil))
       (p/catch failed (constantly nil)))))

#?(:cljs
   (t/deftest cljs-exec-async-error-isolated
     (if (aget (.-env js/process) "PROMESA_EXEC_ERROR_CHILD")
       (t/async done
         (exec-error-fixture/check-rejection done))
       (let [child-process (js/require "child_process")
             env (js/Object.assign #js {} (.-env js/process)
                                   #js {:PROMESA_EXEC_ERROR_CHILD "1"})
             child (.spawnSync child-process (.-execPath js/process)
                               #js ["--unhandled-rejections=warn"
                                    (aget (.-argv js/process) 1)
                                    "--test=promesa.tests.core-test/cljs-exec-async-error-isolated"]
                               #js {:env env :encoding "utf8" :timeout 10000})]
         (t/is (= 0 (.-status child))
               (str "isolated exec test failed: " (.-stdout child) (.-stderr child)))
         (t/is (.includes (.-stdout child) "PROMESA_EXEC_ERROR_OBSERVED")
               "child did not confirm the native rejection")))))

#?(:cljs
   (t/deftest cljs-executor-errors-reject
     (t/async done
       (let [side (atom false)
             p1   (px/run :current-thread (fn [] (reset! side true)))
             p2   (px/run :current-thread (fn [] (throw (js/Error. "run-ct"))))
             p3   (px/run (fn [] (throw "run-microtask")))
             p4   (px/submit :same-thread (fn [] (throw "submit-same-thread")))
             p5   (px/exec :current-thread (fn [] (throw (js/Error. "exec-ct"))))]
         (->> (p/wait-all p1 p2 p3 p4 p5)
              (p/fnly (fn [_ _]
                        (t/is (true? @side))
                        (t/is (p/resolved? p1))
                        (t/is (nil? (p/extract p1)))
                        (t/is (p/rejected? p2))
                        (t/is (= "run-ct" (ex-message (p/extract p2))))
                        (t/is (p/rejected? p3))
                        (t/is (= "run-microtask" (p/extract p3)))
                        (t/is (p/rejected? p4))
                        (t/is (= "submit-same-thread" (p/extract p4)))
                        (t/is (p/rejected? p5))
                        (t/is (= "exec-ct" (ex-message (p/extract p5))))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest do-expr-with-catch
     (t/async done
       (->> (p/do (throw (ex-info "test" {})))
            (p/merr (fn [cause]
                      (p/do "ok")))
            (p/fnly (fn [result cause]
                      (t/is (nil? cause))
                      (t/is (= "ok" result))
                      (done)))))))
