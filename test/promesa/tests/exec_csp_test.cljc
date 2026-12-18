(ns promesa.tests.exec-csp-test
  (:require
   [clojure.test :as t]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp]
   #?(:bb [promesa.exec.csp.channel :as chan])
   [promesa.protocols :as pt]
   [promesa.tests.util :as u]))

(t/deftest chan-factory
  (let [c1 (sp/chan)
        c2 (sp/chan :buf 2)
        c3 (sp/chan :buf 2 :xf (map inc))
        c4 (sp/chan :buf (sp/fixed-buffer 2))
        c5 (sp/chan :buf (sp/sliding-buffer 2))
        c6 (sp/chan :buf (sp/dropping-buffer 2))]

    (t/is (sp/chan? c1))
    (t/is (sp/chan? c2))
    (t/is (sp/chan? c3))
    (t/is (sp/chan? c4))
    (t/is (sp/chan? c5))
    (t/is (sp/chan? c6))))

#?(:bb nil
   :default
   (t/deftest chan-metadata
     (let [c1 (sp/chan :buf 2)
           c2 (with-meta c1 {:foo 1})]
       (t/is (nil? (meta c1)))
       (t/is (= {:foo 1} (meta c2)))
       (t/is (not (identical? c1 c2)))
       (sp/offer c1 :a)
       (sp/offer c1 :b)
       (t/is (= :a (sp/poll c2)))
       (t/is (= :b (sp/poll c2))))))

