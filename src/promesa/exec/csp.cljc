;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.exec.csp
  "A core.async analogous implementation of channels that uses promises
  instead of callbacks for all operations and are intended to be used
  as-is (using blocking operations) in go-blocks backed by virtual
  threads.

  There are no macro transformations, go blocks are just alias for the
  `promesa.core/vthread` macro that launches an virtual thread.

  This code is based on the same ideas as core.async but the
  implementation is written from scratch, for make it more
  simplier (and smaller, because it does not intend to solve all the
  corner cases that core.async does right now).

  This code is implemented in CLJS for make available the channel
  abstraction to the CLJS, but the main use case for this ns is
  targeted to the JVM, where you will be able to take advantage of
  virtual threads and seamless blocking operations on channels."
  (:refer-clojure :exclude [take merge])
  (:require
   [promesa.core :as p]
   [promesa.exec :as px]
   [promesa.exec.csp.buffers :as buffers]
   [promesa.exec.csp.channel :as channel]
   [promesa.protocols :as pt]
   [promesa.util :as pu])
  #?(:clj
     (:import
      java.util.concurrent.CompletableFuture
      java.util.function.BiFunction)))

#?(:clj (set! *warn-on-reflection* true))

(def ^{:dynamic true
       :doc "A defalt executor for channel callback dispatching"}
  *executor* :vthread)

(defmacro go
  "Schedules the body to be executed asychronously, potentially using
  virtual thread if available (a normal thread will be used in other
  case, determined by *executor* dynamic var). Returns a promise
  instance that resolves with the return value when the asynchronous
  block finishes.

  Forwards dynamic bindings."
  [& body]
  (when (:ns &env)
    (throw (ex-info "cljs not supported" {})))
  `(->> (px/wrap-bindings (fn [] ~@body))
        (p/thread-call *executor*)))

(defmacro go-loop
  "A convencience helper macro that combines go + loop."
  [bindings & body]
  `(go (loop ~bindings ~@body)))

(declare offer)
(declare close)
(declare chan)

(defn- emit-thread-channel
  [executor body]
  `(let [c# (chan :buf 1)
         f# (px/wrap-bindings (^{:once true} fn* [] ~@body))]
     (->> (p/thread-call ~executor f#)
          (p/fnly (fn [v# e#]
                    (if e#
                      (close c# e#)
                      (do
                        (when (some? v#)
                          (offer c# v#))
                        (close c#))))))
     c#))

(defmacro go-chan
  "Like `go`, but returns a channel instead of a promise. The channel closes
  after delivering the single non-nil result, or closes with the failure."
  [& body]
  (emit-thread-channel `*executor* body))

(defmacro thread-chan
  "Like `go-chan`, but runs the body on `:thread`."
  [& body]
  (emit-thread-channel :thread body))

(defn chan
  "Creates a new channel instance, it optionally accepts buffer,
  transducer and error handler. If buffer is an integer, it will be
  used as initial capacity for the expanding buffer."
  [& {:keys [buf xf exh exc] :or {exh channel/close-with-exception}}]
  (assert (or (nil? buf)
              (and (int? buf) (pos? buf))
              (satisfies? pt/IBuffer buf))
          "`buf` can be nil, positive int or IBuffer instance")
  (assert (or (nil? xf) (and (fn? xf) (some? buf)))
          "xf can be nil or fn (if fn, buf should be present")

  (let [buf (if (number? buf)
              (buffers/expanding buf)
              buf)
        exc (px/resolve-executor (or exc *executor*))]
    (channel/chan buf xf exh exc)))

(defn close-with-exception
  "A channel exception handler that closes the channel with the cause
  if an exception is raised in the transducer."
  [ch cause] (channel/close-with-exception ch cause))

(defn throw-uncaught
  "A channel exception handler that throws the exception to the default
  uncaught exception handler."
  [ch cause] (channel/throw-uncaught ch cause))

