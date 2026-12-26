;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns ^:no-doc promesa.impl
  "Implementation of promise protocols."
  (:require
   [clojure.core :as c]
   [promesa.protocols :as pt]
   [promesa.util :as pu]
   [promesa.exec :as exec]
   #?(:cljs [promesa.impl.promise :as impl]))

  #?(:clj
     (:import
      java.time.Duration
      java.util.concurrent.CompletableFuture
      java.util.concurrent.CompletionException
      java.util.concurrent.CompletionStage
      java.util.concurrent.ExecutionException
      java.util.concurrent.Executor
      java.util.concurrent.Future
      java.util.concurrent.TimeUnit
      java.util.concurrent.TimeoutException
      java.util.function.BiConsumer
      java.util.function.BiFunction
      java.util.function.Function
      java.util.function.Supplier)))

;; --- Global Constants

#?(:clj (set! *warn-on-reflection* true))

(defn promise?
  "Return true if `v` is a promise instance."
  [v]
  #?(:clj
     (or (instance? CompletionStage v)
         (satisfies? pt/IPromise v))

     :cljs
     (or (impl/isThenable v)
         (satisfies? pt/IPromise v))))

(defn deferred?
  "Return true if `v` is a deferred instance."
  [v]
  (satisfies? pt/ICompletable v))

(defn resolved
  [v]
  #?(:cljs (impl/resolved v)
     :clj (CompletableFuture/completedFuture v)))

(defn rejected
  [v]
  #?(:cljs (impl/rejected v)
     :clj (let [p (CompletableFuture.)]
            (.completeExceptionally ^CompletableFuture p v)
            p)))

(defn coerce
  [v]
  #?(:clj
     (if (promise? v)
       v
       (resolved v))
     :cljs
     (impl/coerce v)))

#?(:cljs
   (defn- all-promise
     "Honor explicit promise factories, while assimilating thenables
     that would otherwise be wrapped by the default factory."
     [v]
     (if (or (implements? pt/IPromiseFactory v)
             (some? (aget pt/-promise (goog/typeOf v))))
       (pt/-promise v)
       (impl/create v))))

#?(:clj
   (defn- all-in-order
     [promises]
     (let [outcomes
           (mapv #(pt/-hmap % vector) promises)

           result
           (CompletableFuture.)

           append-outcome
           (fn [values [value cause]]
             (if cause
               ;; Publish the original cause and stop consuming outcomes.
               (do
                 (.completeExceptionally result cause)
                 nil)
               (conj values value)))]
       ;; Observe all inputs before traversing the prefix. Only the next
       ;; outcome links to the aggregate; pending suffix inputs do not
       ;; retain a rejected aggregate.
       (-> (reduce (fn [prefix outcome]
                     (pt/-mcat prefix
                               (fn [values]
                                 (if (nil? values)
                                   (resolved nil)
                                   (pt/-fmap outcome #(append-outcome values %))))))
                   (resolved [])
                   outcomes)
           (pt/-hmap (fn [values cause]
                       (cond
                         cause (.completeExceptionally result cause)
                         (some? values) (.complete result values)))))
       result)))

(defn all
  [promises & {:keys [fail-fast fail-in-order]
               :or   {fail-fast false fail-in-order false}}]
  #?(:cljs (let [promises (into-array (map all-promise promises))]
             (pt/-fmap (if fail-in-order
                         (impl/allInOrder promises)
                         (impl/all promises fail-fast))
                       vec))
     :clj (let [promises (vec (map pt/-promise promises))]
             (cond
               fail-in-order
               (all-in-order promises)

               fail-fast
               (let [result    (CompletableFuture.)
                     results   (object-array (count promises))
                     remaining (atom (count promises))
                     failed    (atom false)]
                 (if (zero? (count promises))
                   (.complete ^CompletableFuture result [])
                   (doseq [[idx p] (map-indexed vector promises)]
                     (pt/-hmap p (fn [v cause]
                                   (if cause
                                     (when (compare-and-set! failed false true)
                                       (.completeExceptionally ^CompletableFuture result cause))
                                     (aset ^objects results idx v))
                                   (when (and (zero? (swap! remaining dec))
                                              (compare-and-set! failed false true))
                                     (.complete ^CompletableFuture result (vec results)))))))
                 result)

               :else
               (-> (CompletableFuture/allOf (into-array CompletableFuture promises))
                   (pt/-fmap (fn [_] (mapv pt/-extract promises))))))))

(defn race
  [promises]
  #?(:cljs (impl/race (into-array (map pt/-promise promises)))
     :clj (CompletableFuture/anyOf (into-array CompletableFuture (map pt/-promise promises)))))

;; --- Promise Impl

(defn deferred
  []
  #?(:clj (CompletableFuture.)
     :cljs (impl/deferred)))

#?(:cljs
   (defn extend-promise!
     [t]
     (extend-type t
       pt/IPromiseFactory
       (-promise [p] (impl/create p)))))


