# Bulkhead (soft-deprecated)

`promesa.exec.bulkhead` is **soft-deprecated** for both `:async` and `:sync`. Existing callers can continue to use it unchanged, including as a Java `Executor`. No new warnings or removal date accompany this status.

For new code, consider the [experimental Bulkhead v2](bulkhead-v2.md) if you can use the `px/*` entry points and accept an experimental API. It is not a drop-in replacement. For a caller-thread gate without a dispatcher, use `promesa.exec.semaphore`.

## Getting Started

The `:async` type uses a semaphore and an internal task queue to limit how much work it hands off to the configured executor. The `:sync` type runs the function on the caller's thread after acquiring a permit.

```clojure
(require '[promesa.exec.bulkhead :as pxb]
         '[promesa.exec :as px])

(def instance (pxb/create :type :async :permits 1 :queue 16))

@(px/submit instance (fn [] 1))
;; => 1
```

## Known limitations

- **Late dispatch rejection through Java `Executor`.** The async bulkhead submits a dispatcher to the underlying executor and can dispatch a queued task after its original `execute` call has returned. An inline task failure, or a dispatch rejection on the original caller thread before the call returns, can reach that caller. A later rejection cannot. In particular, an external `CompletableFuture` that uses the bulkhead as its executor can remain pending if its `Runnable` is rejected at that later handoff. This differs from `px/submit`, `px/run`, and `px/invoke`: they report a thrown dispatch rejection for their own operation, and the bulkhead returns any permit claimed for that dispatch. An executor that silently discards work does not provide a rejection to report.
- **Cancellation.** Cancelling an async `px/submit` or `px/run` result can skip the body if cancellation is observed before it starts, but it does not remove the entry from the queue immediately or interrupt a body that is already running. Async `px/invoke` uses a `FutureTask` and requests interruption on timeout or caller interruption. A task failure, including a `CancellationException` thrown by the body, surfaces as the cause of `ExecutionException`.
- **Timeouts are not an end-to-end deadline.** Async `px/invoke` starts its timed wait after submission; time spent trying to enqueue the task is not part of that wait. When the executor runs the body inline (for example, `:current-thread`), the timed wait cannot interrupt the body during submission. In `:sync`, the invocation duration only limits semaphore acquisition, not the function call.
- **Callback ordering.** In `:async`, `px/submit` and `px/run` can run synchronous completion callbacks before the task returns its permit. Do not block such a callback waiting for work on the same saturated bulkhead: that work may need the permit still held by the completing task.

## `create` options

- `:type` (required): `:async` (alias `:executor`) uses the configured executor; `:sync` (alias `:semaphore`) runs on the caller's thread.
- `:executor`: executor for `:async`; defaults to the default executor.
- `:permits`: maximum concurrent jobs (defaults to 1).
- `:queue`: maximum queued jobs in `:async` (a positive integer), or the limit on callers beyond `:permits` in `:sync`. Defaults to `Integer/MAX_VALUE`; set a smaller value to limit how much work can accumulate under load.
- `:timeout`: for `:async`, how long submission may wait for space in the queue before rejection; without it, a full queue rejects immediately. For `:sync`, it limits the wait for a semaphore permit, not the execution time.