(defn put
  "Schedules a put operation on the channel. Returns a promise
  instance that will resolve to: false if channel is closed, true if
  put is succeed. If channel has buffer, it will return immediatelly
  with resolved promise.

  Optionally accepts a timeout-duration and timeout-value. The
  `timeout-duration` can be a long or Duration instance measured in
  milliseconds."
  ([port val]
   (channel/put port val))
  ([port val timeout-duration]
   (channel/put port val timeout-duration nil))
  ([port val timeout-duration timeout-value]
   (channel/put port val timeout-duration timeout-value)))

#?(:clj
   (defn put!
     "A blocking version of `put`. If the wait is interrupted, withdraw the
     operation unless it has already committed."
     ([port val]
      (channel/join-operation (put port val)))
     ([port val timeout-duration]
      (put! port val timeout-duration nil))
     ([port val timeout-duration timeout-value]
      (channel/join-operation (put port val timeout-duration timeout-value)))))

#?(:clj
   (defn >!
     "A convenience alias for `put!`."
     ([port val]
      (put! port val))
     ([port val timeout-duration]
      (put! port val timeout-duration))
     ([port val timeout-duration timeout-value]
      (put! port val timeout-duration timeout-value))))

(defn take
  "Schedules a take operation on the channel. Returns a promise instance
  that will resolve to: nil if channel is closed, obj if value is
  found. If channel has non-empty buffer the take operation will
  succeed immediatelly with resolved promise.

  Optionally accepts a timeout-duration and timeout-value. The
  `timeout-duration` can be a long or Duration instance measured in
  milliseconds."
  ([port]
   (channel/take port))
  ([port timeout-duration]
   (channel/take port timeout-duration nil))
  ([port timeout-duration timeout-value]
   (channel/take port timeout-duration timeout-value)))

#?(:clj
   (defn take!
     "Blocking version of `take`. If the wait is interrupted, withdraw the
     operation unless it has already committed."
     ([port]
      (channel/join-operation (take port)))
     ([port timeout-duration]
      (take! port timeout-duration nil))
     ([port timeout-duration timeout-value]
      (channel/join-operation (take port timeout-duration timeout-value)))))

#?(:clj
   (defn <!
     "A convenience alias for `take!`."
     ([port]
      (take! port))
     ([port timeout-duration]
      (take! port timeout-duration))
     ([port timeout-duration timeout-value]
      (take! port timeout-duration timeout-value))))

#?(:clj
   (defn- join-cause
     "Strip exactly one ExecutionException layer added by the
     blocking join (.get) behind take!/put!, preserving the original
     channel-close cause identity."
     [cause]
     (if (instance? java.util.concurrent.ExecutionException cause)
       (or (.getCause ^java.util.concurrent.ExecutionException cause) cause)
       cause)))

#?(:clj
   (defn- channel-cause
     "Recover the raw close cause from the source channel when a
     blocking read failed: .get has already stripped one
     CompletionException layer at that point, so the join-cause
     fallback is only for non-channel sources."
     [channels cause]
     (or (some (fn [ch]
                 (when (and (satisfies? pt/ICloseable ch)
                            (pt/-closed? ch))
                   (channel/channel-error ch)))
               channels)
         (join-cause cause))))

#?(:clj
   (defn- blocking-put-result
     "Put a value and wait for the outcome, capturing the raw
     rejection object through a native handle callback before any
     .get translation can strip a layer from it. A synchronous throw
     from the put call itself is likewise preserved as-is, and an
     interruption of the wait itself (for example an
     InterruptedException from the wait) is also returned as an
     {:error cause} outcome so callers close the destination
     through their usual error path instead of escaping."
     [port val]
     (let [stage (try {:promise (put port val)}
                      (catch Throwable cause {:error cause}))]
       (if (:error stage)
         stage
         (let [result (.handle ^CompletableFuture (:promise stage)
                               (reify BiFunction
                                 (apply [_ v ex]
                                   (if ex {:error ex} {:result v}))))]
           (try
             (.get ^CompletableFuture result)
             (catch InterruptedException cause
               (p/cancel (:promise stage))
               {:error cause})
             (catch Throwable cause
               {:error cause})))))))

