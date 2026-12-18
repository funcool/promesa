(ns promesa.tests.promise-scheduling-test
  (:require
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp :as sp]
   [promesa.protocols :as pt]
   [promesa.util :as pu]))

(t/deftest timer-cleanup-does-not-hide-unhandled-rejections
  (t/async done
    (let [events (atom [])
          scheduled-cause (js/Error. "scheduled")
          channel-cause (js/Error. "channel")
          put-cause (js/Error. "put")
          ch (sp/chan)
          failing-port (reify pt/IWriteChannel
                         (-put [_ _ handler]
                           (when-let [complete (pt/-commit handler)]
                             (complete false put-cause))))
          _ (sp/close ch channel-cause)
          _ (pu/set-unhandled-rejection-handler!
             (fn [cause promise] (swap! events conj [cause promise])))
          scheduled (px/schedule 0 #(throw scheduled-cause))
          take-result (sp/take ch 1000)
          put-result (sp/put failing-port :value 1000)
          handled-take (sp/take ch 1000)
          handled (px/schedule 0 #(throw (js/Error. "handled")))
          cancelled (px/schedule 1000 #(throw (js/Error. "cancelled timer ran")))]
      (p/catch handled (constantly nil))
      (p/catch handled-take (constantly nil))
      (p/cancel cancelled)
      (js/setTimeout
       (fn []
         (try
           (t/is (= 3 (count @events)))
           (t/is (some #(and (identical? scheduled-cause (first %))
                             (identical? scheduled (second %))) @events))
           (t/is (some #(and (identical? channel-cause (first %))
                             (identical? take-result (second %))) @events))
           (t/is (some #(and (identical? put-cause (first %))
                             (identical? put-result (second %))) @events))
           (finally
             (pu/set-unhandled-rejection-handler! nil)
             (done))))
       60)
      nil)))

(t/deftest pending-promise-callbacks-run-after-settlement-returns
  (t/async done
    (let [resolved (p/deferred)
          rejected (p/deferred)
          calls (atom [])
          callbacks (p/all [(p/then resolved #(swap! calls conj [:resolved %]))
                            (p/catch rejected #(swap! calls conj [:rejected %]))])]
      (p/resolve resolved :value)
      (p/reject rejected :cause)
      (t/is (p/resolved? resolved))
      (t/is (p/rejected? rejected))
      (t/is (empty? @calls))
      (swap! calls conj :returned)
      (p/handle callbacks
                (fn [_ cause]
                  (t/is (nil? cause))
                  (t/is (= [:returned [:resolved :value] [:rejected :cause]] @calls))
                  (done))))))

(t/deftest late-handler-keeps-its-place-after-settlement
  (t/async done
    (let [source (p/deferred)
          calls (atom [])
          early (p/then source
                        (fn [_]
                          (swap! calls conj :early)
                          (throw (js/Error. "early"))))]
      (p/catch early (constantly nil))
      (p/resolve source :value)
      (swap! calls conj :returned)
      (.then (js/Promise.resolve nil) #(swap! calls conj :barrier))
      (p/handle (p/then source
                        (fn [value]
                          (swap! calls conj :late)
                          value))
                (fn [value cause]
                  (t/is (nil? cause))
                  (t/is (= :value value))
                  (t/is (= [:returned :early :barrier :late] @calls))
                  (done))))))

(t/deftest deep-pending-promise-chain-settles
  (t/async done
    (let [head (p/deferred)
          depth 20000
          tail (reduce (fn [promise _] (p/then promise inc)) head (range depth))]
      (try
        (p/resolve head 0)
        (p/handle tail
                  (fn [value cause]
                    (t/is (nil? cause))
                    (t/is (= depth value))
                    (done)))
        (catch :default error
          (t/is false (str "Resolving the chain threw " error))
          (done))))))
