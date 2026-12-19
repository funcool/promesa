(ns promesa.tests.main
  (:require
   [clojure.test :as t]
   [promesa.tests.core-test]
   [promesa.tests.exec-csp-test]
   [promesa.tests.exec-csp-buffers-test]
   #?@(:clj [[promesa.tests.exec-test]
             [promesa.tests.exec-bulkhead-test]
             [promesa.tests.exec-bulkhead-v2-test]]
       :cljs [[promesa.tests.promise-scheduling-test]
              [promesa.tests.test-main-exec-error-fixture]])))

#?(:cljs
   (do
     (enable-console-print!)
     (defn -main
       [& _args]
       (if (aget (.-env js/process) "PROMESA_EXEC_ERROR_CHILD")
         ;; The node-script runner does not support node-test's --test filter.
         (t/run-tests 'promesa.tests.test-main-exec-error-fixture)
         (t/run-tests
          'promesa.tests.core-test
          'promesa.tests.exec-csp-test
          'promesa.tests.exec-csp-buffers-test
          'promesa.tests.promise-scheduling-test)))
     (set! *main-cli-fn* -main))
   :clj
   (defn -main
     [& _args]
     (let [{:keys [fail error]} (t/run-all-tests #"^promesa.tests.*")]
       (if (pos? (+ fail error))
         (System/exit 1)
         (System/exit 0)))))

#?(:cljs
   (defmethod t/report [:cljs.test/default :end-run-tests]
     [m]
     (if (t/successful? m)
       (set! (.-exitCode js/process) 0)
       (set! (.-exitCode js/process) 1))))
