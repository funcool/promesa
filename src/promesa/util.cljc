;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.util
  (:refer-clojure :exclude [with-open])
  (:require [promesa.protocols :as pt]
            #?(:cljs [promesa.impl.promise :as pimpl]))
  #?(:clj
     (:import
      java.lang.reflect.Method
      java.util.concurrent.CancellationException
      java.util.concurrent.CompletionException
      java.util.concurrent.CompletionStage
      java.util.concurrent.ExecutionException
      java.util.concurrent.TimeUnit
      java.util.concurrent.TimeoutException
      java.util.concurrent.locks.ReentrantLock)))

#?(:clj (set! *warn-on-reflection* true))

#?(:bb
   (defn ->Supplier [f]
     (reify java.util.function.Supplier
       (get [_] (f))))
   :clj
   (deftype Supplier [f]
     java.util.function.Supplier
     (get [_] (f))))

#?(:bb
   (defn ->Callable [f]
     (reify java.util.concurrent.Callable
       (call [_] (f))))
   :clj
   (do
     ;; Named CallableFn (not Callable) because the simple name Callable
     ;; is already imported into every namespace by Clojure itself.
     (deftype CallableFn [f]
       java.util.concurrent.Callable
       (call [_] (f)))
     (defn ->Callable [f]
       (CallableFn. f))))

#?(:bb
   (defn ->Function [f]
     (reify java.util.function.Function
       (apply [_ v]
         (f v))))
   :clj
   (deftype Function [f]
     java.util.function.Function
     (apply [_ v]
       (f v))))

#?(:clj
   (def f-identity (->Function identity)))

#?(:clj
   (defn unwrap-completion-stage
     {:no-doc true}
     [it]
     (.thenCompose ^CompletionStage it
                   ^java.util.function.Function f-identity)))

#?(:clj
   (defn completion-exception?
     {:no-doc true}
     [e]
     (instance? CompletionException e)))

#?(:clj
   (defn execution-exception?
     {:no-doc true}
     [e]
     (instance? ExecutionException e)))

#?(:clj
   (defn cancellation-exception?
     {:no-doc true}
     [e]
     (instance? CancellationException e)))

#?(:clj
   (defn timeout-exception?
     {:no-doc true}
     [e]
     (instance? TimeoutException e)))

#?(:clj
   (defn unwrap-exception
     "Unwrap CompletionException or ExecutionException"
     [cause]
     (if (or (instance? CompletionException cause)
             (instance? ExecutionException cause))
       (or (ex-cause cause) cause)
       cause)))

#?(:bb
   (defn ->Function2 [f]
     (reify java.util.function.BiFunction
       (apply [_ r e]
         (f r (unwrap-exception e)))))
   :clj
   (deftype Function2 [f]
     java.util.function.BiFunction
     (apply [_ r e]
       (f r (unwrap-exception e)))))

#?(:bb
   (defn ->Consumer2 [f]
     (reify java.util.function.BiConsumer
       (accept [_ r e]
         (f r (unwrap-exception e)))))
   :clj
   (deftype Consumer2 [f]
     java.util.function.BiConsumer
     (accept [_ r e]
       (f r (unwrap-exception e)))))

(defn handler
  "Create a handler, mainly for combine two separate functions
  into a single callbale."
  [fv fc]
  (fn [v c]
    (if c (fc c) (fv v))))

#?(:clj
   (defn has-method?
     {:no-doc true}
     [klass name]
     (let [methods (into #{}
                         (map (fn [method] (.getName ^Method method)))
                         (.getDeclaredMethods ^Class klass))]
       (contains? methods name))))

#?(:clj
   (defn class-exists?
     {:no-doc true}
     [name]
     (try
       (Class/forName ^String name)
       true
       (catch ClassNotFoundException _
         false))))

#?(:clj
   (defn can-eval?
     {:no-doc true}
     [expr]
     (try (eval expr) true
          (catch Throwable _ false))))

#?(:clj
   (defmacro with-compile-cond
     ([cond then]
      (if (eval cond) then nil))
     ([cond then else]
      (if (eval cond) then else))))

(defn maybe-deref
  {:no-doc true}
  [o]
  (if (delay? o)
    (deref o)
    o))

(defn mutex
  {:no-doc true}
  []
  #?(:clj
     (let [m (ReentrantLock.)]
       (reify
         pt/ILock
         (-lock [_] (.lock m))
         (-unlock [_] (.unlock m))))
     :cljs
     (reify
       pt/ILock
       (-lock [_])
       (-unlock [_]))))


(defn try*
  {:no-doc true}
  [f on-error]
  (try (f) (catch #?(:clj Throwable :cljs :default) e (on-error e))))

;; http://clj-me.cgrand.net/2013/09/11/macros-closures-and-unexpected-object-retention/
;; Explains the use of ^:once metadata

(defmacro ignoring
  [& exprs]
  `(try* (^:once fn* [] ~@exprs) (constantly nil)))

(defmacro try!
  [& exprs]
  `(try* (^:once fn* [] ~@exprs) identity))

(defn close
  ([o]
   (pt/-close o))
  ([o reason]
   (pt/-close o reason)))

(defn close!
  {:deprecated "12.0.0"}
  [& params]
  (apply close params))

#?(:clj
   (extend-protocol pt/ICloseable
     java.util.concurrent.ExecutorService
     (-closed? [it]
       (.isTerminated it))
     (-close [it]
       (let [interrupted (volatile! false)]
         (loop [terminated? ^Boolean (.isTerminated it)]
           (when-not terminated?
             (.shutdown it)
             (let [terminated?
                   (try
                     (.awaitTermination it 1 TimeUnit/DAYS)
                     (catch InterruptedException cause
                       (when-not @interrupted
                         (vreset! interrupted true)
                         (.shutdownNow it))
                       terminated?))]
               (recur ^Boolean terminated?))))

           (when @interrupted
             (let [thread (Thread/currentThread)]
               (.interrupt thread)))))

     java.lang.AutoCloseable
     (-closed? [_]
       (throw (IllegalArgumentException. "not implemented")))
     (-close [it]
       (.close ^java.lang.AutoCloseable it))))

(defmacro with-open
  [bindings & body]
  {:pre [(vector? bindings)
         (even? (count bindings))
         (pos? (count bindings))]}

  (when (:ns &env)
    (throw (ex-info "cljs not supported on with-dispatch! macro" {})))

  (reduce (fn [acc bindings]
            `(let ~(vec bindings)
               (try
                 ~acc
                 (finally
                   (let [target# ~(first bindings)]
                     (if (instance? java.lang.AutoCloseable target#)
                       (.close ^java.lang.AutoCloseable target#)
                       (pt/-close target#)))))))
          `(do ~@body)
          (reverse (partition 2 bindings))))

(defonce ^:private unhandled-rejection-handler-atom
  (atom nil))

(defn set-unhandled-rejection-handler!
  "Sets (or resets, with `nil`) a global handler invoked with
  `(cause promise)` when a promise rejects and no rejection handler was
  attached to it by the time its callbacks drain. Returns the previous
  handler.

  ClojureScript only: on the JVM there is no equivalent mechanism
  (`CompletableFuture` captures exceptions into the future itself
  instead of letting them escape to any thread or event), so there
  the handler is stored but never invoked."
  [handler]
  (let [previous @unhandled-rejection-handler-atom]
    (reset! unhandled-rejection-handler-atom handler)
    #?(:cljs (pimpl/setUnhandledRejectionHandler handler))
    previous))

(defn unhandled-rejection-handler
  "Returns the current unhandled rejection handler, if any."
  []
  @unhandled-rejection-handler-atom)
