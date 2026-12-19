(ns promesa.tests.test-main-exec-error-fixture
  (:require [clojure.test :as t]
            [promesa.tests.exec-error-fixture :as fixture]))

;; Only test-main loads this wrapper; node-test runs the check through core-test.
(t/deftest isolated-exec-rejection
  (t/async done
    (fixture/check-rejection done)))
