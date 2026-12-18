(ns promesa.tests.main
  (:require
   [clojure.test :as t])
  #?(:clj (:require [promesa.tests.core-test]
                    [promesa.tests.exec-test]
                    [promesa.tests.exec-bulkhead-test]
                    [promesa.tests.exec-csp-test]
                    [promesa.tests.exec-csp-buffers-test]))
  #?(:cljs (:require [promesa.tests.core-test]
                     [promesa.tests.exec-csp-test]
                     [promesa.tests.exec-csp-buffers-test]
                     [promesa.tests.promise-scheduling-test])))

#?(:cljs
   (do
     (enable-console-print!)
     (set! *main-cli-fn* #(t/run-tests
                           'promesa.tests.core-test
                           'promesa.tests.exec-csp-test
                           'promesa.tests.exec-csp-buffers-test
                           'promesa.tests.promise-scheduling-test)))
   :clj
   (defn -main
     [& args]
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