(defonce ^:private selection-counter (atom 0))

(defn- alts*-internal
  [ports {:keys [priority]} failure]
  (let [ret     (p/deferred)
        lock    (channel/promise->handler ret)
        id      (swap! selection-counter inc)
        ports   (if priority ports (shuffle ports))
        handler (fn [port]
                  (reify
                    channel/ISelectionHandler
                    (-selection-id [_] id)

                    pt/ILock
                    (-lock [_] (pt/-lock lock))
                    (-unlock [_] (pt/-unlock lock))

                    pt/IHandler
                    (-active? [_] (pt/-active? lock))
                    (-blockable? [_] (pt/-blockable? lock))
                    (-commit [_]
                      (when-let [f (pt/-commit lock)]
                        (fn
                          ([val]
                           (f [val port]))
                          ([val cause]
                           (if cause
                             (do (when failure
                                   (reset! failure {:port port :cause cause}))
                                 (f nil cause))
                             (f [val port] nil))))))))]
    (loop [ports (seq ports)]
      (when (pt/-active? lock)
        (when-let [port (first ports)]
          (if (vector? port)
            (let [[port val] port]
              (pt/-put port val (handler port)))
            (pt/-take port (handler port)))
          (recur (rest ports)))))
    ret))

(defn- alts*
  [ports opts]
  (alts*-internal ports opts nil))

(defn alts
  "Completes at most one of several operations on channel. Receives a
  vector of operations and optional keyword options.

  Supply a channel for a take, or a vector `[channel value]` for a put.
  A put and take in the same selection cannot match each other. When
  more than one operation is ready, `:priority true` chooses the first
  ready operation in input order; otherwise the order is randomized.

  Returns a promise instance that will be resolved when a single
  operation is ready to a vector [val channel] where val is return
  value of the operation and channel identifies the channel where the
  the operation is succeeded."
  [ports & {:as opts}]
  (alts* ports opts))

#?(:clj
   (defn alts!
     "A blocking variant of `alts`. If the wait is interrupted, withdraw
     the selection unless an operation has already committed."
     [ports & {:as opts}]
     (channel/join-operation (alts* ports opts))))

(defn close
  "Close the channel."
  ([port]
   (pt/-close port)
   nil)
  ([port cause]
   (pt/-close port cause)
   nil))

(defn close!
  "Close the channel."
  {:no-doc true
   :deprecated "12.0.0"}
  ([port]
   (pt/-close port)
   nil)
  ([port cause]
   (pt/-close port cause)
   nil))

(defn closed?
  "Returns true if channel is closed."
  [port]
  (pt/-closed? port))

(defn chan?
  "Returns true if `o` is instance of Channel or satisfies IChannel protocol."
  [o]
  (channel/chan? o))

