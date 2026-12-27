# Scheduling & Executors

## Introduction

In addition to the _promise_ abstraction, **promesa** comes
with many helpers and factories for execution and scheduling tasks
for asynchronous execution.

Although this API works in the JS runtime and some of the functionality has
general utility, the main target is the JVM platform.


## Async Tasks

An **async task** is a function that is executed out
of current flow using a different thread. Here, **promesa** library
exposes mainly two functions:

- `promesa.exec/run`: useful when you want to run a function in a
  different thread and you don't care about the return value.
  It returns a promise that will be fulfilled when the callback
  terminates.
- `promesa.exec/submit` useful when you want to run a function in a
  different thread and you need the return value. It returns a promise
  that will be fulfilled with the return value of the function.

Let see some examples:

```clojure
(require '[promesa.exec :as px])


@(px/run (fn []
           (prn "I'm running in different thread")
           1))
;; => nil

@(px/submit (fn []
              (prn "I'm running in different thread")
              1))
;; => 1
```

Both functions optionally accept an executor instance as the first argument.
This executor is used to run the specified function.
If no executor is provided, the default one is
used (bound on the `promesa.exec/*default-executor*` dynamic var).

`promesa.exec/exec` dispatches a task without a completion promise. If submission or an inline task throws synchronously, `exec` returns a rejected promise. Otherwise its return value depends on the executor; the built-in JVM executors return `nil`, while the ClojureScript microtask executor may return `undefined`. A later task failure follows the executor and runtime's error handling, such as an uncaught exception or an unhandled native promise rejection, and is not reported through the return value. Use `run` when completion or task failure must be observed.

### Cancelling and aborting tasks

`p/cancel` cancels a resource without requesting interruption of its running task. For submissions through the Java `Executor` adapter on Clojure/JVM, cancelling the original `px/submit` promise prevents the function from running if cancellation wins before it starts. Once the function has started, `p/cancel` leaves it running. Use `p/abort` instead to cancel and request interruption in one operation. This also applies to `promesa.core/thread-call` when it uses the same adapter.

```clojure
(require '[promesa.core :as p]
         '[promesa.exec :as px])

(let [executor    (px/single-executor)
      started     (promise)
      interrupted (promise)]
  (try
    (let [result (px/submit executor
                            (fn []
                              (deliver started true)
                              (try
                                (Thread/sleep 10000)
                                (catch InterruptedException _
                                  (deliver interrupted true)))))]
      (deref started 2000 false)
      (p/abort result)
      [(p/cancelled? result) (deref interrupted 2000 false)])
    (finally
      (px/shutdown-now executor))))
;; => [true true]
```

Neither operation waits for the function to exit or undoes its effects. If `p/cancel` already won, a later `p/abort` does not upgrade the cancellation to an interruption. If Java throws when requesting interruption, `p/abort` propagates that exception; the promise can already be cancelled.

On the JVM, `p/cancel` passes `false` to `Future.cancel`; previous versions passed `true` by mistake. For Java `Future` instances other than plain `CompletableFuture` promises, `p/abort` passes `true` to `Future.cancel`. Whether the task can be interrupted depends on the implementation. For a promise that does not support `p/abort`, calling it throws without cancelling the promise. This includes promises derived from a submitted task, the promises returned by the standard `px/run` and `px/schedule` adapters, and Promesa's built-in promises in ClojureScript and Babashka.


## Delayed Tasks

This consists in a simple helper that allows scheduling execution of a
function after some amount of time.


```clojure
(require '[promesa.exec :as exec])
(exec/schedule 1000 (fn []
                      (println "hello world")))
```

This example shows you how you can schedule a function call to be
executed 1 second in the future. It works the same way for both
Clojure and ClojureScript.

Use the returned promise to cancel the scheduled task. `p/cancel` can prevent a pending task from running; it does not interrupt a function that is already running.

```clojure
(def task (exec/schedule 1000 #(do-stuff)))

(p/cancel task)
```

The execution model depends on the platform: on the **JVM** a default
scheduler executor is used and the the scheduled function will be
executed in different thread; on **JS** runtime the function will be
executed in a _microtask_.


## Executors Factories

A collection of factories function for create executors instances (JVM only):

- `px/cached-executor`: creates a thread pool that creates new threads
  as needed, but will reuse previously constructed threads when they
  are available.
- `px/fixed-executor`: creates a thread pool that reuses a fixed
  number of threads operating off a shared unbounded queue.
- `px/single-executor`: creates an Executor that uses a single worker
  thread operating off an unbounded queue
- `px/scheduled-executor`: creates a thread pool that can schedule
  commands to run after a given delay, or to execute periodically.
- `px/forkjoin-executor`: creates a thread pool that maintains enough
  threads to support the given parallelism level, and may use multiple
  queues to reduce contention.

Since v9.0.x there are new factories that uses the JDK>=19 preview API:

- `px/thread-per-task-executor`: creates an Executor that starts a new
  Thread for each task.
- `px/vthread-per-task-executor`: creates an Executor that starts a new
  virtual Thread for each task.


## Helpers

### `future-task`

On the JVM, `px/future-task` creates a Java `FutureTask` from a zero-argument function. It neither starts the task nor captures dynamic bindings. Use it when you need the native task before you dispatch it, for example to cancel it through `p/abort` and observe when a separate wrapper returns from running it. Cancellation does not prove that the function has stopped.

### Thread interrupt status

On the JVM, `px/interrupted?` reads a thread's interrupt status without clearing it. With no argument or `:current`, it checks the current thread. Use `px/clear-interrupt` to clear the current thread's status and get its previous value. Before 12.4.1, calling `px/interrupted?` without an argument also cleared the status; replace those calls with `px/clear-interrupt` if they relied on that effect.

### `pmap` (experimental)

This is a simplified `clojure.core/pmap` analogous function that allows
execution of a potentially computationally expensive or IO bound functions
in parallel.

It returns a lazy chunked seq (uses Clojure's default chunk size of 32)
and the maximum parallelism is determined by the provided executor.

Example:

```clojure
(defn slow-inc
  [x]
  (Thread/sleep 1000)
  (inc x))

(time
 (doall
  (px/pmap slow-inc (range 10))))

;; "Elapsed time: 2002.724345 msecs"
;; => (1 2 3 4 5 6 7 8 9 10)

(time
 (doall
  (map slow-inc (range 10))))

;; Elapsed time: 10001.912614 msecs"
;; => (1 2 3 4 5 6 7 8 9 10)
```

### `with-executor` macro (experimental)

This allows running scoped code with the `px/*default-executor*` bound
to the provided executor. The provided executor can be a function for
lazy executor instantiation.

It optionally accepts metadata on the executor:

- `^:shutdown`: shutdown the pool before return
- `^:interrupt`: shutdown and interrupt before return

Here is an example of customizing the executor for **pmap**:

```clojure
(time
 (px/with-executor ^:shutdown (px/fixed-executor :parallelism 2)
   (doall (px/pmap slow-inc (range 10)))))

;; "Elapsed time: 5004.506274 msecs"
;; => (1 2 3 4 5 6 7 8 9 10)
```

[0]: https://docs.oracle.com/en/java/javase/19/docs/api/java.base/java/util/concurrent/CompletableFuture.html
[1]: https://developer.mozilla.org/en-US/docs/Web/JavaScript/Reference/Global_Objects/Promise
[2]: (https://stackoverflow.com/questions/30391809/what-is-bulkhead-pattern-used-by-hystrix)
[3]: https://github.com/clojure/core.async

