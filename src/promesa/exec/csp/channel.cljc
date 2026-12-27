;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns ^:no-doc promesa.exec.csp.channel
  (:refer-clojure :exclude [take])
  (:require
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp.mutable-list :as mlist]
   [promesa.protocols :as pt]
   [promesa.util :as util]))

#?(:clj (set! *warn-on-reflection* true))

(defprotocol ISelectionHandler
  (-selection-id [handler]))

(defn volatile->handler
  {:no-doc true}
  [vo]
  (let [lock    (util/mutex)
        active? (atom true)]
    (reify
      pt/ILock
      (-lock [_] (pt/-lock lock))
      (-unlock [_] (pt/-unlock lock))

      pt/IHandler
      (-active? [_] @active?)
      (-blockable? [_] false)
      (-commit [_]
        (and (compare-and-set! active? true false)
             (fn
               ([v]
                (vreset! vo [v nil]))
               ([v c]
                (vreset! vo [v c]))))))))

(defn promise->handler
  {:no-doc true}
  ([p] (promise->handler p true))
  ([p blockable?]
   (let [lock    (util/mutex)
         active? (atom true)]
     (reify
       pt/ILock
       (-lock [_] (pt/-lock lock))
       (-unlock [_] (pt/-unlock lock))

       pt/IHandler
       (-active? [_]
         (and (p/pending? p)
              (deref active?)))
       (-blockable? [_] blockable?)
       (-commit [_]
         (and (compare-and-set! active? true false)
              (fn
                ([v]
                 (when (p/pending? p)
                   (p/resolve p v)))
                ([v c]
                 (when (p/pending? p)
                   (if c
                     (p/reject p c)
                     (p/resolve p v)))))))))))

(defn commit
  "A convenience helper that locks, checks and return commited handler
  callbale given an instance of handler."
  {:no-doc true}
  [handler]
  (try
    (pt/-lock handler)
    (when (pt/-active? handler)
      (pt/-commit handler))
    (finally
      (pt/-unlock handler))))

(defn- commit-and-run
  "A convenience helper that commits handler and if success, executes
  the handler immediatelly with the provided value as first argument."
  [handler rval]
  (when-let [handler-fn (commit handler)]
    (handler-fn rval)
    true))

(defn- dispatch
  "Deliver a committed operation even if the callback executor refuses it."
  [executor f]
  (let [pending (atom true)
        task
        (px/wrap-bindings
         (fn []
           (when (compare-and-set! pending true false)
             (f))))]
    (try
      (pt/-exec! executor task)
      (catch #?(:clj Throwable :cljs :default) _
        (task)))))

(defn- selection-id
  [handler]
  (when (satisfies? ISelectionHandler handler)
    (-selection-id handler)))

(defn- commit-transfer
  [handler candidate handler-id candidate-id]
  ;; Selections can share their handlers' locks across channels. Acquire
  ;; those locks in the same order even when the roles are reversed.
  (let [[first-lock second-lock]
        (if (and handler-id candidate-id (> handler-id candidate-id))
          [candidate handler]
          [handler candidate])]
    (pt/-lock first-lock)
    (try
      (pt/-lock second-lock)
      (try
        (cond
          (not (pt/-active? handler)) ::inactive
          (pt/-active? candidate) [(pt/-commit candidate) (pt/-commit handler)])
        (finally
          (pt/-unlock second-lock)))
      (finally
        (pt/-unlock first-lock)))))

(defn- lookup-transfer
  [queue handler get-handler]
  (let [handler-id (selection-id handler)]
    (loop [skipped ()]
      (let [[match skipped]
            (if-let [entry (when (pt/-active? handler)
                             (mlist/remove-first queue))]
              (let [candidate    (get-handler entry)
                    candidate-id (selection-id candidate)]
                (if (and handler-id (= handler-id candidate-id))
                  ;; Keep sibling alternatives available to external operations.
                  [::retry (conj skipped entry)]
                  (let [result
                        (commit-transfer handler candidate handler-id candidate-id)]
                    (case result
                      ::inactive [nil (conj skipped entry)]
                      nil [::retry skipped]
                      [(conj result entry) skipped]))))
              [nil skipped])]
        (if (= ::retry match)
          (recur skipped)
          (do
            (doseq [entry skipped]
              (mlist/add-first queue entry))
            match))))))