(defn timeout-chan
  "Returns a channel that will be closed in the specified timeout. The
  default scheduler will be used. You can provide your own as optional
  first argument."
  ([ms]
   (let [ch (chan)]
     (px/schedule ms #(pt/-close ch))
     ch))
  ([scheduler ms]
   (let [ch (chan)]
     (px/schedule scheduler ms #(pt/-close ch))
     ch)))

(defn timeout
  "Returns a promise that will be resolved in the specified timeout. The
  default scheduler will be used."
  [ms]
  (p/delay ms nil :default))

(defn sliding-buffer
  "Create a sliding buffer instance."
  [n]
  (buffers/sliding n))

(defn dropping-buffer
  "Create a dropping buffer instance."
  [n]
  (buffers/dropping n))

(defn fixed-buffer
  "Create a fixed size buffer instance."
  [n]
  (buffers/fixed n))

(defn once-buffer
  "Create a buffer that retains its first value for repeated reads until closed."
  []
  (buffers/once))

(defn expanding-buffer
  "Create a fixed size (but expanding) buffer instance.

  This buffer is used by default if you pass an integer as buffer on
  channel constructor."
  [n]
  (buffers/expanding n))

(defn offer
  "Puts a val into channel if it's possible to do so immediately.
  Returns `true` if the operation succeeded. Never blocks."
  [port val]
  (let [o (volatile! nil)]
    (pt/-put port val (channel/volatile->handler o))
    (first @o)))

(defn offer!
  "Puts a val into channel if it's possible to do so immediately.
  Returns `true` if the operation succeeded. Never blocks.

  DEPRECATE: replaced with `offer`"
  {:deprecated "12.0.0"
   :no-doc true}
  [port val]
  (offer port val))

(defn poll
  "Takes a val from port if it's possible to do so immediatelly. Returns
  the value if succeeded, `nil` otherwise."
  [port]
  (let [o (volatile! nil)]
    (pt/-take port (channel/volatile->handler o))
    (let [[v c] (deref o)]
      (if c
        (throw c)
        v))))

(defn poll!
  "Takes a val from port if it's possible to do so immediatelly. Returns
  the value if succeeded, `nil` otherwise.

  DEPRECATE: replace with `poll`"
  {:deprecated "12.0.0"
   :no-doc true}
  [port]
  (poll port))

(defn pipe
  "Takes elements from the from channel and supplies them to the to
  channel. By default, the to channel will be closed when the from
  channel closes, but can be determined by the close?  parameter. Will
  stop consuming the from channel if the to channel closes."
  ([from to] (pipe from to true))
  ([from to close?]
   #?(:clj
       (go-loop []
         (let [read-outcome (try {:v (take! from)}
                                 (catch Throwable cause {:error (channel-cause [from] cause)}))
               outcome      (cond
                              (:error read-outcome) read-outcome
                              (nil? (:v read-outcome)) {:done true}
                               :else (let [res (blocking-put-result to (:v read-outcome))]
                                         (cond
                                           (:error res) res
                                           (:result res) {:put true}
                                           :else {:done true})))]
           (cond
             (:error outcome) (when close? (pt/-close to (:error outcome)))
             (:done outcome) (when close? (pt/-close to))
             (:put outcome) (recur))))

      :cljs
      (let [loop-p (p/loop []
                       (->> (take from)
                            (p/mcat (fn [v]
                                      (if (nil? v)
                                        (do
                                          (when close? (pt/-close to))
                                          (p/resolved nil))
                                        (->> (put to v)
                                             (p/map (fn [res]
                                                      (when res
                                                        (p/recur))))))))))]
        (p/handle loop-p (fn [_ c]
                           (when (and close? (p/rejected? loop-p))
                             (pt/-close to c))))))

   to))

(defn onto-chan
  "Puts the contents of coll into the supplied channel.

  By default the channel will be closed after the items are copied,
  but can be determined by the close? parameter. Returns a promise
  that will be resolved with `nil` once the items are copied, or
  rejected with the copying failure cause; on failure the channel is
  additionally closed with that cause when close? is true."
  ([ch coll] (onto-chan ch coll true))
  ([ch coll close?]
   #?(:clj
      (let [source coll]
        (go-loop [coll ::uninitialized]
          (let [outcome (let [stage (try
                              (let [coll (if (= ::uninitialized coll)
                                           (seq source)
                                           coll)]
                                {:coll coll :head (first coll)})
                              (catch Throwable cause
                                {:error cause}))]
                        (if (:error stage)
                          stage
                          (if-not (:coll stage)
                            {:done true}
                            (let [res (blocking-put-result ch (:head stage))]
                              (cond
                                (:error res) res
                                (:result res) (try {:next (next (:coll stage))}
                                                    (catch Throwable cause
                                                      {:error cause}))
                                :else {:done true})))))]
          (cond
            (:error outcome) (do (when close? (close ch (:error outcome)))
                                 (throw (:error outcome)))
            (:next outcome) (recur (:next outcome))
            :else (when close? (close ch))))))

      :cljs
      (let [loop-p (p/loop [items (seq coll)]
                       (when items
                         (->> (put ch (first items))
                              (p/fmap (fn [res]
                                        (if res
                                          (p/recur (next items))
                                          (p/recur nil)))))))]
        (p/handle loop-p
          (fn [_ c]
            (when close?
              (if (p/rejected? loop-p)
                (pt/-close ch c)
                (pt/-close ch)))
            (when (p/rejected? loop-p)
              (throw c))))))))

