# Channels (CSP pattern)

An implementation of channel abstraction and CSP patterns for Clojure and
ClojureScript.  It's a [core.async][3] alternative implementation of channel
abstraction that leverages platform facilities for concurrency (no go macro
transformations, leverages virtual threads on the JVM).

**NOTE**: Virtual threads are only available on JDK 21+ (or JDK 19 with
experimental features enabled).

See the [Code Walkthrough][0] to learn the main API usage patterns. Also, you
can read the [core.async rationale][1] for better understanding the main ideas
of the CSP pattern.

**NOTE**: Although the main focus is the use in JVM, where all of the potential
is, the channel implementation is also available on CLJS. There are no go macros
on CLJS, but all the operators (including `alts`) can be used with already
available promesa API and syntactic abstractions (such as `promesa.core/loop`
and `promesa.core/recur`). Read the docstring to know if the operator/helper
internally uses vthreads or not.


## Differences with `core.async`

The main highlights and differences with [core.async][3] are:

- **There are no macro transformations**, the `go` macro is a convenient alias
  for `p/vthread` (or `p/thread` when vthreads are not available); there are not
  limitation on using blocking calls inside `go` macro neither many other
  inconveniences of core.async go macro, mainly thanks to virtual threads. _They
  are only available on JVM_.
- **No callbacks**, functions returns promises or blocks; you can use the
  promise composition API or thread blocking API, whatever you want.
- **No take/put limits**; you can attach more than 1024 pending tasks to a channel.
- **Simpler mental model**, there are no differences between parking and
  blocking operations.
- **Analogous performance**; in my own stress tests it has the same performance
  as core.async.
- **First class errors** support on channels.

There are also some internal differences that you should know:

- Closing a channel refuses new puts. Readers can still drain buffered values and accept puts that were queued before close. A terminating transducer can refuse queued puts it no longer accepts.
- A channel transducer completes once, after it finishes accepting queued puts. Readers can drain its completion output before they see end-of-channel or the close cause.
- The promesa implementation takes less of a granular locking approach than
  core.async, but it should not have any effect on the final performance or
  usability
- Operators or channel helpers do not use vthreads internally so they can be
  used safely on CLJS or JVM without virtual threads.


## Getting Started

This documentation assumes you have a bit of knowledge of core.async API.


#### Working with channels API

Let's create a channel and put a value in it:

```clojure
(require '[promesa.exec.csp :as sp])

(def ch (sp/chan :buf 2))

;; perform a blocking put operation using a blocking operation
(sp/put! ch :a)
;; => true

;; Or perform a blocking put operation using `put` function
;; that returns a promise/future-like object (CompletableFuture)
@(sp/put ch :b)
;; => true
```

Now, let's try to retrieve data from channel:

```clojure
;; Using a blocking helper, analogous to clojure.core.async/<!!
(sp/take! ch)
;; => :a

;; Or blocking on promise
@(sp/take ch)
;; => :b
```

You also can take with timeout:

```clojure
@(sp/take ch 1000 :not-found)
;; => :not-found
```

For convenience and `core.async` familiarity, there are also `<!` and
`>!` functions that have the same api as their counterpart `take!` and
`put!`

Only `nil` signals the end of a normally closed channel. `false` is a valid value. Use `some?` rather than a truthiness check in a consumer loop.

A channel using `once-buffer` returns its first value on every take while open. Closing it clears that value instead of retaining it for a final take.

On the JVM, interrupting a thread that is blocked in `take!`, `put!`, or `alts!` requests cancellation of its operation. A transfer that races with the interruption may still take effect.

#### The go blocks

Now, knowing how channels works, let's start with `go` blocks.

In contrast to `core.async`, the promesa go blocks are just virtual
threads (or standard threads if the vthreads are not available) so
there are no macro limitations nor blocking/parking differences.

