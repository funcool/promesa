# Bulkhead v2 (experimental)

`promesa.exec.bulkhead-v2` is an **experimental**, JVM-only dispatcher. Its API and behavior may change. It is independent of [the soft-deprecated bulkhead](bulkhead.md): existing callers do not need to switch.

V2 controls admission and concurrency; a supplied executor decides where the functions run. The executor can be shared, and the dispatcher never shuts it down.

## Getting started

```clojure
(require '[promesa.exec :as px]
         '[promesa.exec.bulkhead-v2 :as bh])

(let [workers
      (px/fixed-executor :parallelism 16)]
  (try
    (with-open [dispatcher (bh/create :parallelism 8 :queue 32 :executor workers)]
      @(px/submit dispatcher (fn [] :done)))
    (finally
      (px/shutdown workers))))
```

## Admission and execution

- `:parallelism` (positive integer, default `1`) limits dispatched tasks independently of the executor's capacity. `:queue` (non-negative integer, default `0`) adds admission slots: the total number of admitted tasks is at most `:parallelism + :queue`. Set `:queue 0` for no extra admission slots. `:queue` is not a FIFO queue and does not guarantee order of execution.
- Each admitted task gets a control thread that waits for a permit, dispatches to `:executor`, and waits for the task to exit. Control threads are virtual when Promesa detects support, and platform threads otherwise. Size `:queue` with the control thread cost in mind, especially on the platform-thread fallback.
- `:executor` must be a Java `Executor` or an executor selector that resolves to one, such as `:vthread`. The default is Promesa's shared `:default` executor. Multiple dispatchers can share an executor and keep independent limits. An inline executor runs the function on the control thread, not the submitting thread.
- A permit covers the function call, not asynchronous work it starts. If the function returns a promise or `CompletionStage`, `px/submit` returns that object as the result without waiting for it.

### Executor contract

The executor must run every accepted task or throw when rejecting it. At creation, v2 rejects a `ThreadPoolExecutor` configured with `DiscardPolicy`, `DiscardOldestPolicy`, or `CallerRunsPolicy` (which can discard after shutdown). V2 cannot detect a custom executor silently discarding a task or a caller removing work after dispatch; the result can remain pending and the permit can remain held. Do not switch to a policy that can discard work or call `shutdownNow()` while the executor has accepted tasks from v2.

## Results and rejection

Admission never waits for capacity. A full or closed dispatcher rejects with `RejectedExecutionException`. Once admitted, a task can still fail when the executor rejects its dispatch or when the function throws.

| Entry point | Success | Rejected at admission | Dispatch or body failure |
| --- | --- | --- | --- |
| `px/submit` | Promise with the function's return value | Rejected promise | Rejected promise |
| `px/run` | Promise with `nil` | Rejected promise | Rejected promise |
| `px/invoke` | Waits and returns the function's value | Throws `RejectedExecutionException` directly | Throws `ExecutionException` with the cause |
| `px/exec` | Returns `nil` when admitted; does not wait for the result | Rejected promise | Control thread's uncaught exception handler |

The controller returns capacity before publishing a normal result or failure. A synchronous completion callback may therefore submit more work without holding the completed task's permit. This does not make it safe for a task body to block waiting for another task on the same saturated dispatcher.

## Cancellation and timeouts

`p/cancel` cancels a `px/submit` or `px/run` result without interrupting the task body. Use `p/abort` to also request interruption of a running body. A task cancelled before it starts will not run, and its control thread wakes if it is waiting for a permit. Neither operation releases the permit or admission slot of a running task before its body exits. Cancellation can lose to a body that has already returned, even if its result is not yet published.

`px/invoke` waits for the result, optionally with a timeout in milliseconds or a `Duration`. The wait includes time still spent waiting for a permit or for executor dispatch after admission. A timeout or interruption of the waiting caller requests cancellation; it does not guarantee that an already running function has stopped.

## Shutdown

`bh/shutdown` and `with-open` stop admissions without waiting and do not cancel admitted tasks or shut down the destination executor. If you own the executor, keep it available until the admitted work you want to finish has completed. Closing the dispatcher alone does not wait for that work.

## Differences from `promesa.exec.bulkhead`

- V2 does not implement Java `Executor`. Do not pass it to Java `CompletionStage` operations or Promesa continuations that take a Java executor. Use `px/submit`, `px/run`, `px/invoke`, or `px/exec` to submit work. `:executor` is the destination, not the dispatcher itself.
- V2 has no `:type :sync` mode and no admission `:timeout`. `:parallelism` sets the permit limit, and `:queue` sets the additional admission capacity. For a synchronous caller-thread gate, use `promesa.exec.semaphore`.