(t/deftest chan-with-mapcat-transducer-1
  (let [ch (sp/chan :buf 2 :xf (mapcat identity))]
    (t/is (true? (sp/offer ch [1 2 3])))
    (t/is (= 1 (sp/poll ch)))
    (t/is (= 2 (sp/poll ch)))
    (t/is (= 3 (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))


(t/deftest chan-close-with-pending-puts
  (let [ch (sp/chan :buf 2 :xf (mapcat identity))]
    (sp/put ch [1 2])
    (sp/put ch [3 4])
    (sp/put ch [5 6])
    (sp/close ch)
    (t/is (= 1 (sp/poll ch)))
    (t/is (= 2 (sp/poll ch)))
    (t/is (= 3 (sp/poll ch)))
    (t/is (= 4 (sp/poll ch)))
    (t/is (= 5 (sp/poll ch)))
    (t/is (= 6 (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))

(t/deftest chan-with-mapcat-transducer-2
  (let [ch (sp/chan :buf (sp/fixed-buffer 2)
                    :xf (mapcat identity))]
    (t/is (true? (sp/offer ch [1 2 3])))
    (t/is (= 1 (sp/poll ch)))
    (t/is (= 2 (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))

(t/deftest chan-with-terminating-transducer
  (let [ch (sp/chan :buf 5 :xf (take 2))]
    (t/is (true? (sp/offer ch 1)))
    (t/is (true? (sp/offer ch 2)))
    (t/is (false? (sp/offer ch 3)))
    (t/is (sp/closed? ch))
    (t/is (= 1 (sp/poll ch)))
    (t/is (= 2 (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))

(t/deftest terminating-transducer-aborted-put-reports-false
  (let [ch (sp/chan :buf 1 :xf (take 2))
        p1 (sp/put ch 1)
        p2 (sp/put ch 2)
        p3 (sp/put ch 3)]
    (t/is (= 1 (sp/poll ch)))
    #?(:clj
       (do
         (t/is (= true (deref p1 2000 ::timeout)))
         (t/is (= true (deref p2 2000 ::timeout)))
         (t/is (= false (deref p3 2000 ::timeout)))
         (t/is (= 2 (sp/poll ch)))
         (t/is (nil? (sp/poll ch)))
         (t/is (sp/closed? ch)))
       :cljs
       (t/async done
         (->> (p/wait-all p1 p2 p3)
              (p/fnly (fn [_ _]
                        (t/is (= true (p/extract p1)))
                        (t/is (= true (p/extract p2)))
                        (t/is (= false (p/extract p3)))
                        (t/is (= 2 (sp/poll ch)))
                        (t/is (nil? (sp/poll ch)))
                        (t/is (sp/closed? ch))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest cancel-timeout-put-prevents-delivery
     (t/async done
       (let [ch (sp/chan)
             op (sp/put ch :v 1000 ::timeout)]
         (p/cancel op)
         (->> (p/delay 20)
              (p/fnly (fn [_ _]
                        (t/is (p/cancelled? op))
                        (t/is (nil? (sp/poll ch)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest cancel-timeout-take-prevents-transfer
     (t/async done
       (let [ch (sp/chan)
             op (sp/take ch 1000 ::timeout)]
         (p/cancel op)
         (->> (p/delay 20)
              (p/fnly (fn [_ _]
                        (t/is (p/cancelled? op))
                        (t/is (false? (sp/offer ch :v)))
                        (done))))
         nil))))

#?(:cljs
   (t/deftest cancel-timeout-operations-cancel-their-timers
     (t/async done
       (let [scheduled (atom [])
             cancelled (atom [])
             sched     (reify pt/IScheduler
                           (-schedule! [_ _ms f]
                             (let [d (p/deferred)]
                               (swap! scheduled conj {:f f :d d})
                               (p/catch d (fn [_]
                                            (swap! cancelled conj d)
                                            nil))
                               d)))
             ops       (with-redefs [px/default-scheduler (delay sched)]
                         (let [ch1 (sp/chan)
                               ch2 (sp/chan)]
                           [(sp/put ch1 :v 1000 ::timeout)
                            (sp/take ch2 1000 ::timeout)]))]
         (doseq [op ops] (p/cancel op))
         (->> (p/delay 20)
              (p/fnly (fn [_ _]
                        (t/is (= 2 (count @scheduled)))
                        (t/is (= 2 (count @cancelled)))
                        (done))))
         nil))))

(t/deftest alts-priority-with-closed-put
  (let [ready  (sp/chan :buf 1)
        closed (sp/chan)]
    (sp/offer ready :ready)
    (sp/close closed)
    #?(:clj
       (do
         (t/is (= [:ready ready] (sp/alts! [ready [closed :x]] :priority true)))
         (sp/offer ready :ready)
         (t/is (= [false closed] (sp/alts! [[closed :x] ready] :priority true)))
         (doseq [_ (range 5)]
           (t/is (contains? #{false ::timeout}
                            (deref (sp/put closed :x 0 ::timeout) 2000 ::hang)))))
       :cljs
       (t/async done
         (->> (sp/alts [ready [closed :x]] :priority true)
              (p/mcat (fn [r]
                        (t/is (= [:ready ready] r))
                        (sp/offer ready :ready)
                        (sp/alts [[closed :x] ready] :priority true)))
              (p/mcat (fn [r]
                        (t/is (= [false closed] r))
                        (p/all (repeatedly 5 #(sp/put closed :x 0 ::timeout)))))
              (p/fnly (fn [vs c]
                        (t/is (nil? c))
                        (t/is (every? #(contains? #{false ::timeout} %) vs))
                        (done))))
         nil))))

(t/deftest mult-untaps-closed-tap
  (let [attempts (atom 0)
        closed?  (atom false)
        fake     (reify
                   pt/IWriteChannel
                   (-put [_ _val handler]
                     (swap! attempts inc)
                     (when-let [f (pt/-commit handler)]
                       (f (not @closed?)))))
        mch      (sp/mult)]
    (sp/tap mch fake)
    #?(:clj
       (do
         (px/sleep 200)
         (sp/>! mch :a)
         (px/sleep 200)
         (reset! closed? true)
         (sp/>! mch :b)
         (px/sleep 200)
         (sp/>! mch :c)
         (px/sleep 200)
         (t/is (= 2 @attempts))
         (sp/close mch))
       :cljs
       (t/async done
         (->> (sp/put mch :a)
              (p/mcat (fn [_] (p/delay 50)))
              (p/mcat (fn [_]
                        (reset! closed? true)
                        (sp/put mch :b)))
              (p/mcat (fn [_] (p/delay 50)))
              (p/mcat (fn [_] (sp/put mch :c)))
              (p/mcat (fn [_] (p/delay 50)))
              (p/fnly (fn [_ c]
                        (t/is (nil? c))
                        (t/is (= 2 @attempts))
                        (sp/close mch)
                        (done))))
         nil))))

(t/deftest chan-with-stateful-transducer
  (let [ch (sp/chan :buf 1 :xf (partition-by identity))]
    (sp/put ch 1) ; starts as transducer state, fills buffer when 2 arrives
    (sp/put ch 2) ; closes 1 partition, added to transducer state, flushed by close!
    (sp/put ch 2) ; buffer is full - queued, then dropped by close!
    (sp/close ch)

    #?(:clj
       (do
         (t/is (= [1] (sp/take! ch)))
         (t/is (= [2 2] (sp/take! ch))))

       :cljs
       (t/async done
         (->> (p/let [v1 (sp/take ch)
                      v2 (sp/take ch)]
                (t/is (= [1] v1))
                (t/is (= [2 2] v2)))
              (p/fnly (fn [v c]
                        (t/is (nil? c))
                        (done))))))))

(t/deftest non-blocking-ops-buffered-chan
  (let [ch (sp/chan :buf 3)]
    (t/is (true? (sp/offer ch :a)))
    (t/is (true? (sp/offer ch :b)))
    (t/is (true? (sp/offer ch :c)))
    (t/is (false? (sp/offer ch :d)))

    (t/is (= :a (sp/poll ch)))
    (t/is (= :b (sp/poll ch)))
    (t/is (= :c (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))
    ))

(t/deftest non-blocking-ops-buffered-and-closed-chan
  (let [ch (sp/chan :buf 3)]
    (t/is (true? (sp/offer ch :a)))
    (t/is (true? (sp/offer ch :b)))

    (sp/close ch)

    (t/is (false? (sp/offer ch :c)))
    (t/is (true? (sp/closed? ch)))

    (t/is (= :a (sp/poll ch)))
    (t/is (= :b (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))
    ))

(t/deftest channel-with-sliding-buffer-and-transducer
  (let [ch (sp/chan :buf (sp/sliding-buffer 2) :xf (map name))]
    (t/is (true? (sp/offer ch :a)))
    (t/is (true? (sp/offer ch :b)))
    (t/is (true? (sp/offer ch :c)))
    (t/is (= "b" (sp/poll ch)))
    (t/is (= "c" (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))

(t/deftest channel-with-dropping-buffer-and-transducer
  (let [ch (sp/chan :buf (sp/dropping-buffer 2) :xf (map name))]
    (t/is (true? (sp/offer ch :a)))
    (t/is (true? (sp/offer ch :b)))
    (t/is (true? (sp/offer ch :c)))
    (t/is (= "a" (sp/poll ch)))
    (t/is (= "b" (sp/poll ch)))
    (t/is (= nil (sp/poll ch)))))

(t/deftest unbuffered-chan
  (let [ch (sp/chan)
        p1 (sp/put ch :a)
        r1 (sp/take ch)]
    (t/is (= :a @r1))
    #?(:cljs
       (t/async done
         (p/then p1 (fn [v]
                      (t/is (true? v))
                      (done)))))))

(t/deftest pipe-operation
  (let [ch1 (sp/chan)
        ch2 (sp/chan :buf 2)]
    (sp/pipe ch1 ch2)

    #?(:clj
       (do
         (sp/put! ch1 :a)
         (sp/put! ch1 :b)
         (sp/close ch1)
         (t/is (= :a (sp/take! ch2)))
         (t/is (= :b (sp/take! ch2)))
         (t/is (nil? (sp/take! ch2)))
         (t/is (sp/closed? ch2))
         (t/is (sp/closed? ch1)))

       :cljs
       (t/async done
         (-> (p/all [(sp/put ch1 :a)
                     (sp/put ch1 :b)])
             (p/then (fn [result]
                       (sp/close ch1)
                       (p/let [v1 (sp/take ch2)
                               v2 (sp/take ch2)
                               v3 (sp/take ch2)]
                         (t/is (= v1 :a))
                         (t/is (= v2 :b))
                         (t/is (nil? v3))
                         (t/is (sp/closed? ch2))
                         (t/is (sp/closed? ch1)))))
             (p/finally (fn [v c]
                          (t/is (nil? c))
                          (done))))))))

(t/deftest onto-chan-operation
  (let [ch (sp/chan :buf 3)
        rs (sp/onto-chan ch [:a :b :c])]

    (t/is (p/promise? rs))
    #?(:clj
       (do
         (p/join rs)
         (t/is (= :a (sp/poll ch)))
         (t/is (= :b (sp/poll ch)))
         (t/is (= :c (sp/poll ch)))
         (t/is (nil? (sp/poll ch)))
         (t/is (sp/closed? ch)))
       :cljs
       (t/async done
         (->> rs
              (p/fnly (fn [v c]
                        (t/is (nil? c))
                        (t/is (= :a (sp/poll ch)))
                        (t/is (= :b (sp/poll ch)))
                        (t/is (= :c (sp/poll ch)))
                        (t/is (nil? (sp/poll ch)))
                        (t/is (sp/closed? ch))
                        (done))))))))

#?(:clj
   (defn- task-signaling-executor
     "An executor delegating to the cached executor that counts
     down `done` when each submitted task finishes. Used to observe
     task completion rather than thread death, which pooled threads
     (the fallback where virtual threads are unavailable) do not
     provide."
     [done]
     (let [delegate (px/resolve-executor :cached)
           finish   (fn [f]
                      (fn []
                        (try (f)
                             (finally (.countDown done)))))]
       (reify
         pt/IExecutor
         (-exec! [_ f]
           (px/exec delegate (finish f))
           nil)
         (-run! [_ f]
           (px/run delegate (finish f)))
         (-submit! [_ f]
           (px/submit delegate (finish f)))))))

(defn- innermost-cause
  [e]
  #?(:clj (loop [e e]
            (if (instance? java.util.concurrent.ExecutionException e)
              (recur (ex-cause e))
              e))
     :cljs e))

(t/deftest pipe-propagates-source-error
  (let [ch1  (sp/chan :buf 2)
        ch2  (sp/chan :buf 2)
        boom (ex-info "pipe-boom" {:code 1})]
    (sp/pipe ch1 ch2)
    (sp/offer ch1 :a)
    (sp/close ch1 boom)
    #?(:clj
       (do
         (t/is (= :a (sp/take! ch2 2000 ::timeout)))
         (px/sleep 200)
         (let [cause (try (sp/poll ch2)
                          (catch clojure.lang.ExceptionInfo e e))]
           (t/is (identical? boom cause))
           (t/is (= {:code 1} (ex-data cause))))
         (t/is (sp/closed? ch2)))
       :cljs
       (t/async done
         (->> (sp/take ch2)
              (p/mcat (fn [v]
                        (t/is (= :a v))
                        (sp/take ch2)))
              (p/fnly (fn [_ c]
                          (t/is (= "pipe-boom" (ex-message c)))
                          (t/is (sp/closed? ch2))
                          (done))))
         nil))))

(t/deftest mult-propagates-source-error
  (let [src  (sp/chan :buf 2)
        dest (sp/chan :buf 2)
        boom (ex-info "mult-boom" {:code 2})
        m    (sp/mult* src)]
    (sp/tap m dest)
    #?(:clj
       (do
         (sp/>! src :a)
         (t/is (= :a (sp/take! dest 2000 ::timeout)))
         (sp/close src boom)
         (px/sleep 200)
         (let [cause (try (sp/poll dest)
                          (catch clojure.lang.ExceptionInfo e e))]
           (t/is (identical? boom cause))
           (t/is (= {:code 2} (ex-data cause))))
         (t/is (sp/closed? dest)))
       :cljs
       (t/async done
         (->> (sp/put src :a)
              (p/mcat (fn [_] (sp/take dest)))
              (p/mcat (fn [v]
                        (t/is (= :a v))
                        (sp/close src (ex-info "mult-boom" {}))
                        (p/delay 50)))
              (p/mcat (fn [_] (sp/take dest)))
              (p/fnly (fn [_ c]
                          (t/is (= "mult-boom" (ex-message c)))
                          (t/is (sp/closed? dest))
                          (done))))
         nil))))

(t/deftest onto-chan-propagates-failure
  (let [ch (sp/chan :buf 3)
        rs (sp/onto-chan ch [:a nil :b])]
    #?(:clj
       (do
         (t/is (= :a (sp/take! ch 2000 ::timeout)))
         (t/is (= "Can't put nil on channel" (ex-message (innermost-cause (p/await (sp/take ch) 2000 ::timeout)))))
         (t/is (sp/closed? ch))
         (t/is (= "Can't put nil on channel" (ex-message (innermost-cause (p/await rs 2000 ::timeout))))))
       :cljs
       (t/async done
         (p/handle rs (fn [_ c]
                        (t/is (= "Can't put nil on channel" (ex-message c)))
                        (t/is (= :a (sp/poll ch)))
                        (let [cause (try (sp/poll ch)
                                         (catch :default e e))]
                          (t/is (= "Can't put nil on channel" (ex-message cause))))
                        (t/is (sp/closed? ch))
                        (done)))
         nil))))

(t/deftest onto-chan-failure-without-close-rejects-and-stays-open
  (let [ch (sp/chan :buf 3)
        rs (sp/onto-chan ch [:a nil :b] false)]
    #?(:clj
       (do
         (t/is (= :a (sp/take! ch 2000 ::timeout)))
         (t/is (= "Can't put nil on channel" (ex-message (innermost-cause (p/await rs 2000 ::timeout)))))
         (t/is (false? (sp/closed? ch)))
         (t/is (nil? (sp/poll ch)))
         (t/is (true? (sp/offer ch :fresh)))
         (t/is (= :fresh (sp/poll ch))))
       :cljs
       (t/async done
         (p/handle rs (fn [_ c]
                        (t/is (= "Can't put nil on channel" (ex-message c)))
                        (t/is (false? (sp/closed? ch)))
                        (t/is (= :a (sp/poll ch)))
                        (t/is (nil? (sp/poll ch)))
                        (t/is (true? (sp/offer ch :fresh)))
                        (t/is (= :fresh (sp/poll ch)))
                        (done)))
         nil))))

#?(:clj
   (t/deftest onto-chan-initial-seq-failure-propagates
     (let [coll (reify clojure.lang.Seqable
                  (seq [_] (throw (ex-info "seq-boom" {}))))
           ch   (sp/chan :buf 3)
           rs   (sp/onto-chan ch coll)]
       (t/is (= "seq-boom" (ex-message (innermost-cause (p/await rs 2000 ::timeout)))))
       (t/is (sp/closed? ch))
       (let [cause (try (sp/poll ch)
                        (catch clojure.lang.ExceptionInfo e e))]
         (t/is (= "seq-boom" (ex-message cause)))))))

#?(:clj
   (t/deftest onto-chan-collection-throwing-execution-exception-keeps-identity
     (let [ee   (java.util.concurrent.ExecutionException. (ex-info "inner" {}))
           coll (map (fn [_] (throw ee)) [:x])
           ch   (sp/chan :buf 3)
           rs   (sp/onto-chan ch coll)]
       (t/is (identical? ee (ex-cause (p/await rs 2000 ::timeout))))
       (t/is (sp/closed? ch))
       (let [cause (try (sp/poll ch)
                        (catch java.util.concurrent.ExecutionException e e))]
         (t/is (identical? ee cause))))))

#?(:clj
   (t/deftest pipe-propagates-wrapper-causes-identically
     (doseq [cause [(java.util.concurrent.CompletionException. (ex-info "wrapped" {}))
                    (java.util.concurrent.ExecutionException. (ex-info "wrapped" {}))]]
       (let [ch1 (sp/chan :buf 2)
             ch2 (sp/chan :buf 2)]
         (sp/pipe ch1 ch2)
         (sp/offer ch1 :a)
         (sp/close ch1 cause)
         (t/is (= :a (sp/take! ch2 2000 ::timeout)))
         (px/sleep 200)
         (let [thrown (try (sp/poll ch2)
                           (catch Throwable t t))]
           (t/is (identical? cause thrown))
           (t/is (sp/closed? ch2)))))))

#?(:clj
   (t/deftest onto-chan-put-failure-keeps-identity
     (doseq [[sync? close?] [[true true] [false false]]]
       (let [ee            (java.util.concurrent.ExecutionException. (ex-info "put-inner" {}))
             closed-cause  (atom nil)
             closed-flag   (atom false)
             port          (reify
                             pt/IWriteChannel
                             (-put [_ _val handler]
                               (if sync?
                                 (throw ee)
                                 (do (when-let [f (pt/-commit handler)]
                                       (f false ee))
                                     nil)))
                             pt/ICloseable
                             (-closed? [_] @closed-flag)
                             (-close [_] (reset! closed-flag true))
                             (-close [_ cause]
                               (reset! closed-flag true)
                               (reset! closed-cause cause)))
             rs            (sp/onto-chan port [:x] close?)]
         (t/is (identical? ee (ex-cause (p/await rs 2000 ::timeout))))
         (if close?
           (t/is (identical? ee @closed-cause))
           (t/is (false? @closed-flag)))))))

#?(:clj
   (t/deftest merge-propagates-observed-source-cause
     (let [a       (sp/chan :buf 2)
           b       (sp/chan :buf 2)
           out     (sp/merge [a b])
           cause-b (ex-info "b-boom" {:code 9})]
       (sp/close b cause-b)
       (px/sleep 300)
       (let [thrown (try (sp/poll out)
                         (catch clojure.lang.ExceptionInfo e e))]
         (t/is (identical? cause-b thrown)))
       (t/is (sp/closed? out))
       (sp/close a (ex-info "late-a" {})))))

#?(:clj
   (t/deftest pipe-write-failure-is-not-replaced-by-source-cause
     (let [ee            (java.util.concurrent.ExecutionException. (ex-info "write-inner" {}))
           closed-cause  (atom nil)
           closed-flag   (atom false)
           dest          (reify
                           pt/IWriteChannel
                           (-put [_ _val _handler] (throw ee))
                           pt/ICloseable
                           (-closed? [_] @closed-flag)
                           (-close [_] (reset! closed-flag true))
                           (-close [_ cause]
                             (reset! closed-flag true)
                             (reset! closed-cause cause)))
           src           (sp/chan :buf 2)]
       (sp/pipe src dest)
       (sp/offer src :a)
       (sp/close src (ex-info "source-boom" {}))
       (px/sleep 300)
       (t/is (identical? ee @closed-cause)))))

#?(:clj
   (t/deftest onto-chan-put-rejected-completion-keeps-identity
     (let [inner        (ex-info "inner" {})
           ee           (java.util.concurrent.ExecutionException. inner)
           ce           (java.util.concurrent.CompletionException. ee)
           closed-cause (atom nil)
           port         (reify
                          pt/IWriteChannel
                          (-put [_ _val handler]
                            (when-let [f (pt/-commit handler)]
                              (f false ce))
                            nil)
                          pt/ICloseable
                          (-closed? [_] (some? @closed-cause))
                          (-close [_] nil)
                          (-close [_ cause] (reset! closed-cause cause)))
           rs           (sp/onto-chan port [:x] true)]
       (t/is (identical? ee (ex-cause (p/await rs 2000 ::timeout))))
       (t/is (identical? ce @closed-cause)))))

#?(:clj
   (t/deftest pipe-stops-after-destination-returns-false
     (let [attempts (atom 0)
           dest     (reify
                      pt/IWriteChannel
                      (-put [_ _val handler]
                        (swap! attempts inc)
                        (when-let [f (pt/-commit handler)]
                          (f false))
                        nil)
                      pt/ICloseable
                      (-closed? [_] false)
                      (-close [_] nil)
                      (-close [_ _cause] nil))
           src      (sp/chan :buf 2)]
       (sp/pipe src dest)
       (sp/offer src :a)
       (sp/offer src :b)
       (px/sleep 300)
       (t/is (= 1 @attempts))
       (t/is (= :b (sp/poll src))))))

#?(:clj
   (t/deftest mult-sync-put-failure-keeps-identity
     (let [ee           (java.util.concurrent.ExecutionException. (ex-info "tap-inner" {}))
           closed-cause (atom nil)
           dest         (reify
                          pt/IWriteChannel
                          (-put [_ _val _handler] (throw ee))
                          pt/ICloseable
                          (-closed? [_] (some? @closed-cause))
                          (-close [_] nil)
                          (-close [_ cause] (reset! closed-cause cause)))
           src          (sp/chan :buf 2)
           m            (sp/mult* src)]
       (sp/tap m dest)
       (sp/offer src :a)
       (px/sleep 300)
       (t/is (identical? ee @closed-cause)))))

#?(:clj
   (t/deftest merge-internal-alts-transports-selected-cause
     (let [a       (sp/chan :buf 2)
           b       (sp/chan :buf 2)
           cause-a (ex-info "a-boom" {})
           cause-b (ex-info "b-boom" {})
           failure (atom nil)]
       (sp/close a cause-a)
       (sp/close b cause-b)
       (try (p/join (#'sp/alts*-internal [b a] {:priority true} failure))
            (catch Throwable _))
       (t/is (identical? b (:port @failure)))
       (t/is (identical? cause-b (:cause @failure))))))

#?(:clj
   (t/deftest completed-put-preserves-interrupt-and-outcome
     (doseq [cause [nil (java.util.concurrent.CompletionException.
                         (ex-info "put-failed" {}))]]
       (let [observed (promise)
             port     (reify pt/IWriteChannel
                        (-put [_ _ handler]
                          (when-let [f (pt/-commit handler)]
                            (if cause (f false cause) (f true)))
                          (.interrupt (Thread/currentThread))
                          nil))
             thread   (Thread.
                       (fn []
                         (try
                           (let [outcome (#'sp/blocking-put-result port :x)]
                             (deliver observed [outcome (.isInterrupted (Thread/currentThread))]))
                           (catch Throwable e
                             (deliver observed e)))))]
         (.setDaemon thread true)
         (.start thread)
         (let [[outcome interrupted?] (deref observed 2000 [::timeout false])]
           (if cause
             (t/is (identical? cause (:error outcome)))
             (t/is (= {:result true} outcome)))
           (t/is interrupted?))))))

#?(:clj
   (t/deftest asynchronously-rejected-put-preserves-raw-cause
     (let [cause    (java.util.concurrent.CompletionException. (ex-info "put-failed" {}))
           callback (promise)
           observed (promise)
           port     (reify pt/IWriteChannel
                      (-put [_ _ handler]
                        (deliver callback (pt/-commit handler))
                        nil))
           thread   (Thread. (fn [] (deliver observed (#'sp/blocking-put-result port :x))))]
       (.setDaemon thread true)
       (.start thread)
       (let [f (deref callback 2000 nil)]
         (t/is (some? f))
         (when f (f false cause)))
       (t/is (identical? cause (:error (deref observed 2000 ::timeout)))))))

#?(:clj
   (t/deftest onto-chan-completed-put-with-interrupt
     (doseq [close? [true false]]
       (let [values (atom [])
             closed (atom [])
             port   (reify
                      pt/IWriteChannel
                      (-put [_ value handler]
                        (swap! values conj value)
                        (when-let [f (pt/-commit handler)]
                          (f true))
                        (.interrupt (Thread/currentThread))
                        nil)
                      pt/ICloseable
                      (-closed? [_] (boolean (seq @closed)))
                      (-close [_] (swap! closed conj :normal))
                      (-close [_ cause] (swap! closed conj cause)))
             result (sp/onto-chan port [:a :b] close?)]
         (t/is (nil? (p/await result 2000 ::timeout)))
         (t/is (= [:a :b] @values))
         (t/is (= (if close? [:normal] []) @closed))))))

#?(:clj
   (t/deftest onto-chan-put-interrupted-close-or-not
     (doseq [close? [true false]]
       (let [started      (java.util.concurrent.CountDownLatch. 1)
             closed-latch (java.util.concurrent.CountDownLatch. 1)
             closed-cause (atom nil)
             closed-flag  (atom false)
             put-thread   (atom nil)
             port         (reify
                            pt/IWriteChannel
                            (-put [_ _val _handler]
                              (reset! put-thread (Thread/currentThread))
                              (.countDown started)
                              nil)
                            pt/ICloseable
                            (-closed? [_] @closed-flag)
                            (-close [_]
                              (reset! closed-flag true)
                              (.countDown closed-latch))
                            (-close [_ cause]
                              (reset! closed-flag true)
                              (reset! closed-cause cause)
                              (.countDown closed-latch)))
             rs           (sp/onto-chan port [:x] close?)]
         (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
         (.interrupt ^Thread @put-thread)
         (let [v (p/await rs 2000 ::timeout)]
           (t/is (instance? InterruptedException (innermost-cause v))))
         (if close?
           (do (t/is (.await closed-latch 2 java.util.concurrent.TimeUnit/SECONDS))
               (t/is (instance? InterruptedException @closed-cause))
               (t/is (identical? @closed-cause
                                 (innermost-cause (p/await rs 2000 ::timeout)))))
           (t/is (false? @closed-flag)))))))

#?(:clj
   (t/deftest pipe-put-interrupted-closes-destination
     (doseq [close? [true false]]
       (let [started      (java.util.concurrent.CountDownLatch. 1)
             closed-latch (java.util.concurrent.CountDownLatch. 1)
             task-done    (java.util.concurrent.CountDownLatch. 1)
             closed-cause (atom nil)
             closed-flag  (atom false)
             put-thread   (atom nil)
             ;; Signal completion of the loop task itself, not the
             ;; death of its thread: on executors that reuse threads
             ;; (the :cached fallback used where virtual threads are
             ;; unavailable) the thread stays alive after the task
             ;; ends.
             signaling-executor
             (task-signaling-executor task-done)
             dest         (reify
                            pt/IWriteChannel
                            (-put [_ _val _handler]
                              (reset! put-thread (Thread/currentThread))
                              (.countDown started)
                              nil)
                            pt/ICloseable
                            (-closed? [_] @closed-flag)
                            (-close [_]
                              (reset! closed-flag true)
                              (.countDown closed-latch))
                            (-close [_ cause]
                              (reset! closed-flag true)
                              (reset! closed-cause cause)
                              (.countDown closed-latch)))
             src          (sp/chan :buf 2)]
         (binding [sp/*executor* signaling-executor]
           (sp/pipe src dest close?))
         (sp/offer src :a)
         (t/is (.await started 2 java.util.concurrent.TimeUnit/SECONDS))
         (.interrupt ^Thread @put-thread)
         (if close?
           (do (t/is (.await closed-latch 2 java.util.concurrent.TimeUnit/SECONDS))
               (t/is (instance? InterruptedException @closed-cause)))
           (do (t/is (.await task-done 2 java.util.concurrent.TimeUnit/SECONDS))
               (t/is (false? @closed-flag))))))))

(t/deftest operations-with-mult
  (let [mch (sp/mult)]
    #?(:clj
       (try
         (let [ch2 (sp/chan :buf 1)
               ch3 (sp/chan :buf 1)]
           (sp/offer mch :a)
           (px/sleep 200)
           (sp/tap mch ch2)
           (sp/tap mch ch3)
           (sp/>! mch :b)
           (t/is (= :b (sp/<! ch2)))
           (t/is (= :b (sp/<! ch3)))
           )
         (finally
           (sp/close mch)))
       :cljs
       (t/async done
         (let [ch2 (sp/chan :buf 1)
               ch3 (sp/chan :buf 1)]
           (sp/offer mch :a)
           (sp/tap mch ch2)
           (sp/tap mch ch3)
           (->> (sp/put mch :b)
                (p/mcat #(p/delay 200))
                (p/fnly (fn [v c]
                          (t/is (= :b (sp/poll ch2)))
                          (t/is (= :b (sp/poll ch3)))))
                (p/fnly done)))))))


#?(:clj
   (t/deftest merge-propagates-source-error
     (let [ch1 (sp/chan :buf 2)
           ch2 (sp/chan :buf 2)
           boom (ex-info "merge-boom" {:code 3})
           out (sp/merge [ch1 ch2])]
       (sp/offer ch1 :a)
       (sp/close ch1 boom)
       (t/is (= :a (sp/take! out 2000 ::timeout)))
       (px/sleep 200)
       (let [cause (try (sp/poll out)
                        (catch clojure.lang.ExceptionInfo e e))]
         (t/is (identical? boom cause))
         (t/is (= {:code 3} (ex-data cause))))
       (t/is (sp/closed? out)))))

#?(:clj
   (t/deftest merge-operation
     (let [ch1 (sp/chan :buf 2)
           ch2 (sp/chan :buf 2)
           ch3 (sp/merge [ch1 ch2])
           res (p/vthread (p/await ch3) (into #{} #?(:bb (chan/chan->seq ch3)
                                                     :clj ch3)))]

       (sp/offer ch1 :a)
       (sp/offer ch2 :b)
       (sp/close ch1)
       (sp/close ch2)
       (t/is (= #{:a :b} @res)))))
