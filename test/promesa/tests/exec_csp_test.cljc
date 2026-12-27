(ns promesa.tests.exec-csp-test
  (:require
   [clojure.test :as t]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp]
   #?(:clj [promesa.exec.csp.channel :as chan])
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

#?(:bb nil
   :default
   (t/deftest metadata-views-share-channel-state
     (let [ch    (sp/chan)
           view  (with-meta ch {:name :view})
           cause (ex-info "channel failed" {})]
       (try
         (let [put (sp/put ch :from-original)]
           (t/is (p/pending? put))
           (t/is (= :from-original (sp/poll view))))
         (sp/close view cause)
         (t/is (sp/closed? ch))
         (t/is (identical? cause
                           (try
                             (sp/poll ch)
                             (catch #?(:clj Throwable :cljs :default) e e))))
         (finally
           (sp/close ch)
           (sp/close view))))))

#?(:bb nil
   :clj
   (t/deftest channel-seq-preserves-false
     (let [ch (sp/chan :buf 3)]
       (doseq [v [1 false 2]]
         (sp/offer ch v))
       (sp/close ch)
       (t/is (= [1 false 2] (vec (seq ch)))))))

#?(:clj
   (t/deftest interrupted-channel-waits-withdraw-unmatched-operations
     (let [ch (sp/chan)]
       (try
         (doseq [[block verify]
                 [[#(sp/put! ch :abandoned) #(nil? (sp/poll ch))]
                  [#(sp/>! ch :abandoned) #(nil? (sp/poll ch))]
                  [#(sp/take! ch) #(false? (sp/offer ch :unclaimed))]
                  [#(sp/<! ch) #(false? (sp/offer ch :unclaimed))]
                  [#(sp/alts! [ch]) #(false? (sp/offer ch :unclaimed))]]]
           (let [result
                 (p/thread
                   (.interrupt (Thread/currentThread))
                   (try
                     (block)
                     (catch InterruptedException _ ::interrupted)
                     (finally (Thread/interrupted))))]
             (t/is (= ::interrupted (deref result 2000 ::timeout)))
              (t/is (verify))))
          (finally
            (sp/close ch))))))

#?(:clj
   (t/deftest interrupted-alts-withdraws-put-to-full-buffer
     (let [ch (sp/chan :buf 1)]
       (try
         (t/is (true? (sp/offer ch :buffered)))
         (let [result
               (p/thread
                 ;; alts! registers the put before joining the selection.
                 (.interrupt (Thread/currentThread))
                 (try
                   (sp/alts! [[ch :abandoned]])
                   (catch InterruptedException _ ::interrupted)
                   (finally (Thread/interrupted))))]
           (t/is (= ::interrupted (deref result 2000 ::timeout)))
           (t/is (= :buffered (sp/poll ch)))
           (t/is (nil? (sp/poll ch))))
         (finally
           (sp/close ch))))))

(t/deftest rejected-callback-dispatch-does-not-lose-channel-operations
  (let [executor
        (reify pt/IExecutor
          (-exec! [_ _]
            (throw (ex-info "callback dispatch rejected" {}))))

        ch
        (sp/chan :exc executor)

        buffered
        (sp/chan :buf 1 :exc executor)]
    (let [reader (sp/take ch)]
      (t/is (true? (sp/offer ch :delivered)))
      (t/is (= :delivered (p/extract reader ::pending))))
    (let [writer (sp/put ch :delivered)]
      (t/is (= :delivered (sp/poll ch)))
      (t/is (true? (p/extract writer ::pending))))
    (let [reader (sp/take ch)]
      (sp/close ch)
      (t/is (nil? (p/extract reader ::pending))))
    (let [reader (sp/take buffered)]
      (t/is (true? (sp/offer buffered :delivered)))
      (t/is (= :delivered (p/extract reader ::pending))))
    (sp/offer buffered :first)
    (let [writer (sp/put buffered :second)]
      (t/is (= :first (sp/poll buffered)))
      (t/is (true? (p/extract writer ::pending)))
      (t/is (= :second (sp/poll buffered))))
    (sp/close buffered)))

#?(:clj
   (t/deftest thread-result-channels-close-after-success
     (doseq [[value start]
             [[nil #(sp/go-chan nil)]
              [false #(sp/go-chan false)]
              [nil #(sp/thread-chan nil)]
              [false #(sp/thread-chan false)]]]
       (let [ch (start)]
         (try
           (when (some? value)
             (t/is (= value (deref (sp/take ch) 2000 ::timeout))))
           (t/is (nil? (deref (sp/take ch) 2000 ::timeout)))
           (t/is (sp/closed? ch))
           (finally
             (sp/close ch)))))))

(t/deftest transducer-completes-once-after-close-and-drain
  (let [xf
        (fn [rf]
          (fn
            ([acc] (rf (rf acc :completed)))
            ([acc v] (rf acc v))))

        ch
        (sp/chan :buf 2 :xf xf)]
    (sp/offer ch :input)
    (sp/close ch)
    (t/is (= :input (sp/poll ch)))
    (t/is (= :completed (sp/poll ch)))
    (t/is (nil? (sp/poll ch)))))

(t/deftest close-can-deliver-false-from-transducer-completion
  (let [executor
        (reify pt/IExecutor (-exec! [_ f] (f)))

        xf
        (fn [rf]
          (fn
            ([acc] (rf (rf acc false)))
            ([acc v] (rf acc v))))

        ch
        (sp/chan :buf 1 :xf xf :exc executor)

        reader
        (sp/take ch)]
    (sp/close ch)
    (t/is (false? (p/extract reader ::pending)))
    (t/is (nil? (sp/poll ch)))))

(t/deftest transducer-completion-failure-is-the-close-cause
  (let [cause (ex-info "completion failed" {})
        xf
        (fn [rf]
          (fn
            ([_acc] (throw cause))
            ([acc v] (rf acc v))))

        ch
        (sp/chan :buf 1 :xf xf)]
    (sp/offer ch :input)
    (sp/close ch)
    (t/is (= :input (sp/poll ch)))
    (t/is (identical? cause
                     (try
                       (sp/poll ch)
                       (catch #?(:clj Throwable :cljs :default) e e))))))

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

(t/deftest alts-does-not-rendezvous-with-itself
  (doseq [read-first? [true false]
          external-reader? [true false]]
    (let [executor
          (reify pt/IExecutor (-exec! [_ f] (f)))

          ch
          (sp/chan :exc executor)

          write
          [ch :selected]

          ports
          (if read-first? [ch write] [write ch])

          result
          (sp/alts ports :priority true)]
      (try
        (t/is (p/pending? result))
        (if external-reader?
          (t/is (= :selected (sp/poll ch)))
          (t/is (true? (sp/offer ch :external))))
        (let [expected (if external-reader? [true ch] [:external ch])]
          (t/is (= expected (p/extract result ::pending))))
        (finally
          (sp/close ch))))))

#?(:clj
   (t/deftest concurrent-selections-match-on-one-channel
     (letfn [(gated-write [ch ^java.util.concurrent.CountDownLatch gate]
               (reify pt/IWriteChannel
                 (-put [_ val handler]
                   (.countDown gate)
                   (when-not (.await gate 2 java.util.concurrent.TimeUnit/SECONDS)
                     (throw (ex-info "Other selection did not register its read" {})))
                   (pt/-put ch val handler))))]
       (loop [remaining 256]
         (when (pos? remaining)
           (let [a       (sp/chan)
                 b       (sp/chan)
                 gate    (java.util.concurrent.CountDownLatch. 2)
                 a-write (gated-write a gate)
                 b-write (gated-write b gate)
                 left
                 (p/thread (sp/alts! [a [b-write :left]] :priority true))

                 right
                 (p/thread (sp/alts! [b [a-write :right]] :priority true))

                 results
                 [(deref left 2000 ::timeout) (deref right 2000 ::timeout)]]
             (when (t/is (contains? #{[[true b-write] [:left b]]
                                      [[:right a] [true a-write]]}
                                    results))
               (sp/close a)
               (sp/close b)
               (recur (dec remaining)))))))))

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
   (t/deftest onto-chan-interrupted-copy-does-not-leave-a-pending-put
     (let [ch (sp/chan)
           items
           (lazy-seq
             (.interrupt (Thread/currentThread))
             (list :abandoned))]
       (try
         (let [copy (sp/onto-chan ch items false)]
           (t/is (instance? InterruptedException
                            (innermost-cause (p/await copy 2000 ::timeout))))
           (t/is (false? (sp/closed? ch)))
           (t/is (nil? (sp/poll ch))))
         (finally
           (sp/close ch))))))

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
   (t/deftest watch-channel-close
     (let [ch     (sp/chan)
           view   #?(:bb ch :clj (with-meta ch {:view true}))
           active (p/deferred)
           removed (p/deferred)
           late    (p/deferred)
           unwatch (chan/watch-close view active)]
       ((chan/watch-close ch removed))
       (sp/close ch)
       (t/is (nil? (deref active 2000 ::timeout)))
       (t/is (p/pending? removed))
       ((chan/watch-close view late))
       (t/is (nil? (deref late 2000 ::timeout)))
       (unwatch))))

#?(:clj
   (t/deftest close-result-channel-refuses-pending-puts
     (doseq [close-first? [false true]]
       (let [[ch discard] (chan/result-channel (px/resolve-executor :vthread))
             writer       (sp/put ch :abandoned)]
         (when close-first?
           (sp/close ch)
           (t/is (p/pending? writer)))
         (discard)
         (t/is (false? (deref writer 2000 ::timeout)))
         (t/is (sp/closed? ch))
         (t/is (nil? (sp/poll ch)))
         (t/is (false? (sp/offer ch :too-late)))))))

#?(:clj
   (t/deftest pipeline-preserves-false-inputs-and-outputs
     (doseq [[items expected]
             [[[false :next] [false :next]]
              [[:to-false :next] [false :next]]]]
       (let [in  (sp/chan :buf 2)
             out (sp/chan :buf 2)]
         (try
           (doseq [item items]
             (sp/offer in item))
           (sp/close in)
           (sp/pipeline :n 1 :in in :out out
                        :f (fn [v result]
                             (sp/>! result (if (= :to-false v) false v))
                             (sp/close result)))
           (t/is (= expected
                    [(deref (sp/take out) 2000 ::timeout)
                     (deref (sp/take out) 2000 ::timeout)]))
           (t/is (nil? (deref (sp/take out) 2000 ::timeout)))
           (finally
             (sp/close in)
             (sp/close out)))))))

#?(:clj
   (t/deftest merge-stops-after-destination-rejects-a-value
     (let [task (promise)
           executor
           (reify pt/IExecutor
             (-exec! [_ f] (f))
             (-submit! [_ f]
               (deliver task f)
               (p/deferred)))

           src
           (sp/chan :buf 2)

           out
           (binding [sp/*executor* executor]
             (sp/merge [src]))]
       (sp/offer src :first)
       (sp/offer src :second)
       (sp/close src)
       (sp/close out)
       ((deref task 2000 (constantly ::timeout)))
       (t/is (= :second (sp/poll src))))))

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

#?(:clj
   (defn- observed-pipeline-port
     [ch {:keys [reading writing]}]
     (reify
       pt/IReadChannel
       (-take [_ handler]
         (pt/-take ch handler)
         (when reading (deliver reading true)))

       pt/IWriteChannel
       (-put [_ value handler]
         (pt/-put ch value handler)
         (when writing (deliver writing true)))

       pt/ICloseable
       (-closed? [_] (sp/closed? ch))
       (-close [_] (sp/close ch))
       (-close [_ cause] (sp/close ch cause)))))

#?(:clj
   (t/deftest pipeline-completes-only-after-delivery-to-output
     (doseq [close? [true false]
             buffered? [true false]]
       (let [in      (sp/chan :buf 1)
             out     (if buffered? (sp/chan :buf 1) (sp/chan))
             writing (promise)]
         (sp/offer in :value)
         (sp/close in)
         (let [done
               (sp/pipeline :n 1 :in in :close? close?
                            :out (observed-pipeline-port out {:writing writing})
                            :f (fn [value result-ch]
                                 (sp/put! result-ch value)
                                 (sp/close result-ch)))]
           (try
             (t/is (true? (deref writing 2000 ::timeout)))
             (if buffered?
               (t/is (nil? (deref done 2000 ::timeout)))
               (t/is (= ::pending (deref done 100 ::pending))))
             (t/is (= :value (deref (sp/take out) 2000 ::timeout)))
             (t/is (nil? (deref done 2000 ::timeout)))
             (t/is (= close? (sp/closed? out)))
             (finally
               (sp/close out))))))))

#?(:clj
   (t/deftest pipeline-releases-a-blocked-worker-when-another-fails
     (let [in        (sp/chan :buf 2)
           out       (sp/chan)
           cause     (ex-info "worker failed" {})
           writing   (promise)
           waiting   (promise)
           failed-ch (promise)
           fail-now  (promise)
           exited    (promise)]
       (sp/offer in :produce)
       (sp/offer in :fail)
       (sp/close in)
       (let [done
             (sp/pipeline :n 2 :in in
                          :out (observed-pipeline-port out {:writing writing})
                          :f (fn [value result-ch]
                               (if (= value :produce)
                                 (let [accepted (volatile! ::unfinished)]
                                   (try
                                     (sp/put! result-ch :first)
                                     (let [put (sp/put result-ch :blocked)]
                                       (deliver waiting [result-ch put])
                                       (vreset! accepted (p/join put)))
                                     (finally
                                       (sp/close result-ch)
                                       (deliver exited @accepted))))
                                 (do
                                   (deliver failed-ch result-ch)
                                   (deref fail-now 2000 ::timeout)
                                   (throw cause)))))]
         (try
           (t/is (true? (deref writing 2000 ::timeout)))
           (let [[_ put] (deref waiting 2000 nil)]
             (t/is (and put (p/pending? put))))
           (deliver fail-now true)
           (t/is (nil? (deref done 2000 ::timeout)))
           (t/is (false? (deref exited 2000 ::timeout)))
           (t/is (identical? cause
                             (try (sp/poll out)
                                  (catch Throwable error error))))
           (finally
             (deliver fail-now true)
             (when-let [[result-ch put] (deref waiting 0 nil)]
               (p/cancel put)
               (sp/close result-ch))
             (when-let [result-ch (deref failed-ch 0 nil)]
               (sp/close result-ch))
             (sp/close out)
             (p/cancel (sp/take out))))))))

#?(:clj
   (t/deftest pipeline-preserves-error-notification-and-close-options
     (doseq [close? [true false]
             custom? [true false]]
       (let [in       (sp/chan :buf 1)
             out      (sp/chan)
             cause    (java.util.concurrent.CompletionException. (ex-info "worker failed" {}))
             reported (promise)]
         (sp/offer in :fail)
         (sp/close in)
         (let [done
               (sp/pipeline :n 1 :in in :out out :close? close?
                            :exh (when custom? #(deliver reported [%1 %2]))
                            :f (fn [_ result-ch]
                                 (try
                                   (throw cause)
                                   (finally (sp/close result-ch)))))]
           (try
             (t/is (nil? (deref done 2000 ::timeout)))
             (t/is (= (or close? (not custom?)) (sp/closed? out)))
             (if custom?
               (let [[port error] (deref reported 2000 nil)]
                 (t/is (identical? out port))
                 (t/is (identical? cause error)))
               (t/is (identical? cause
                                 (try (sp/poll out)
                                      (catch Throwable error error)))))
             (finally
               (sp/close out))))))))

#?(:clj
   (t/deftest pipeline-stops-a-pending-write-when-output-closes
     (let [in      (sp/chan :buf 1)
           out     (sp/chan)
           writing (promise)]
       (sp/offer in :value)
       (let [out-port (observed-pipeline-port out {:writing writing})
             watch    chan/watch-close]
         ;; Observe the put on the wrapper, but watch the actual channel close.
         (with-redefs [chan/watch-close (fn [_ signal] (watch out signal))]
           (let [done
                 (sp/pipeline :n 1 :in in :out out-port
                              :f (fn [value result-ch]
                                   (sp/put! result-ch value)
                                   (sp/close result-ch)))]
             (try
               (t/is (true? (deref writing 2000 ::timeout)))
               (sp/close out)
               (t/is (nil? (deref done 2000 ::timeout)))
               (t/is (nil? (sp/poll out)))
               (t/is (false? (sp/closed? in)))
               (t/is (true? (sp/offer in :unclaimed)))
               (t/is (= :unclaimed (sp/poll in)))
               (finally
                 (sp/close in)
                 (sp/close out)))))))))

#?(:clj
   (t/deftest pipeline-stops-an-idle-input-when-output-closes
     (doseq [closed-before-start? [false true]]
       (let [in      (if closed-before-start? (sp/chan :buf 1) (sp/chan))
             out     (sp/chan)
             reading (promise)
             cause   (ex-info "consumer closed output" {})]
         (when closed-before-start?
           (sp/offer in :already-buffered)
           (sp/close out cause))
         (let [done
               (sp/pipeline :n 1 :in (observed-pipeline-port in {:reading reading}) :out out
                            :f (fn [_ result-ch] (sp/close result-ch)))]
           (try
             (when-not closed-before-start?
               (t/is (true? (deref reading 2000 ::timeout)))
               (sp/close out cause))
             (t/is (nil? (deref done 2000 ::timeout)))
             (t/is (identical? cause (chan/channel-error out)))
             (t/is (false? (sp/closed? in)))
             (if closed-before-start?
               (t/is (= :already-buffered (sp/poll in)))
               (t/is (false? (sp/offer in :unclaimed))))
             (finally
               (sp/close in)
               (sp/close out))))))))

#?(:clj
   (t/deftest pipeline-notifies-failure-before-waiting-for-other-workers
     (let [in       (sp/chan :buf 2)
           out      (sp/chan)
           waiting  (promise)
           release  (promise)
           reported (promise)
           cause    (ex-info "worker failed" {})]
       (sp/offer in :wait)
       (sp/offer in :fail)
       (sp/close in)
       (let [done
             (sp/pipeline :n 2 :in in :out out
                          :exh (fn [_ error]
                                 (deliver reported error)
                                 (deliver release true))
                          :f (fn [value result-ch]
                               (try
                                 (if (= value :wait)
                                   (do (deliver waiting true)
                                       (deref release 5000 ::timeout))
                                   (when (true? (deref waiting 2000 ::timeout))
                                     (throw cause)))
                                 (finally (sp/close result-ch)))))]
         (try
           (t/is (identical? cause (deref reported 1000 ::pending)))
           (t/is (nil? (deref done 2000 ::timeout)))
           (finally
             (deliver release true)
             (sp/close out)))))))

#?(:clj
   (t/deftest pipeline-notifies-a-worker-failure-after-output-closes
     (let [in       (sp/chan :buf 1)
           out      (sp/chan)
           started  (promise)
           release  (promise)
           reported (promise)
           cause    (ex-info "worker failed" {})
           external (ex-info "consumer closed output" {})]
       (sp/offer in :value)
       (sp/close in)
       (let [done
             (sp/pipeline :n 1 :in in :out out
                          :exh (fn [_ error] (deliver reported error))
                          :f (fn [_ result-ch]
                               (try
                                 (deliver started true)
                                 (deref release 5000 ::timeout)
                                 (throw cause)
                                 (finally (sp/close result-ch)))))]
         (try
           (t/is (true? (deref started 2000 ::timeout)))
           (sp/close out external)
           (deliver release true)
           (t/is (nil? (deref done 2000 ::timeout)))
           (t/is (identical? cause (deref reported 0 ::missing)))
           (t/is (identical? external (chan/channel-error out)))
           (finally
             (deliver release true)
             (sp/close out)))))))

#?(:clj
   (t/deftest pipeline-output-close-does-not-depend-on-callback-executor
     (let [in      (sp/chan)
           out     (sp/chan)
           reading (promise)
           inline
           (reify pt/IExecutor
             (-exec! [_ f] (f))
             (-submit! [_ f] (p/resolved (f))))

           done
           (binding [sp/*executor* inline]
             (sp/pipeline :n 1 :in (observed-pipeline-port in {:reading reading}) :out out
                          :f (fn [_ result-ch] (sp/close result-ch))))]
       (try
         (t/is (true? (deref reading 2000 ::timeout)))
         (sp/close out)
         (t/is (nil? (deref done 1000 ::pending)))
         (t/is (false? (sp/closed? in)))
         (finally
           (sp/close in)
           (sp/close out))))))

#?(:clj
   (t/deftest pipeline-drains-results-in-input-order
     (let [in              (sp/chan :buf 2)
           out             (sp/chan :buf 2)
           second-produced (promise)]
       (sp/offer in false)
       (sp/offer in :second)
       (sp/close in)
       (let [done
             (sp/pipeline :n 2 :in in :out out
                          :f (fn [value result-ch]
                               (if (false? value)
                                 (do
                                   (sp/put! result-ch (deref second-produced 2000 ::timeout))
                                   (sp/close result-ch))
                                 (do
                                   (sp/put result-ch value)
                                   (sp/close result-ch)
                                   (deliver second-produced false)))))]
         (try
           (t/is (nil? (deref done 2000 ::timeout)))
           (t/is (= [false :second nil] (repeatedly 3 #(sp/poll out))))
           (finally
             (sp/close out)))))))

#?(:clj
   (t/deftest pipeline-handles-stage-dispatch-rejection
     (let [in    (sp/chan)
           out   (sp/chan)
           cause (ex-info "pipeline executor rejected a stage" {})
           executor
           (reify pt/IExecutor
             (-exec! [_ _] (throw cause))
             (-submit! [_ _] (throw cause)))]
       (with-redefs [px/default-thread-executor (delay executor)]
         (let [done
               (sp/pipeline :typ :thread :n 1 :in in :out out
                            :f (fn [_ result-ch] (sp/close result-ch)))]
           (try
             (t/is (nil? (deref done 2000 ::timeout)))
             (t/is (identical? cause (chan/channel-error out)))
             (t/is (false? (sp/closed? in)))
             (finally
               (sp/close in)
               (sp/close out))))))))

#?(:clj
   (t/deftest pipeline-reports-the-original-cause-of-a-transfer-failure
     (doseq [fail-read? [true false]]
       (let [in    (sp/chan :buf 1)
             out   (sp/chan)
             cause (java.util.concurrent.ExecutionException. (ex-info "transfer failed" {}))
             port
             (if fail-read?
               out
               (reify
                 pt/IReadChannel
                 (-take [_ handler] (pt/-take out handler))

                 pt/IWriteChannel
                 (-put [_ _ _] (throw cause))

                 pt/ICloseable
                 (-closed? [_] (sp/closed? out))
                 (-close [_] (sp/close out))
                 (-close [_ error] (sp/close out error))))]
         (if fail-read?
           (sp/close in cause)
           (sp/offer in :value))
         (let [done
               (sp/pipeline :n 1 :in in :out port
                            :f (fn [value result-ch]
                                 (sp/put! result-ch value)
                                 (sp/close result-ch)))]
           (try
             (t/is (nil? (deref done 2000 ::timeout)))
             (t/is (identical? cause (chan/channel-error out)))
             (finally
               (sp/close in)
               (sp/close out))))))))