(defn onto-chan!
  "Puts the contents of coll into the supplied channel.

  By default the channel will be closed after the items are copied,
  but can be determined by the close? parameter. Returns a promise
  that will be resolved with `nil` once the items are copied.

  DEPRECATED: replaced with `onto-chan`"
  {:deprecated "12.0.0"
   :no-doc true}
  [& params]
  (apply onto-chan params))

(defn mult*
  "Create a multiplexer with an externally provided channel. From now,
  you can use the external channel or the multiplexer instace to put
  values in because multiplexer implements the IWriteChannel protocol.

  Optionally accepts `close?` argument, that determines if the channel will
  be closed when `close` is called on multiplexer o not."
  ([ch] (mult* ch false))
  ([ch close?]
   (let [state (atom {})
         mx    (reify
                 pt/IChannelMultiplexer
                 (-tap [_ ch close?]
                   (swap! state assoc ch close?))
                 (-untap [_ ch]
                   (swap! state dissoc ch))

                 pt/ICloseable
                 (-close [_]
                   (when close? (pt/-close ch))
                   (->> @state
                        (filter (comp true? peek))
                        (run! (comp pt/-close key))))

                 pt/IWriteChannel
                 (-put [_ val handler]
                   (pt/-put ch val handler)))]

     #?(:clj
        (go-loop []
          (let [outcome (try
                          (let [read-outcome (try {:v (take! ch)}
                                                  (catch Throwable cause {:error (channel-cause [ch] cause)}))]
                            (if (:error read-outcome)
                              read-outcome
                              (if (nil? (:v read-outcome))
                                {:done true}
                                (let [taps  (vec (keys @state))
                                      stage (try {:promises (mapv #(put % (:v read-outcome)) taps)}
                                                 (catch Throwable cause {:error cause}))]
                                  (if (:error stage)
                                    stage
                                    (do
                                      (p/join
                                       (p/wait-all* (for [[tap prom] (map vector taps (:promises stage))]
                                                      (->> prom
                                                           (p/fnly (fn [v _]
                                                                     (when-not v
                                                                       (pt/-untap mx tap))))))))
                                      {:next true}))))))
                          (catch Throwable cause
                            {:error (join-cause cause)}))]
            (cond
              (:error outcome) (->> @state
                                    (filter (comp true? peek))
                                    (run! (fn [[ch _close?]]
                                            (pt/-close ch (:error outcome)))))
              (:done outcome) (pt/-close mx)
              :else (recur))))

        :cljs
        (let [loop-p (p/loop []
                         (->> (take ch)
                              (p/mcat (fn [v]
                                        (if (nil? v)
                                          (do
                                            (pt/-close mx)
                                            (p/resolved nil))
                                          (->> (p/wait-all* (for [ch (-> @state keys vec)]
                                                              (->> (put ch v)
                                                                   (p/fnly (fn [v _]
                                                                             (when-not v
                                                                               (pt/-untap mx ch)))))))
                                               (p/fmap (fn [_] (p/recur)))))))))]
          (p/handle loop-p
            (fn [_ c]
              (when (p/rejected? loop-p)
                (->> @state
                     (filter (comp true? peek))
                     (run! (fn [[ch _close?]]
                             (pt/-close ch c)))))))))



     mx)))

(defn mult
  "Creates an instance of multiplexer.

  A multiplexer instance acts like a write-only channel what enables a
  broadcast-like (instead of a queue-like) behavior. Channels
  containing copies of this multiplexer can be attached using `tap!`
  and dettached with `untap!`.

  Each item is forwarded to all attached channels in parallel and
  synchronously; use buffers to prevent slow taps from holding up the
  multiplexer.

  If there are no taps, all received items will be dropped. Closed
  channels will be automatically removed from multiplexer.

  Do not creates vthreads (or threads)."
  [& {:as opts}]
  (let [ch (chan opts)]
    (mult* ch true)))

(defn tap
  "Copies the multiplexer source onto the provided channel."
  ([mult ch]
   (pt/-tap mult ch true)
   ch)
  ([mult ch close?]
   (pt/-tap mult ch close?)
   ch))

(defn tap!
  "Copies the multiplexer source onto the provided channel.

  DEPRECATED: replace by `tap`"
  {:deprecated true}
  [& params]
  (apply tap params))

(defn untap
  "Disconnects a channel from the multiplexer."
  [mult ch]
  (pt/-untap mult ch)
  ch)

(defn untap!
  "Disconnects a channel from the multiplexer.

  DEPRECATED: replace by `untap`"
  {:deprecated "12.0.0"}
  [mult ch]
  (untap mult ch))

#?(:clj
   (do
     (defn- pipeline-select
       [stop-ch port]
       (let [failure (atom nil)
             op
             (alts*-internal [stop-ch port] {:priority true} failure)]
         (try
           (first (p/join op))
           (catch InterruptedException cause
             (p/cancel op)
             (throw cause))
           (catch Throwable cause
             (throw (or (:cause @failure) (join-cause cause)))))))

     (defn- pipeline-feed
       [stop-ch in jobs-ch results-ch live event executor]
       (try
         (loop []
           (when (p/pending? event)
             (when-some [value (pipeline-select stop-ch in)]
               (let [[result-ch discard :as result]
                     (channel/result-channel executor)

                     [previous _]
                     (swap-vals! live #(some-> % (conj discard)))]
                 (when (and (some? previous)
                            (pipeline-select stop-ch [jobs-ch [value result-ch]])
                            (pipeline-select stop-ch [results-ch result]))
                   (recur))))))
         (finally
           (close jobs-ch)
           (close results-ch))))

     (defn- pipeline-forward
       [stop-ch results-ch out live event]
       (loop []
         (when-let [[result-ch discard] (pipeline-select stop-ch results-ch)]
           (let [drained?
                 (loop []
                   (if-some [value (pipeline-select stop-ch result-ch)]
                     (if (pipeline-select stop-ch [out value])
                       (recur)
                       false)
                     true))]
             (if drained?
               (do
                 (swap! live #(some-> % (disj discard)))
                 (recur))
               (p/resolve event nil))))))

     (defn- pipeline-start-stage
       [executor event report f]
       (if (p/pending? event)
         (let [task
               (p/thread-call executor
                              (fn []
                                (try
                                  (when (p/pending? event)
                                    (f))
                                  nil
                                  (catch Throwable cause
                                    cause))))]
           (p/handle task
                     (fn [failure rejection]
                       (when-let [cause (or rejection failure)]
                         ;; Stop and reporting are independent: another stage
                         ;; may need the handler to run before it can exit.
                         (p/resolve event nil)
                         (p/vthread (report cause))))))
         (p/resolved nil)))

     (defn- pipeline-report
       [out close? exh cause]
       ((or exh close-with-exception) out cause)
       (when (and close? (not (closed? out)))
         (close out)))

     (defn- pipeline-run
       [typ n in out f close? exh]
       (let [executor   (px/resolve-executor :vthread)
             stop-ch    (chan :exc executor)
             jobs-ch    (chan :buf n :exc executor)
             results-ch (chan :buf n :exc executor)
             live       (atom #{})
             event      (p/deferred)
             unwatch    (channel/watch-close out event)
             report     (partial pipeline-report out close? exh)

             outcome
             (try
               (let [feed
                     (pipeline-start-stage executor event report
                                           #(pipeline-feed stop-ch in jobs-ch results-ch live event executor))

                     forward
                     (pipeline-start-stage executor event report
                                           #(pipeline-forward stop-ch results-ch out live event))

                     worker
                     (fn []
                       (loop []
                         (when (p/pending? event)
                           (when-let [[value result-ch] (pipeline-select stop-ch jobs-ch)]
                             (f value result-ch)
                             (recur)))))

                     stages
                     (p/wait-all* (into [feed forward]
                                        (map (fn [_] (pipeline-start-stage typ event report worker)))
                                        (range n)))]
                 (p/fnly (fn [_ _] (p/resolve event ::completed)) stages)
                 (let [outcome (p/join event)
                       [pending _] (reset-vals! live nil)]
                   (close stop-ch)
                   (when-not (= outcome ::completed)
                     (run! (fn [discard] (discard)) pending))
                   (p/join stages)
                   outcome))
               (finally
                 (when unwatch (unwatch))))]
         (when (and close? (= outcome ::completed))
           (close out))))))

#?(:clj
(defn pipeline
  "Create a processing pipeline with the ability to specify the process
  function `proc-fn`, the type of concurrency primitive to
  use (`:thread` or `:vthread`) and the parallelism.

  The `proc-fn` should be a function that takes the value and the
  result channel; the result channel should be closed once the
  processing unit is finished.

  On success the output channel is closed unless `:close?` is false.
  Failures go to `:exh` with the output channel and the cause, without
  waiting for other workers to exit and even if the output already closed.
  The default handler closes the output with the cause, regardless of
  `:close?`, unless the output was already closed.

  Returns a promise that resolves to nil after both loops and all workers
  have finished. Output values must be accepted by `out`, but buffered
  values need not have been read. A worker failure or an early close of a
  native output channel stops pending transfers owned by the pipeline.
  This does not interrupt the user function or close the input channel.
  A user function blocked outside the pipeline's channels must still return.

  Example:

    (def inp (sp/chan))
    (def out (sp/chan :buf 1 :xf (map inc)))

    (sp/pipeline :typ :vthread
                 :close? true
                 :n 10
                 :in inp
                 :out out
                 :f proc-fn)

    (sp/go
      (loop []
        (when-some [val (sp/<! out)]
          (prn \"RES:\" val)
          (recur)))
      (prn \"RES: END\"))

    (p/join (sp/onto-chan inp [1 2 3 4]))

  EXPERIMENTAL: API subject to be changed or removed in future
  releases."
  [& {:keys [typ in out f close? n exh] :or {typ :thread close? true}}]
  (assert (pos? n) "the worker number should be positive number")
  (assert (chan? in) "`in` parameter is required")
  (assert (chan? out) "`out` parameter is required")
  (assert (fn? f) "`f` parameter is required")
  (assert (#{:thread :vthread} typ) "invalid value on `typ` parameter")

  (let [started (volatile! false)
        coordinator
        (p/vthread
          (vreset! started true)
          (pipeline-run typ n in out f close? exh))]
    (p/wait-all*
     [(p/fnly (fn [_ cause]
                (when (and cause (not @started))
                  (pipeline-report out close? exh cause)))
              coordinator)]))))

#?(:clj
(defn merge
  "Takes a collection of source channels and returns a channel which
  contains all values taken from them. The returned channel will be
  unbuffered by default, or opts can be supplied for channel creation.
  The channel will close after all the source channels have closed,
  or as soon as it observes a read error from a source channel,
  propagating that error as its own close cause. Stops consuming the
  sources if a put to the returned channel reports that it is closed."
  [chs & {:as opts}]
  (let [out (chan opts)]
    (go-loop [cs (vec chs)]
      (let [failure (atom nil)
            outcome (try
                      (if (pos? (count cs))
                        (let [[v c] (p/join (alts*-internal cs {} failure))]
                          (if (nil? v)
                            {:next (filterv #(not= c %) cs)}
                            (let [res (blocking-put-result out v)]
                              (cond
                                (:error res) res
                                (:result res) {:next cs}
                                :else {:done true}))))
                        {:done true})
                      (catch Throwable cause
                        {:error (or (:cause @failure) (join-cause cause))}))]
        (cond
          (:error outcome) (close out (:error outcome))
          (:done outcome) (close out)
          :else (recur (:next outcome)))))
    out)))
