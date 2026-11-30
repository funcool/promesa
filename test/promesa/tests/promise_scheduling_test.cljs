(ns promesa.tests.promise-scheduling-test
  (:require
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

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