#?(:cljs (extend-promise! js/Promise))

#?(:cljs
   (extend-type impl/PromiseImpl
     pt/IPromiseFactory
     (-promise [p] p)

     pt/IPromise
     (-fmap
       ([it f] (.fmap it #(f %)))
       ([it f e] (.fmap it #(f %))))

     (-mcat
       ([it f] (.fbind it #(f %)))
       ([it f executor] (.fbind it #(f %))))

     (-hmap
       ([it f] (.fmap it #(f % nil) #(f nil %)))
       ([it f e] (.fmap it #(f % nil) #(f nil %))))

     (-merr
       ([it f] (.fbind it pt/-promise #(f %)))
       ([it f e] (.fbind it pt/-promise #(f %))))

     (-fnly
       ([it f]
        (let [d (impl/deferred)]
          (.handle it (fn [v c]
                        (if (.isRejected it)
                          (do (try (f nil c)
                                   (catch :default _ignored))
                              (.reject d c))
                          (try (f v nil)
                               (.resolve d v)
                               (catch :default e
                                 (.reject d e))))))
          d))
       ([it f executor]
        (pt/-fnly it f)))

     (-then
       ([it f] (.then it #(f %)))
       ([it f executor] (.then it #(f %))))

     pt/ICompletable
     (-resolve! [it v]
       (.resolve ^js it v))
     (-reject! [it v]
       (.reject ^js it v))

     pt/ICancellable
     (-cancel! [it]
       (.cancel it))
     (-cancelled? [it]
       (.isCancelled it))

     cljs.core/IDeref
     (-deref [it]
       (let [value (unchecked-get it "value")]
         (if (.isRejected it)
           (throw value)
           value)))

     pt/IState
     (-extract
       ([it]
        (unchecked-get it "value"))
       ([it default]
        (if (.isPending it)
          default
          (unchecked-get it "value"))))

     (-resolved? [it]
       (.isResolved it))

     (-rejected? [it]
       (.isRejected it))

     (-pending? [it]
       (.isPending it))))

(defn- unwrap
  ([v]
   (if (promise? v)
     (pt/-mcat v unwrap)
     (pt/-promise v)))
  ([v executor]
   (if (promise? v)
     (pt/-mcat v unwrap executor)
     (pt/-promise v))))

#?(:clj
   (extend-protocol pt/IPromise
     CompletionStage
     (-fmap
       ([it f]
        (.thenApply ^CompletionStage it
                    ^Function (pu/->Function f)))

       ([it f executor]
        (.thenApplyAsync ^CompletionStage it
                         ^Function (pu/->Function f)
                         ^Executor (exec/resolve-executor executor))))

     (-mcat
       ([it f]
        (.thenCompose ^CompletionStage it
                      ^Function (pu/->Function f)))

       ([it f executor]
        (.thenComposeAsync ^CompletionStage it
                           ^Function (pu/->Function f)
                           ^Executor (exec/resolve-executor executor))))

     (-hmap
       ([it f]
        (.handle ^CompletionStage it
                 ^BiFunction (pu/->Function2 f)))

       ([it f executor]
        (.handleAsync ^CompletionStage it
                      ^BiFunction (pu/->Function2 f)
                      ^Executor (exec/resolve-executor executor))))

     (-merr
       ([it f]
        (-> ^CompletionStage it
            (.handle ^BiFunction (pu/->Function2 #(if %2 (f %2) it)))
            (.thenCompose ^Function pu/f-identity)))

       ([it f executor]
        (-> ^CompletionStage it
            (.handleAsync ^BiFunction (pu/->Function2 #(if %2 (f %2) it))
                          ^Executor (exec/resolve-executor executor))
            (.thenCompose ^Function pu/f-identity))))

     (-then
       ([it f]
        (pt/-mcat it (fn [v] (unwrap (f v)))))

       ([it f executor]
        (pt/-mcat it (fn [v] (unwrap (f v) executor)) executor)))

     (-fnly
       ([it f]
        (.whenComplete ^CompletionStage it
                       ^BiConsumer (pu/->Consumer2 f)))

       ([it f executor]
        (.whenCompleteAsync ^CompletionStage it
                            ^BiConsumer (pu/->Consumer2 f)
                            ^Executor (exec/resolve-executor executor))))

     ))

#?(:clj
   (extend-type Future
     pt/ICancellable
     (-cancel! [it]
       (.cancel it false))
     (-cancelled? [it]
       (.isCancelled it))

     pt/IAbortable
     (-abort [it]
       (.cancel it true))))

#?(:clj
   (extend-type CompletableFuture
     pt/ICancellable
     (-cancel! [it]
       (.cancel it false))
     (-cancelled? [it]
       (.isCancelled it))

     pt/IAbortable
     (-abort [it]
       ;; Do not inherit Future's implementation: CompletableFuture ignores the interrupt flag.
       (throw (ex-info "Resource does not support interruptive cancellation"
                       {:resource-type (type it)})))

     pt/ICompletable
     (-resolve! [f v] (.complete f v))
     (-reject! [f v] (.completeExceptionally f v))

     pt/IState
     (-extract
       ([it]
        (try
          (.getNow it nil)
          (catch ExecutionException e
            (.getCause e))
          (catch CompletionException e
            (.getCause e))))
       ([it default]
        (try
          (.getNow it default)
          (catch ExecutionException e
            (.getCause e))
          (catch CompletionException e
            (.getCause e)))))

     (-resolved? [it]
       (and (.isDone it)
            (not (.isCompletedExceptionally it))))

     (-rejected? [it]
       (and (.isDone it)
            (.isCompletedExceptionally it)))

     (-pending? [it]
       (not (.isDone it)))))

;; NOTE: still implement for backward compatibility, but is replaced
;; with IJoinable protocol internally
#?(:clj
   (extend-protocol pt/IAwaitable
     CompletableFuture
     (-await!
       ([it]
        (.get ^CompletableFuture it))
       ([it duration]
        (let [timeout (if (instance? Duration duration)
                        (.toMillis ^Duration duration)
                        (int duration))]
          (.get ^CompletableFuture it ^long timeout TimeUnit/MILLISECONDS))))

     CompletionStage
     (-await!
       ([it]
        (pt/-await! (.toCompletableFuture ^CompletionStage it)))
       ([it duration]
        (pt/-await! (.toCompletableFuture ^CompletionStage it) duration)))

     ;; The slow path, forward IAwaitable protocol calls to the
     ;; IJoinable protocol as default implementation.
     Object
     (-await!
       ([it]
        (if (satisfies? pt/IJoinable it)
          (pt/-join it)
          (throw (IllegalArgumentException. "IJoinable protocol not implemented"))))
       ([it duration]
        (if (satisfies? pt/IJoinable it)
          (pt/-join it duration)
          (throw (IllegalArgumentException. "IJoinable protocol not implemented")))))))

#?(:clj
   (extend-protocol pt/IJoinable
     Object
     (-join
       ([it]
        (if (satisfies? pt/IAwaitable it)
          (pt/-await! it)
          (throw (IllegalArgumentException. "protocol not implemented"))))
       ([it duration]
        (if (satisfies? pt/IAwaitable it)
          (pt/-await! it duration)
          (throw (IllegalArgumentException. "protocol not implemented")))))

     CompletableFuture
     (-join
       ([it] (.get ^CompletableFuture it))
       ([it duration]
        (let [timeout (if (instance? Duration duration)
                        (.toMillis ^Duration duration)
                        (long duration))]
          (.get ^CompletableFuture it ^long timeout TimeUnit/MILLISECONDS))))

     CompletionStage
     (-join
       ([it] (pt/-join (.toCompletableFuture ^CompletionStage it)))
       ([it duration] (pt/-join (.toCompletableFuture ^CompletionStage it) duration)))))

;; --- Promise Factory

;; This code is responsible of coercing the incoming value to a valid
;; promise type. In some cases we will receive a valid promise object,
;; in this case we return it as is. This is useful when you want to
;; `then` or `map` over a plain value that can be o can not be a
;; promise object

#?(:clj
   (extend-protocol pt/IPromiseFactory
     CompletionStage
     (-promise [cs] cs)

     Throwable
     (-promise [e]
       (rejected e))

     Object
     (-promise [v]
       (resolved v))

     nil
     (-promise [v]
       (resolved v)))

   :cljs
   (extend-protocol pt/IPromiseFactory
     js/Error
     (-promise [e]
       (rejected e))

     default
     (-promise [v]
       (resolved v))))

;; --- Pretty printing

(defn promise->str
  [p]
  "#<js/Promise[~]>")

#?(:cljs
   (extend-type js/Promise
     IPrintWithWriter
     (-pr-writer [p writer opts]
       (-write writer "#<js/Promise[~]>"))))

#?(:cljs
   (extend-type impl/PromiseImpl
     IPrintWithWriter
     (-pr-writer [p writer opts]
       (-write writer (str "#<Promise["
                           (cond
                             (pt/-pending? p)   "pending"
                             (pt/-cancelled? p) "cancelled"
                             (pt/-rejected? p)  "rejected"
                             :else              "resolved")
                           ":" (hash p)
                           "]>")))))