(defn- process-pending-puts
  "This is the loop that processes the pending puts after a succesfull
  take operation (that has probably have freed a slot in the buffer)."
  [this executor puts add-fn buf]
  (loop [done? false]
    (if (or (pt/-full? buf) done?)
      done?
      (if-let [[putter val] (mlist/remove-first puts)]
        (if-let [put-fn (commit putter)]
          (let [done? (reduced? (add-fn this buf val))]
            (dispatch executor (partial put-fn true))
            (recur done?))
          (recur done?))
        done?))))

(defn- abort
  "Process all pending put handlers and execute them ignoring the values"
  [executor puts]
  (loop []
    (when-let [[putter] (mlist/remove-first puts)]
      (when-let [put-fn (commit putter)]
        (dispatch executor (partial put-fn false)))
      (recur))))

(defn- process-pending-takes
  "This is the loop that processes the pending takes after a succesfull
  put operation."
  [executor takes buf]
  (loop []
    (when (pos? (pt/-size buf))
      (when-let [taker (mlist/remove-first takes)]
        (when-let [take-fn (commit taker)]
          (dispatch executor (partial take-fn (pt/-poll buf))))
        (recur)))))

(defn- process-take-handler
  "When buffer is full or no buffer, we need to do a common task: if
  task is blockable, enqueue it and if task is not blockable we just
  cancel it."
  [takes handler]
  (if (pt/-blockable? handler)
    (mlist/add-last takes handler)
    (commit-and-run handler nil))
  nil)

(defn- process-put-handler
  "When buffer is full or no buffer, if task is blockable, enqueue it
  and if task is not blockable we just cancel it."
  [puts handler val]
  (if (pt/-blockable? handler)
    (mlist/add-last puts [handler val])
    (commit-and-run handler false))
  nil)

(defn take
  {:no-doc true}
  ([port]
   (let [d (p/deferred)]
     (pt/-take port (promise->handler d))
     d))
  ([port timeout-duration timeout-value]
   (let [d (p/deferred)
         h (promise->handler d)
         t (px/schedule timeout-duration
                        #(when-let [f (commit h)]
                           (f timeout-value)))]
     (pt/-take port h)
     #?(:cljs (.observe d (fn [_ _]
                            (p/cancel t)
                            (when (p/cancelled? d)
                              (.handle d (fn [_ _])))))
        :clj (pt/-hmap d (fn [_ _] (p/cancel t))))
     d)))

(defn put
  {:no-doc true}
  ([port val]
   (let [d (p/deferred)]
     (pt/-put port val (promise->handler d))
     d))
  ([port val timeout-duration timeout-value]
   (let [d (p/deferred)
         h (promise->handler d)
         t (px/schedule timeout-duration
                        #(when-let [f (commit h)]
                           (f timeout-value)))]
     (pt/-put port val h)
     #?(:cljs (.observe d (fn [_ _]
                            (p/cancel t)
                            (when (p/cancelled? d)
                              (.handle d (fn [_ _])))))
        :clj (pt/-hmap d (fn [_ _] (p/cancel t))))
     d)))

#?(:clj
   (defn join-operation
     {:no-doc true}
     [op]
     (try
       (p/join op)
       (catch InterruptedException cause
         (p/cancel op)
         (throw cause)))))

#?(:clj
   (defn chan->seq
     "Creates a seq that traverses channel until it is closed."
     [ch]
     (lazy-seq
       (let [val (join-operation (take ch))]
         (when (some? val)
           (cons val (chan->seq ch)))))))

