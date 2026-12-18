# Bulkhead (concurrency limiter)

The bulkhead pattern prevents faults in one part of the system from
taking the entire system limiting the number of concurrent calls.

This [SO answer][0] explains the concept very well.

## Getting Started

There are two different implementations: `:sync` and `:async`.

- `:async` (or `:executor`) - runs the task in an executor.
- `:sync` (or `:semaphore`) - runs the task in the current thread
  for `submit`/`execute`; `invoke` runs it on the resolved executor
  as a `FutureTask`.

Independently of the implementation, the bulkhead works in this whay:

- Checks if concurrency limit is not reached, if not, proceed to
  execute the function in the underlying executor (on in the same
  thread).
- If concurrency limit is reached, it queues the execution until other
  tasks are finished (using queue in `async` or just blocking the
  current thrad in case of `sync`).
- If queue limit is reached, return a rejection.

So let's start with some examples:

```clojure
(require '[promesa.exec.bulkhead :as pxb]
         '[promesa.exec :as px])

;; All parameters are optional and have defaults
(def instance (pxb/create :type :async :permits 1 :queue 16))

@(px/submit instance
            (fn []
              (Thread/sleep 1000)
              1))
;; => 1
```

At first glance, this seems like an executor instance because it
resembles the same API (aka `px/submit` call, with the particularity
that the `sync` or `semaphore` based bulkhead implementation executes
the task in the current thread, blocking the call on the submit).

Additionally to the executor interface, it also implemens the new
`IInvokable` protocol, so you can execute a synchronous call
(independently of the final bulkhead implementation) thanks to the
`px/invoke` helper. On both implementations `invoke` runs the task
as a `FutureTask` on the resolved executor and waits for it: the
invoke duration bounds execution (interrupting the task on timeout),
and task failures surface as `ExecutionException`. On the `sync`
bulkhead the permit gate is acquired inside the worker, so the
configured `:timeout` still bounds semaphore acquisition there.

NOTE: The `:sync` bulkhead works fine with JVM virtual threads.


## Available options

The `create` function accept the following parameters and its defaults:

- `:type`: can be `:sync` or `:async`
- `:executor`: executor used to run tasks (async type) and to run
  `invoke` (sync type); if not provided the default one is used
- `:permits`: the max permits (concurrent jobs) allowed (defaults to 1)
- `:queue`: the max queued jobs allowed (defaults to
  Integer/MAX_VALUE), when maximum queue is reached, the task
  submision will be rejected
- `:timeout`: maximum time to wait synchronously to enqueue the task
  (on async it measn time to put the task to the internal queue and on
  sync means tiem to wait to aquire the semaphore, if not specified
  and the max-queue is reached, an exception will be raised that queue
  is full).

For backward compatibility we still preserve the old types:

- `:executor` alias for `:async`
- `:semaphore` alias for `:sync`

[0]: https://stackoverflow.com/questions/30391809/what-is-bulkhead-pattern-used-by-hystrix
