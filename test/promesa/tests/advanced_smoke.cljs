(ns promesa.tests.advanced-smoke
  (:require
   [promesa.core :as p]
   [promesa.util :as pu]))

(defn main
  []
  (let [cause   (js/Error. "unhandled")
        result  (atom nil)
        all-result (atom nil)
        handler (fn [c promise] (reset! result [c promise]))]
    (when-not (nil? (pu/set-unhandled-rejection-handler! handler))
      (throw (js/Error. "expected no previous handler")))
    (let [promise (p/rejected cause)
          thenable #js {:then (fn [resolve _] (resolve :all-ok))}]
      (p/handle (p/all [thenable]) (fn [values error] (reset! all-result [values error])))
      (js/setTimeout
       (fn []
         (try
           (when-not (and (identical? cause (first @result))
                          (identical? promise (second @result))
                          (= [[:all-ok] nil] @all-result)
                          (identical? handler (pu/set-unhandled-rejection-handler! nil))
                          (nil? (pu/unhandled-rejection-handler)))
             (throw (js/Error. "unhandled rejection handler mismatch")))
           (catch :default e
             (set! (.-exitCode js/process) 1)
             (.error js/console e))))
       20))))