(defn- retain-active
  [queue get-handler]
  (dotimes [_ (mlist/size queue)]
    (let [entry (mlist/remove-first queue)]
      (when (pt/-active? (get-handler entry))
        (mlist/add-last queue entry)))))

(defn- finish-buffer
  [ch buf add-fn completion]
  (when (and buf (= :pending @completion))
    (vreset! completion :running)
    (try
      (add-fn ch buf)
      (finally
        (vreset! completion :done)))))

(deftype Channel [takes puts error buf closed completion lock executor add-fn mdata]

  pt/ILock
  (-lock [_]
    (pt/-lock lock))
  (-unlock [_]
    (pt/-unlock lock))

  #?@(:bb []
      :cljs
      [cljs.core/IWithMeta
       (-with-meta [_ mdata] (Channel. takes puts error buf closed completion lock executor add-fn mdata))
       cljs.core/IMeta
       (-meta [_] mdata)]

      :clj
      [clojure.lang.IObj
       (meta [_] mdata)
       (withMeta [_ mdata] (Channel. takes puts error buf closed completion lock executor add-fn mdata))])

  #?@(:bb []
      :clj
      [clojure.lang.Seqable
       (seq [this] (chan->seq this))])

  pt/IChannelInternal
  (-cleanup [_]
    (retain-active takes identity)
    (retain-active puts first))

  pt/IWriteChannel
  (-put [this val handler]
    (when (nil? val)
      (throw (ex-info "Can't put nil on channel" {})))

    (pt/-lock this)
    (try
      (pt/-cleanup this)
      (if @closed
        (when-let [put-fn (commit handler)]
          (put-fn false))
        (if buf
          (if (pt/-full? buf)
            (do
              (when (pt/-active? handler)
                (process-put-handler puts handler val))
              nil)

            (when (commit-and-run handler true)
              (when (reduced? (add-fn this buf val))
                (pt/-close this))
              (process-pending-takes executor takes buf)
              nil))

          (if-let [[take-fn put-fn] (lookup-transfer takes handler identity)]
            (do
              (put-fn true)
              (dispatch executor (partial take-fn val))
              nil)
            (when (pt/-active? handler)
              (process-put-handler puts handler val)))))

      (finally
        (pt/-unlock this))))

  pt/IReadChannel
  (-take [this handler]
    (try
      (pt/-lock this)
      (pt/-cleanup this)

      (when (and @closed buf (zero? (pt/-size buf)) (mlist/empty? puts))
        (finish-buffer this buf add-fn completion))

      (if (and buf (pos? (pt/-size buf)))
        (when-let [take-fn (commit handler)]
          (let [val (pt/-poll buf)]
            (take-fn val nil))

          (let [done? (process-pending-puts this executor puts add-fn buf)]
            (when done?
              (abort executor puts)
              (when-not @closed
                (pt/-close this)))
            (when (and @closed (mlist/empty? puts))
              (finish-buffer this buf add-fn completion))
            nil))

        (if-let [[put-fn take-fn [_ val]] (lookup-transfer puts handler first)]
          (do
            (take-fn val)
            (dispatch executor (partial put-fn true))
            nil)

          (if @closed
            (when-let [take-fn (commit handler)]
              (if-some [val (some-> buf pt/-poll)]
                (take-fn val nil)
                (take-fn nil @error)))

            (when (pt/-active? handler)
              (process-take-handler takes handler)))))

      (finally
        (pt/-unlock this))))

  pt/ICloseable
  (-closed? [_] @closed)

  (-close [this] (pt/-close this nil))
  (-close [this cause]
    (pt/-lock this)
    (try
      (if (compare-and-set! closed false true)
        (try
          (vreset! error cause)
          (when (mlist/empty? puts)
            (finish-buffer this buf add-fn completion))
          (loop []
            (when-let [taker (mlist/remove-first takes)]
              (when-let [take-fn (commit taker)]
                (if-some [val (some-> buf pt/-poll)]
                  (dispatch executor #(take-fn val nil))
                  (let [cause @error]
                    (dispatch executor #(take-fn nil cause)))))
              (recur)))
          (finally
            (some-> buf pt/-close)))
        ;; A transducer can fail while completing an otherwise normal close.
        (when (and (some? cause) (nil? @error) (= :running @completion))
          (vreset! error cause)))

      (finally
        (pt/-unlock this))))

  pt/IChannelCause
  (-cause [_] @error))

(defn- add-fn
  ([b] b)
  ([b itm]
   (assert (not (nil? itm)))
   (pt/-offer b itm)
   b))

#?(:clj
   (defn channel-error
     "Return the raw cause a channel was closed with, or nil."
     {:no-doc true}
     [ch]
     (when (satisfies? pt/IChannelCause ch)
       (pt/-cause ch))))

(defn channel?
  "Returns true if `o` is a channel instance or implements
  IReadChannel or IWriteChannel protocol."
  [o]
  (or (instance? Channel o)
      (satisfies? pt/IReadChannel o)
      (satisfies? pt/IWriteChannel o)))

(defn chan?
  "Returns true if `o` is a full duplex channel."
  [o]
  (or (instance? Channel o)
      (and (satisfies? pt/IReadChannel o)
           (satisfies? pt/IWriteChannel o))))

(defn rchan?
  "Returns true if `o` is a channel that supports read operations."
  [o]
  (or (instance? Channel o)
      (satisfies? pt/IReadChannel o)))

(defn wchan?
  "Returns true if `o` is a channel that supports write operations."
  [o]
  (or (instance? Channel o)
      (satisfies? pt/IReadChannel o)))

(defn throw-uncaught
  {:no-doc true}
  [_ cause]
  #?(:clj  (px/throw-uncaught cause)
     :cljs (js/console.error cause))
  nil)

(defn close-with-exception
  "A exception handler that closes the channel with error if an error."
  [ch cause]
  (pt/-close ch cause)
  nil)

(defn chan
  [buf xf exh exc]
  (let [add-fn (if xf (xf add-fn) add-fn)
        add-fn (fn
                 ;; This arity is called on closing the channel so
                 ;; return value doen't matter.
                 ([ch buf]
                  (try
                    (add-fn buf)
                    (catch #?(:clj Throwable :cljs :default) t
                      (when-let [v (exh ch t)]
                        (pt/-offer buf v)))))
                 ([ch buf val]
                  (try
                    (add-fn buf val)
                    (catch #?(:clj Throwable :cljs :default) t
                      (when-let [v (exh ch t)]
                        (pt/-offer buf v))))))
        ]
    (Channel. (mlist/create)
              (mlist/create)
              (volatile! nil)
              buf
              (atom false)
              (volatile! :pending)
              (util/mutex)
              exc
              add-fn
              nil)))

#?(:clj
   (defn watch-close
     "Resolve a private signal on native channel close and return an unsubscribe function."
     [port signal]
     (when (instance? Channel port)
       (let [closed (.-closed ^Channel port)
             key    (Object.)]
         (add-watch closed key (fn [_ _ _ closed?]
                                 (when closed?
                                   (p/resolve signal nil))))
         (when @closed
           (p/resolve signal nil))
         #(remove-watch closed key)))))

#?(:clj
   (defn result-channel
     "Return a result channel and its owner's function to close it and refuse queued puts."
     [executor]
     (let [ch   (chan nil nil close-with-exception executor)
           puts (.-puts ^Channel ch)]
       [ch
        (fn []
          (pt/-lock ch)
          (try
            (let [pending (mlist/create)]
              ;; Detach these writes before any close callback can read them.
              (loop []
                (when-let [entry (mlist/remove-first puts)]
                  (mlist/add-last pending entry)
                  (recur)))
              (try
                (pt/-close ch)
                (finally
                  (abort executor pending))))
            (finally
              (pt/-unlock ch))))])))
