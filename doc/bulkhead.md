# Bulkhead (concurrency limiter)

The bulkhead pattern prevents faults in one part of the system from
taking the entire system limiting the number of concurrent calls.

This [SO answer][0] explains the concept very well.

## Getting Started

The bulkhead runs tasks in an executor (`:async`, alias `:executor`)
behind a permits semaphore and an internal queue:

- Checks if concurrency limit is not reached, if not, proceed to
  execute the function in the underlying executor.
- If concurrency limit is reached, it queues the execution until other
  tasks are finished.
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
resembles the same API (aka `px/submit` call).

Additionally to the executor interface, it also implemens the new
`IInvoke` protocol, so you can execute a synchronous call thanks
to the `px/invoke` helper: `invoke` runs the task on the resolved
executor and waits for it, the invoke duration bounds execution
(interrupting the task on timeout), and task failures surface as
`ExecutionException`. Cancellation is owned by that `FutureTask`:
cancelling before the task starts prevents its body from running,
and a body that throws `CancellationException` also surfaces as an
`ExecutionException` with that cause. Note that with an inline
executor (such as `:current-thread`) the body runs during submission
itself, so an `invoke` timeout cannot interrupt it while it runs.

For `px/submit`, `px/run`, and `px/invoke`, if the underlying executor rejects a dispatch — including when queued work is dispatched after a permit is released — the affected operation reports that rejection and the permit is returned.

The bulkhead also implements Java `Executor`. An external `CompletableFuture` that uses it as an executor owns its own result; if dispatch of its already-queued `Runnable` is rejected later, the bulkhead cannot complete that external future through the `Executor` interface.

When a direct `Executor.execute` call runs its task inline and that task throws, the exception propagates to that caller. A rejection of that task's dispatch on the caller thread before the call returns also propagates to that caller. A task already queued may run after its original caller returns, so it cannot report a later failure to that caller.


## Available options

The `create` function accept the following parameters and its defaults:

- `:type`: can be `:async`
- `:executor`: executor used to run tasks; if not provided the
  default one is used
- `:permits`: the max permits (concurrent jobs) allowed (defaults to 1)
- `:queue`: the max queued jobs allowed (defaults to
  Integer/MAX_VALUE), when maximum queue is reached, the task
  submision will be rejected
- `:timeout`: maximum time to wait synchronously to enqueue the task
  (time to put the task to the internal queue; if not specified and
  the max-queue is reached, an exception will be raised that queue
  is full)

For backward compatibility we still preserve the old type alias:

- `:executor` alias for `:async`

[0]: https://stackoverflow.com/questions/30391809/what-is-bulkhead-pattern-used-by-hystrix