The promesa go blocks returns promises (CompletableFuture's) instead
of channels. This is because the code on go block can fail and
channels are bad abstraction for represent a computation result that
can fail.

```clojure
@(sp/go
   (sp/<! ch 1000 :timeout))
;; => :timeout
```

Use `go-chan` or `thread-chan` when the caller needs a result channel. The channel closes after publishing the non-`nil` result, closes without a value if the body returns `nil`, or closes with the cause if the body fails. Use `go-loop` to combine `go` and `loop`.


#### Multiple Operations

If you want to perform multiple operations on the same or multiple
channels. In the same line as `clojure.core.async/alts!!`, this
library exposes the `promesa.exec.csp/alts!` function that has the same
API:

```clojure
(let [c1 (sp/chan)
      c2 (sp/chan)]
  (sp/go-loop []
    (let [[v ch] (sp/alts! [c1 c2])]
      (when (some? v)
        (println "Read" v "from" ch)
        (recur))))

  @(sp/go
     (sp/>! c1 "hi")
     (sp/>! c2 "there")
     (sp/close c1)
     (sp/close c2)))

;; Prints (on stdout):
;;   Read hi from #<promesa.exec.csp.channel.Channel ...>
;;   Read there from #<promesa.exec.csp.channel.Channel ...>
```

Use `alts` for a promise instead of blocking the current thread.

Pass a channel to select a take or `[channel value]` to select a put. Alternatives within the same selection cannot transfer a value to each other.

#### Channel multiplexing

There are some situations when you want multiple readers on the same data or implement
some kind of pub/sub. For this reason we have the multiplexed channel constructors: `mult`
and `mult*`.

```clojure
(def mx (sp/mult))

(a/go
  (let [ch (sp/chan)]
    (sp/tap mx ch)
    (println "go 1:" (sp/<! ch))
    (sp/close ch)))

(a/go
  (let [ch (sp/chan)]
    (sp/tap mx ch)
    (println "go 2:" (sp/<! ch))
    (sp/close ch)))

(sp/>! mx :a)

;; Will print to stdout (maybe in different order)
;;   go 1: :a
;;   go 2: :a
```

The `mult` constructor returns a multiplexer, and as it implements the channel API, you can
put values in directly. For the cases when you already have a channel that you want
multiplex, just use the `mult*`.

The `mult*` works in the same way as `clojure.core.async/mult`.  There are also `untap`
function for removing the channel from the multiplexer.

Closed channels are automatically removed from the multiplexer.


#### Processing pipelines (JVM)

`pipeline` runs up to `:n` workers and sends their results to `:out` in input order. Each processing function receives a value and a result channel. Close that result channel when processing for the value is complete, and close `:in` when there is no more input.

The returned promise resolves to `nil` after the workers and both internal loops finish. On normal completion, `:out` has accepted every result, even if a consumer has not yet read the values in its buffer. The pipeline closes `:out` unless `:close?` is `false`.

If a worker fails or a native output channel closes early, the pipeline withdraws its waiting transfers and releases writers waiting on its own result channels. It does not close `:in` or interrupt processing functions. A function blocked outside those channels must still return for the pipeline to finish. For a custom output port, the pipeline detects closure when a put returns `false`.

Failures are passed to `:exh` as `(handler out cause)` without waiting for other workers to exit, even if `:out` already closed. They do not reject the termination promise. The default handler closes `:out` with the cause even if `:close?` is `false`, unless `:out` was already closed. A custom handler can leave `:out` open when `:close?` is `false`.

The pipeline uses its own executor for the internal loops. `:typ` controls the processing workers, not those loops.


#### Errors

One difference with `core.async`, promesa channels supports the notion of error. The errors
can happen externally (a producer process that fails) or internally (happens on the
provided transducer).

For notification of a possible external exception cause, you should proceed to call `close`
function with the cause as second argument:

```clojure
(sp/close ch (ex-info "error" {}))
```

If the exception is happened on the transducer, the channel will be closed with that
exception. This behavior can be overridden specifying custom exception handler on the
channel constructor:

```clojure
(def ch (sp/chan :buf 1 :xf (map inc) :exh sp/throw-uncaught))
```

The `sp/throw-uncaught` function is a builtin exception handler that just uses the
platform mechanism to throw the exception to the uncaught handler (the default behavior of
core.async). If no `:exh` parameter is provided the `sp/close-with-exception` will be
used. This is only relevant if you provide transducer.

An exception handler is just a function that accepts two arguments: the channel and the
exception instance.


#### Custom Executor

The channels by default will use virtual threads (if available, or the common-pool in
other case) for internal dispatching. But you can overwrite that providing a custom
executor on the channel constructor:

```clojure
(require '[promesa.exec :as px])

(def executor (px/cached-executor))

(def ch (sp/chan :exc executor))
```

If the executor throws before accepting a callback for an already committed operation, the channel runs the callback on the calling thread instead of leaving the operation pending.

[0]: https://github.com/funcool/promesa/blob/master/doc/csp-walkthrough.clj
[1]: https://clojure.org/news/2013/06/28/clojure-clore-async-channels
[3]: https://github.com/clojure/core.async
