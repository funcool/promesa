(ns promesa.tests.main-reporter-fixture
  (:require
   [cljs.test :as t :refer-macros [deftest is]]
   [promesa.tests.main]))

(deftest reporter-outcome
  (case (aget js/process.argv 2)
    "success" (is true)
    "failure" (is false "intentional failure")
    "error" (throw (js/Error. "intentional error"))
    (throw (js/Error. "expected success, failure or error argument"))))

(defn main []
  (t/run-tests 'promesa.tests.main-reporter-fixture))
