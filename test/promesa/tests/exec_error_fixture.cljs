(ns promesa.tests.exec-error-fixture
  (:require [clojure.test :as t]
            [promesa.exec :as px]))

;; Shared by node-test and test-main so the subprocess runs only this check.
(defn check-rejection [done]
  (let [cause (js/Error. "async exec")
        called (atom false)
        timeout (js/setTimeout
                 (fn []
                   (t/is false "No unhandled rejection observed")
                   (done))
                 2000)
        handler (fn [error _]
                  (js/clearTimeout timeout)
                  (t/is @called)
                  (t/is (identical? cause error))
                  (when (and @called (identical? cause error))
                    (println "PROMESA_EXEC_ERROR_OBSERVED"))
                  (done))]
    (.once js/process "unhandledRejection" handler)
    (t/is (nil? (px/exec #(reset! called true))))
    ;; Suppression exercises the timeout and nonzero exit in both runners.
    (t/is (nil? (px/exec #(when-not (aget (.-env js/process) "PROMESA_EXEC_ERROR_SUPPRESS")
                            (throw cause)))))
    nil))
