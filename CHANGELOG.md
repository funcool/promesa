# Changelog #

## Version 12.4.1

- On the JVM, `px/interrupted?` no longer clears the current thread's interrupt status when called without arguments. Use `px/clear-interrupt` to clear the status and get its previous value.
- Add `px/future-task` to construct a Java `FutureTask` without starting it.

## Version 12.4.0

- Fix CSP `pipeline` termination: wait for processing workers and internal transfer loops before completing, wake pending transfers and release writers waiting on private result channels when a worker fails or the output closes early, without closing the input. Notify `:exh` without waiting for other workers and even if the output already closed; the default handler closes the output with the cause unless it was already closed. Internal loops use their own executor, while `:typ` selects the executor for processing workers.
- Fix CSP channel state and completion: share state between metadata views, preserve `false` as a value, close `go-chan` and `thread-chan` result channels after the single result or failure, complete transducers once on close and drain, preserve close causes and transducer completion output, clear `once-buffer` values on close, and stop `merge` when its output rejects a value.
- Fix interrupted JVM waits in `put!`, `take!`, `alts!` and `chan->seq`: cancel and withdraw the pending operation unless it has already committed. Prevent `alts` from matching operations within the same selection and avoid lock-order deadlocks between concurrent selections.
- Run an already committed channel callback on the calling thread when the channel executor rejects dispatch, so the operation does not remain pending.

## Version 12.3.0

- `promesa.core/cancel` now cancels without requesting interruption. Plain `CompletableFuture` promises already behaved this way because Java ignores the interrupt flag. Cancelling a `px/schedule` promise no longer interrupts a callback that has started running.
- Use `promesa.core/abort` to cancel and request interruption. It supports:
  - Java `Future` instances that accept interruption.
  - The promise returned by `px/submit` or `promesa.core/thread-call` when using Promesa's Java `Executor` adapter on Clojure/JVM (not Babashka).
  - The promise returned by `px/submit` or `px/run` when using `promesa.exec.bulkhead-v2`.

  Pass the original task promise, not a promise derived from it with `p/fmap` or `p/then`. Both `p/cancel` and `p/abort` can return while the task is still running.
- Add `:fail-in-order true` to `promesa.core/all`. It reports the first failure in input order without waiting for later inputs. It cannot be combined with `:fail-fast true`, and it does not cancel other inputs.
- Expand Babashka test coverage to include CSP buffers, `px/submit`, `px/run`, `px/invoke`, and the distinction between non-interrupting cancellation of a submission and interruptive abort of a native future.

## Version 12.2.0

- Add [`promesa.exec.bulkhead-v2`](doc/bulkhead-v2.md), an experimental JVM dispatcher with bounded admission and concurrency independent of its destination executor. `px/submit`, `px/run`, and `px/invoke` report dispatch rejections even after admission, and closing the dispatcher does not shut down a shared executor.
- Soft-deprecate both types of [`promesa.exec.bulkhead`](doc/bulkhead.md) in the documentation and describe their limitations. This status does not change either type's behavior or Java `Executor` compatibility.
- Add `promesa.util/set-unhandled-rejection-handler!` to observe promise rejections that never get a rejection handler attached (ClojureScript only; on the JVM the handler is stored but not invoked) ([#108](https://github.com/funcool/promesa/issues/108))
- Fix `set-unhandled-rejection-handler!` in optimized ClojureScript builds and retain unhandled-rejection reporting for failed scheduler and timed channel operations whose results are discarded.
- **Breaking change (ClojureScript):** `promesa.core/finally` callback throws now reject the returned promise (with the callback exception on a resolved source, with the source exception on a rejected one), matching JVM `whenComplete` semantics; the JS `.finally` method also returns a derived promise following standard semantics instead of returning the original promise and swallowing callback throws
- **Breaking change (ClojureScript):** `promesa.core/all` now rejects when an element is a bare `Error`/`ex-info` value, matching JVM `all` and `race`, instead of resolving it as a plain value
- Add an opt-in `:fail-fast true` option to `promesa.core/all`: by default `all` now settles only after every element has settled on both platforms (ClojureScript previously settled sequentially in element order), resolving with the element values in input order or rejecting with the cause of the first rejected element in input order; with `:fail-fast true` it rejects as soon as a rejection is observed, while a successful result still waits for every element and returns the same ordered values. Remaining elements are not cancelled in either mode
- Preserve third-party thenable assimilation in both ClojureScript `all` modes, while retaining explicit promise factory and resolved-value behavior.
- Fix ClojureScript falsy rejection reasons (`nil`, `false`, `0`, `""`) and falsy throws being silently converted to successful resolutions; outcomes are now tracked by promise state across `then`, `fmap`, `mcat`, and `race`
- Fix ClojureScript executor error handling: the current-thread executor actually runs tasks, and `run` rejects with the thrown cause. `exec` is fire-and-forget: synchronous dispatch or inline task failures return a rejected promise, but asynchronous failures follow the executor/runtime's error handling.
- Fix the global unhandled-rejection handler reporting chains that are handled downstream: attaching any reaction now transfers the responsibility to the derived promise, which reports exactly once; `promesa.core/all` likewise attaches element reactions eagerly, so handled `all` results no longer report; internal observations in `wait-all*`, `any`, `loop` and timers likewise no longer report rejections that the caller already handles
- Fix `wrap-bindings` on the JVM observing later same-thread bindings instead of the captured frame; the captured frame is now always installed (and the previous frame restored afterwards)
- Fix `promesa.core/create` hanging forever when the factory throws an `Error`, the submission itself fails (for example a shut-down executor), or the executor returns an already-cancelled dispatch promise on the JVM, and `promesa.core/loop` hanging forever when initial bindings throw or `recur` is given the wrong number of values; both now reject the returned promise, including falsy throws on ClojureScript
- Fix `promesa.core/create` hanging when a JVM executor reports a failed dispatch through a `minimalCompletionStage`.
- Fix `async-doseq` calling iterator `return()` on success and not awaiting asynchronous cleanup on abrupt completion; cleanup failures (returned or thrown synchronously) no longer mask the original body error or hang the iteration
- Wait for third-party thenables returned by `async-doseq` cleanup without masking the original body error.
- Add a one-arity form to `promesa.core/chain` so zero-form threading (`p/->`, `p/->>`) returns the coerced promise instead of throwing
- Fix CSP channel edge cases: putting on a closed channel no longer throws NPE when the operation was already committed by `alts!` or a timeout, puts discarded by a terminating transducer now resolve `false` instead of falsely reporting success, `mult` auto-untaps closed taps, and `pipe`/`merge`/`mult`/`onto-chan` now close their destinations with the source cause when the source closes with an exception instead of leaving them open
- Fix CSP `onto-chan` resolving as a success after a failed copy: it now rejects its returned promise with the failure cause in both `close?` modes (closing the destination with that cause only when `close?` is true), `pipe`/`mult`/`merge` forward the exact source cause instead of the blocking-read `ExecutionException` wrapper, and cancelling a timeout `put`/`take` cancels the operation again on ClojureScript
- Fix interrupting a thread blocked waiting for a CSP `put` outcome in `pipe` and `onto-chan` on the JVM escaping the loop without closing the destination; the interruption is now captured as the put outcome and closes the destination with it when `close?` is true (`merge` shares the capture but already closed its output with the wait failure)
- Preserve a completed CSP `put` outcome when the JVM thread is already interrupted, while retaining the error path for an interrupted pending put.
- Fix the async bulkhead permanently losing a permit (starving all later tasks) when the underlying executor rejected a queued task: the affected `submit` promise now rejects with the executor rejection and the permit is released exactly once; cancelled queued `submit`/`run` tasks no longer execute their bodies when a permit frees. Permits are also released exactly once when the task body throws under an inline executor, a rejected dispatcher reactivation now settles already-queued `submit`/`run`/`invoke` calls instead of leaving them pending, and async `invoke` cancellation is owned by a `FutureTask` again (a body-thrown `CancellationException` surfaces as `ExecutionException` with that cause)
- Fix `promesa.exec.bulkhead/bulkhead?` throwing NPE for every input; it now recognises both bulkhead types created by `promesa.exec.bulkhead/create`
- Restore propagation of inline task exceptions to the caller of the async bulkhead's Java `Executor.execute`, without returning a permit twice.
- Fix the async bulkhead's `px/exec` reporting of inline task failures and propagate a task dispatch rejection to the original `Executor.execute` caller when it occurs synchronously on the caller thread.
- Fix ClojureScript thenable assimilation hanging or throwing synchronously when the `then` getter or call throws, a throwing completion aborting sibling callbacks queued on the same promise, and rejected promises assimilating a promise-valued cause as a successful result instead of rejecting with it; JS `.finally` with a non-callable argument now preserves the original outcome instead of throwing synchronously
- Tooling: `promesa.tests.main` now runs every test namespace for the platform and exits non-zero on errors as well as failures
- Fix `promesa.exec/sleep` narrowing numbers and `Duration` values to 32-bit integers, so values beyond `Integer/MAX_VALUE` milliseconds (about 24.85 days) no longer throw `integer overflow`, and explicitly reject negative numbers and durations with `IllegalArgumentException`


## Version 12.1.0

- `promesa.exec/invoke` on executor contexts now interrupts the running task when the timeout expires or the waiting thread is interrupted (the task runs as a `FutureTask`), and also accepts executor keywords such as `:vthread` as context ([#178](https://github.com/funcool/promesa/issues/178))
- Add `promesa.core/async-doseq` (and `^:async` metadata support in `doseq`) to sequentially iterate JavaScript async iterables in ClojureScript, with `for await`-style iterator cleanup on errors ([#150](https://github.com/funcool/promesa/issues/150))
- Tooling: the build now reads the canonical version from the `VERSION` file (published Maven version is `<VERSION>-<git rev count>`), and `scripts/release.sh` automates tagging, Clojars publishing and the README install snippet
- Fix ClojureScript promise task draining: a throwing callback no longer corrupts sibling callbacks queued on the same promise, and plain-value recovery in `catch` over rejected promises now resolves downstream instead of rejecting with the recovered value ([#172](https://github.com/funcool/promesa/issues/172), [#176](https://github.com/funcool/promesa/issues/176))
- Fix ClojureScript promise settlement scheduling: callbacks queued on a pending promise now run after `resolve()`/`reject()` returns instead of synchronously inside it (Promises/A+ 2.2.4), so arbitrarily long `then` chains settle without overflowing the stack ([#175](https://github.com/funcool/promesa/issues/175))
- Fix ClojureScript `handle` returning a `Throwable` rejecting with that exception itself instead of an internal wrapper promise ([#171](https://github.com/funcool/promesa/issues/171))


## Version 12.0.1

- Fix deprecation warnings


## Version 12.0.0

- Mark the `promesa.exec.csp` namespace no longer experimental and unify all related protocols with the current naming style, removing the usage of `!` suffix from protocol function names. This is tecnicaly a **breaking change** but CSP was experimental and this kind of changes was expected. Still several csp helpers are marked as experimental on docs and they continue have that label.


## Version 12.0.0-RC1

BREAKING CHANGES:

- The `:name` option on `thread-factory` constructor helper now is interpreted as-is, without template interpolation; use the new `:prefix` for that purpose

- Remove Inst impl on Duration class; it's bad practice to make global and implicit type extensions at a library level, and that should never have been there

- Don't cancel pending puts on CSP channel close, allowing process flows without lossing messages

- Remove unwraping of `ExecutionException` and `CompletionException` exceptions on the JVM-only experimental helpers: `await!`, `await` and `with-dispatch!` macro (was a very bad decision because unwrapping removes the ability to know the real cause of the exception)


RELEVANT CHANGES:

- Add near 83x performance improvement on internal dynamic binding handling (more info https://github.com/funcool/promesa/pull/156)

- Simplify a broken/experimental Bulkhead API and add coherent documentation for it; it also adds the option to pass timeout

- Internal IAwaitable protocol is deprecated and replaced with IJoinable; we still preserve the old protocol for backward compatibility

- Deprecate several functions like `run!`, `exec!`, `submit!`, `resolve!`, `reject!`, `cancel!`, `await!` and probably other functions that have the `!` suffix. They are all replaced with the alternative name without the suffix. The internal protocols still continue use the same pattern for not make this a breaking change and the old symbols are still available for the same reason

- The `promesa.exec/set-name!` is replaced with `promesa.exec/set-thread-name`, preserving backward compatibility

OTHER CHANGES:

- Remove deprecated executors constructors (deprecated in v9)
- Add `p/join` helper, a cleaner name for the depracted `promesa.core/await!`
- Add default-on-timeout arity for `promesa.core/await`
- Add helper for properly unwrap concurrent exceptions: `promesa.util/unwrap-exception`
- Add performance improvement by removing extensive usage of `satisfies?` on promise coerce operation
- Fix incorrect promise coerce operation on `promesa.core/wait-all` and `promesa.core/wait-all*`
- Add csp/merge operation (jvm only)


## Version 11.0.678

- Fix internal coercion function (cljs only) that causes unexpected behavior on `all` method
- Add native suppor for `.finally` method on internal promise


## Version 11.0.674

- Restore `error` helper for backward compatiblity


## Version 11.0.671

- Fix issue on channel close operation (cljs only)


## Version 11.0.670

- Add minor performance optimizations to internal PromiseImpl (cljs only)


## Version 11.0.664

**Important Notice**

In this version, one of the problems that existed since the birth of this library has been corrected, related to the fact that the default implementation of js/Promise makes it impossible to nest promises. This fact has caused the library in the first place to have had a divergence with its counterpart in CLJ/JVM and, secondly, to the fact that mapcat-type operators could not be correctly implemented, making them practically useless.

With this version, the problem is fixed and while it cannot technically be considered a backwards compatibility break, some operators with promises will not function identically. Basically the magical auto-unwrapping of promises is gone.

Function docstrings have already been explicit about what they are expected to return, so if you've been relying on the js/Promise implementation detail in CLJS, it's possible that some pieces of code are broken, because now several operators already work the same way in CLJ and CLJS.

It should be said that only a set of operators has been really affected by the change. The Promise library exposes two styles of APIs:

- one that is designed to be used with the `->` (`then`, `catch`, `handle`, `finally`) macro and is intended to emulate the behavior of js/Promise and that api hasn't changed, keep going working as it worked;
- and the second style of api designed to be used with the `->>` macro (the `fmap`, `mcat`, `hmap`, `hcat`, `merr` and `fnly` functions, where already the contract was more strict); This is where this fix may have really affected the most since it makes it even stricter regarding the return values of the callbacks. As I have already commented before, the docstrings already had all this specified for a few versions.

**Breaking changes:**

- Rename `:async?` to `:async` prop on `fork-join-executor` for naming consistency
- Internal refactor of Bulkhead impl, with relevant change is: raises exception instantly on submitig task on a busy instance instead of returning a rejected completable future


**Relevant changes:**

- Add internal Promise implementation that allows promise inspection. That enables the `pending?` `done?` `resolved?` and `rejected?`  predicates to be used from CLJS
- Add `IDeref` implementation to promises (`@promise` or `(deref promise)` now can be used on CLJS in a nonblocking way, if promise is not fulfilled, `nil` will be returned)
- Expose almost all CSP API to CLJS (with the exception of go macros, because the JS runtime has no vthreads)
- Fix many bugs on current CSP impl
- Add first class support for errors on channels
- Add metadata support for channels
- Add `promesa.exec/get-thread-id` as replacement for the deprecated `thread-id` function.
- Add `promesa.exec/fn->thread` thread constructor
- Add `promesa.exec/thread-call` thread constructor (advanced version of `promesa.core/thread-call`) that creates unpooled threads
- Add `promesa.exec/set-name!` helper for set/update thread name
- Add `promesa.exec/get-name` helper for retrieve thread name
- Add `promesa.util/try!` macro helper that wrap expression into a try/catch block and return the result or exception as value
- Add `promesa.util/ignoring` macro helpet that wrap expression into a try/catch block and return the result or `nil` if exception is raised
- Add `promesa.exec.semaphore` (only on JVM) namespace with helpers for working with Semaphore instances
- Add semaphore based bulkhead implementation
- Fix GraalVM support thanks to @borkdude


## Version 10.0.594

- Enable creation of virtual threads on `promesa.exec/thread` low-level macro.
- Change internal vars naming for checking if the Virtual Threads ara available.
- Properly unwrap completion exception on finally.
- Define cljs Scheduler type statically, with deftype instead of reify (bacause of https://clojure.atlassian.net/browse/CLJS-3207)
- Update github actions

## Version 10.0.582

- Add `once-buffer` (analogous to core.async `promise-buffer`).
- Fix incorrect handling of terminating transducers on channels.

## Version 10.0.575

- Add `expanding-buffer` as more flexible alternative to `fixed-buffer`.
- Use `expanding-buffer` by default on channels initialized with buffer size.
- Fix unexpected exception when channel is used with mapcat transducer.

## Version 10.0.571

- Revert deprecation of `then'` and `chain'`
- Add **experimental** `promesa.core/wait-all` helper


## Version 10.0.570

- Add `promesa.exec.csp/mult*` alternative multiplexer constructor more similar to the `clojure.core.async/mult` one
- Fix `promesa.exec/run!` and `promesa.exec/submit!`; make them respect the `promesa.exec/*default-executor*` dynamic var value when no explicit executor is provided
- Improve internal implementation of `promesa.core/loop` macro (making it a little bit more efficient
- Add general purpose `promesa.core/await!` and `promesa.core/await` helpers that serves for blocking current thread waiting the termination/completion of some resource; (**EXPERIMENTAL**, **JVM only**, look at ref-docs for details). Implemented by default for `Thread`, `CountDownLatch`, `CompletionStage` and `CompletableFuture`.
- Reimplement `promesa.exec.csp/pipe` using promise API; removing internal go-block and make it more friendly to non-vthread JVM.
- Reimplement `promesa.exec.csp/onto-chan!` using promise API; removing internal go-block and make it more friendly to non-vthread JVM.

BREAKING CHANGE ON EXPERIMENTAL CSP API:

- Make `put!` as blocking API, and move future returning api to `put`.
- Make `take!` as blocking API, and move future returning api to `take`.


## Version 10.0.544

**This release includes internal protocols changes that breaks compatibility. If you are using only public API, you should not be affected.**

- Deprecate undocumented `promesa.core/chain'` function
- Deprecate undocumented `promesa.core/catch'` function
- Deprecate `promesa.core/error` alias to `catch`
- Improve efficiency in the `promesa.core/any` implementation
- Remove undocumented `promesa.core/err` alias.
- Add `promesa.core/hmap` and `promesa.core/hcat` functions (in the same family as `promesa.core/handle` but with arguments in inverse order and no automatic unwrapping)
- Add `promesa.core/fmap` convenience alias for `promesa.core/map`
- Add `promesa.core/merr` (inverse ordered arguments and no automatic unwrapping version of `promesa.core/catch`)
- Fix `promesa.exec.csp/!<` arguments (thanks to @alexandergunnarson)
- Add `promesa.exec.csp/go-chan` convenience macro (thanks to @alexandergunnarson for the suggestion)
- Add `promesa.exec/thread?` function
- Update documentation related to all new related functions


## Version 9.2.542

- Add `promesa.core/mcat`, a shorter alias for `mapcat`
- Add `promesa.core/hmap`, a shorter alias for `handle` with inverted arguments (for `->>`)
- Add `promesa.core/fnly`, a shorter alias for `finally` with inverted arguments (for `->>`)
- Add `promesa.exec.bulkhead/bulkhead?` predicate.
- Add arity 0 for `promesa.exec/interrupt!` function (interrupts the current thread).


## Version 9.2.541

BREAKING CHANGES:

They are very recent additions and may be considered experimental, but still worth mentioning as breaking change:

- Rename `px/thread-interrupted?` to `px/interrupted?`
- Rename `px/interrupt-thread!` to `px/interrupt!`
- Move   `promesa.exec.csp/sleep` to `px/sleep`

Other changes:

- Add `px/shutdown?` predicate
- Make `px/sleep` accept number (in milliseconds) and duration instance
- Make the `px/shutdown!` and `px/shutdown-now!` CLJ only


## Version 9.1.540

- Minor consistency fix on `px/thread` macro parameters
- Fix consistency issues on naming for internal thread factory helpers (this may **BREAKING CHANGE** if you are using the internal factory helpers).

## Version 9.1.539

- Set the `px/thread` by default the daemon flag to true


## Version 9.1.538

- Add `px/current-thread` helper function
- Add `px/thread-interrupted?` helper function
- Add `px/interrupt-thread!` helper function
- Add `px/join!` helper function
- Add `px/thread-id` helper function
- Add `px/thread` low-level macro for create non-pooled threads


## Version 9.1.536

- Assign default parallelism to scheduled executor (based on CPUs).
- Add channels & csp pattern (experimental).
- Restructurate documentation and improve many docstrings.

## Version 9.0.518

- Forward dynamic bindings for `pmap`.
- Forward dynamic bindings for `with-dispatch`
- Add minor internal adjustments to bulkhead.


## Version 9.0.507

- Replace previously introduced `ConcurrencyLimiter` (java impl) with `Bulkhead` (100% clojure impl; cljs not suported but contributions welcome to port it to cljs if someone consider it can be useful).
- Fix `promesa.core/wrap`; it now only wraps if the value is not a promise instance
- Add `promesa.exec/pmap`; a simplified `clojure.core/pmap` analogous function that allows use a user specified executor (thanks to the dynamic vars) (EXPERIMENTAL)
- Add `promesa.exec/with-executor` helper macro for easily bind a new value to the `*default-executor*` and optionally close it on lexical scope ending (EXPERIMENTAL)


## Version 9.0.494

Date: 2022-10-31

- Add missing classes to repository


## Version 9.0.493

Date: 2022-10-31

- Minor documentation updates.
- Make it work again as git dep.


## Version 9.0.489

Date: 2022-10-18

- Minor fixes on concurrency limiter hook fns.


## Version 9.0.488

Date: 2022-10-17

- Add more usability fixes on concurrencly limiter



## Version 9.0.486

Date: 2022-10-17

- Make usability and observability improvements to concurrency limiter


## Version 9.0.485

Date: 2022-10-17

- Exclude limiter from CLJS.
- Make `-run!` protocol method be implemented in terms of `-submit!`.
- Make ConcurrencyLimiter implement the IExecutor protocol.


## Version 9.0.481

Date: 2022-10-17

- Rewrite ConcurrencyLimiter for make it more clojure frendly.
- Expose the **experimental** API for the ConcurrencyLimiter class.
- Officially drop support for JDK <= 8


## Version 9.0.477

Date: 2022-10-15

- Change the license from BSD-2 to MPL-2.0
- Remove from CLJS: IState protocol and all related public API; that functions already does not works on cljs becuase of platform promise limitations, so we decided to just exclude them from cljs and saves some bytes
- Simplify `pending?` impl in JVM
- Add experimental (JVM only) ConcurrencyLimiter class

## Version 9.0.471

Date: 2022-10-09

- Fix warnings on cljs compilation
- Fix issues with 0 arg on thread factory functions
- Minor fix on `p/thread` macro, now it uses unbounded cached thread pool instead of the default one.

## Version 9.0.470

Date: 2022-10-06

Bug fixes:

- Fix reader conditional typo that prevents `default-forkjoin-thread-factory` to be defined (thansk to @mainej).

## Version 9.0.466

Date: 20220-10-06

Changes `promesa.core` ns:

- Add `thread-call` helper.
- Add `thread` macro (analogous to the `clojure.core.async/thread`)
- Add `thread-call` function (analogous to the `clojure.core.async/thread-call`)
- Add `vthread` macro (only on JDK19 with Preview enabled).
- Add `vthread-call` function (only on JDK19 with Preview enabled).
- Make the `future` and `thread` macros aware of var bindings.
- Make the `create` promise factory catch all exceptions.

Changes to `promesa.exec` ns:

- Add `thread-per-task-executor` executor factory functon (JDK19 with Preview).
- Add `vthread-per-task-executor` executor factory functon (JDK19 with Preview).

## Version 9.0.462

Date: 2022-10-02

BREAKING CHANGES:

- The `promesa.exec/counted-thread-factory` is renamed to `promesa.exec/default-thread-factory` and the call signature is changed.
- The `promesa.exec/forkjoin-named-thread-factory` has is renamed to `promesa.exec/default-forkjoin-thread-factory` and the call signature is changed.
- The `future` macro has changed to does not automatically unwrap returned promises. This is change is motivated for make it behave in the same way as `clojure.core/future` as `promesa.core/future` expects to be a replacement for it.

Enhancements:

- Deprecate all the `*-pool` executors constructors in favour of new variants called with the same name and the `-executor` prefix. The new constructor functions are all uniform with call signature.
- Add promise aware, simplified version of `doseq` (thanks to @borkdude).
- Add proper docstring for `with-dispatch` macro.

Bug fixes:

- Make the completable-future returned by `p/future` macro trully cancellable.


## Version 8.0.450

Date: 2022-02-24

- Add `with-redefs` macro to clj-kondo config (thanks to @eccentric-j)


## Version 8.0.446

Date: 2022-02-23

- Make `promise?` to check for IPromise protocol instead of concrete types. Now it should more easy extend promise to other promise like types.
- Rename `promise.core/do!` macro to `promise.core/do` (backward compatible, previous macro still in the codebase)
- Add promise aware `with-redefs` macro (thanks to @eccentric-j)


## Version 7.0.444

Date: 2022-02-22

- REVERT: Make `promise?` to check for IPromise protocol instead of concrete types. Because the impl was wrong.


## Version 7.0.443

Date: 2022-02-22

- Add better builtin clj-kondo config (thanks to @wilkerlucio)
- Make `promise?` to check for IPromise protocol instead of concrete types.
- Add `promesa.exec/with-dispatch` macro.


## Version 7.0.437

Date: 2022-02-21

- Make the `bind` function behave as it should behave (like bind and not being `then` alias). **This is technically a breaking change**, the `bind` function should have been implemented in terms of `bind` operation and not be an alias for `then`.

## Version 6.1.436

Date: 2022-02-16

- Add builtin clj-kondo config (thanks to @wilkerlucio)


## Version 6.1.434

Date: 2022-02-12

- Add `as->` threading macro (thanks to @wilkerlucio)


## Version 6.1.431

Date: 2022-02-03

- Add `->` and `->>` threading macros (thanks to @wilkerlucio)



## Version 6.0.2

Date: 2021-06-01

- Fix `timeout` internal timeout handling.
- Fix nil and Object handling on JVM (make it work in the same way as in CLJS)


## Version 6.0.1

Date: 2021-05-13

- Fix wrong params handling on `scheduled-pool` function.


## Version 6.0.0

Date: 2020-10-01

Relevant changes:

- Add missing `-then` impl for `default` object (fixes issues of `promesa.core/then` chain function with promises that does not inherito from `js/Promise`).

- Remove already deprecated for a while the `alet` alias to `let` macro (the migration should be a simple find-and-replace).

- Add forkjoin-pool and factory helpers to `promesa.exec` ns.



## Version 5.1.0

Date: 2020-02-05

Relevant changes:

- Reimplement `loop/recur` (make its scheduling extensible and by default it uses the common thread pool for scheduling body execution for prevet stack overflow).
- Add `promesa.core/*loop-run-fn*` dynamic var for cases when you need customize where the loop/recur body exection is scheduled.
- Fix many reflection warnings.


## Version 5.0.0

Date: 2020-01-10

Relevant changes:

- Internal protocol improvements.
- Enable automatic flatten on `catch` and `handle` (enabling the same semantic than `then` function).
- Add `catch'` variant for cases when you sure that funcion always return a plain value (and not promise).
- Bug fix on `promesa.core/plet`.
- Wrap the body of `promesa.core/let` with `promesa.core/do!` macro.
- Wrap the body of `promesa.core/plet` with `promesa.core/do!` macro.


## Version 4.0.2 ##

Date: 2019-10-03

- Invalid 4.0.1 release.


## Version 4.0.1 ##

Date: 2019-10-03

- Minor code simplication
- cljdoc integration


## Version 4.0.0 ##

Date: 2019-10-01

Relevant changes (many **breaking changes** that affects functions and macros that are not heavily used):

- Remove the ability to create a promise using factory function with `promise` constructor (now this responsability is delegated to the `create` function, see below).

- Remove the old `do*` macro.
- Add `do!` macro (that should have been the `do*` from the begining). It treats each individual expression as a expression that evaluates to promise and executes serially awaiting each expression. Returns a promise resolved to the result of the last expression, ignoring all intermediate results.

```clojure
(require '[promesa.core :as p])

(p/do! (expr1)
       (expr2)
       (expr3))

;; That is roughtly equivalent to:

(p/alet [_ (expr1)
         _ (expr2)]
  (expr3))
```

- Refactor execution strategy: before this change all the chained callback functions (with `map`, `then`, etc..) they were running in a separated (async) microtask (forkJoinPool on the jvm). Now **promesa** does not makes any asumption about this and delegate this decision to the user of this library.

  **What are the implications for the end user?:** In terms of api changes, **nothing**; all the public api is the same. The main change consists in the execution semantics. Now all the chained functions (by default) will be executed in the calling/resolver thread instead of a new task for each step. This will leverage a better performance and less latency on all chain execution.

  Also, **promesa** exposes additional arities to `map`, `then`, `bind` and `mapcat` for provide a custom executor service if you need it.

  The `promise` and `deferred` (read more below) promise constructors also accepts a new arity for specify the executor where evaluate the factory function or promise resolution (by default is in the calling thread).

  **The execution semantic changes are only relevant on the JVM, on cljs nothing is changed.**

- Rewrite `finally` function: now receives a promise and a function (potentiall side-effectful) that will receive resolved value as first argument if the promise is resolved or exception as second argument if promise is rejected. The return value is ignored. It always returns the same promise (like identity function).

- Remove 0 arity from `promise` function (now is delegated to `deferred`)
- Remove `schedule` function from `promesa.core` (replaced by `promesa.exec/schedule`).
- Remove `extend-promise!` from `promesa.core` (still available in `promesa.impl`).
- Remove `set-default-promise!` helper (the user can do the same without the helper).
- Remove `attempt` function (not useful).
- Remove `branch` function (not useful).

New features and not breaking changes and fixes:

- Add `create` promise constructor, a facility for create a promise using a factory function (before this is done passing a function to `promise`).
- Add `deferred` promise constructor. The main purpose of this constructor is creating an empty promise ready to be resolved or rejected externally (using `resolve!` and `reject!`).
- Add `handle` chain function: is some kind of combination of `then'` and `catch`. It chains a function to be executed when the promise is either normally or rejected (with first argument with resolved value (or nil) and second argument with the exception (or nil) if promise is rejected). Returns the promise resolved with the return value of the chained function. Does not flatten the result.
- Add `then'` chain function. Is a variant of `then` function that does not flatten the result (a more performant variant).
- Add `chain'` chain function helper. Is a `chain` variant that does not flatten the result (a more performant variant).
- Rename `alet` to `let` (`alet` is stil awailable as alias for backward compatibility).
- Add `plet` as syntactic abstraction/sugar for `all` composition operator.
- Add `race` composition operator.
- Add `run!` function (a promise aware `run!` variant).
- Add `promesa.exec` namespace with Executors & Schedulers abstractions.
- Add `future` macro (analogous to `clojure.core/future` that returns promise instance instead of Future, also works in cljs) that uses `promesa.exec` behind the schenes.
- Improve `let` macro making it safe to synchronos exception that can be raised from the first evaluated expression. Now all exception raised inside `let` returs properly rejected promise.
- Add `loop/recur` syntax abstraction.


## Version 3.0.0 ##

Date: 2019-08-21

This is a **breaking change** release; even though the majority of public (not experimental) api is not affected. Relevant changes are:

- Remove `promesa.async` and `promesa.async-cljs` namespaces. They was experimental and finally they don't demonstrate to be useful in comparison to the complexity that they introduce.

Other changes:

- Allow use promise on GraalVM native compilation.
- Make promesa compatible with thenable objects (see issue #66).
- Simplified `alet` macro implementation; it's no longer needs `await` for wait promise binding resolution.


## Version 2.0.1 ##

Date: 2019-03-30

Yo now can create an empty promise (without a factory function) and resolve or reject it using the new functions: `resolve!` `reject!`.

Example:

```clojure
(require '[promesa.core :as p])

(let [pr (p/promise)]
  ;; do something
  (p/resolve! pr 2))
```


## Version 2.0.0 ##

Date: 2019-02-19

This is a **breaking change** release. Finally bluebird is gone in favour of using the ES6 builtin Promise object. This removes the overhead (in size) of the additional external library.

The reason of using bluebird initially was because native promises performed badly, but in new versions javascript engines the performance and memory usage is improved significantly. In any case you can still use the bluebird if you want, thanks to the new functions:

- `set-default-promise!`: enables the user setting up a custom promise constructor as default one for *promesa* library.
- `extend-promise!`: enables the user to use a custom promise implementation with *promesa* library abstractions.

Other (also probably breaking) changes:

- `timeout` is now implemented in terms of internal scheduler facilities (bluebird impl was used previously) and it is now available for clojure (jvm).
- `any` is reimplemented in clj/cljs and now accepts an additional argument for setting the default return value if promise is resolved. If default value is not provided, an ExceptionInfo will be throwed.


## Version 1.9.0 ##

Date: 2018-08-03

- Update bluebird bundle to 3.5.0
- Update dependencies.
- Fix some issues on async macro (jvm only).
- Fix issue with interop on alet macros.


## Version 1.8.1 ##

Date: 2017-04-20

- Remove `_` character from internal assets directory. That fixes incompatibilities with cordova/android build tools.


## Version 1.8.0 ##

Date: 2017-02-21

- Update bluebird to 3.4.7
- Fix wrong impl of sync introspection (on cljs).
- Fix wrong impl of delay function (on cljs).
- Fix behavior difference of `then` function on clj in respect to cljs.
- Avoid compiler warnings caused by .finally/.catch
- Add safer await detection on `async` macro (on cljs).


## Version 1.7.0 ##

Date: 2016-12-18

- Fix clojure `finally` implementation.
- Minor internal refactor. Public api should be fully backward compatible.


## Version 1.6.0 ##

Date: 2016-11-02

- Add `async` macro that uses `core.async` machinary in order to build `go` like macro and allow to have fully async/await syntax.
- Update bluebird to 3.4.6 (cljs underlying promise impl library).
- Add support experimental support for native promises and other thenables.
- Remove usage of `clj->js` and `js->clj` functions.


## Version 1.5.0 ##

Date: 2016-08-18

- Make promise aware of clojure dynamic binding context (clj only).


## Version 1.4.0 ##

Date: 2016-07-10

- Update bluebird to 3.4.1
- Add missing Promise alias on externs (that fixes unexpected exceptions on advanced compilation modes).


## Version 1.3.1 ##

Date: 2016-06-08

- Remove reflection warnings.


## Version 1.3.0 ##

Date: 2016-06-08

- Update bluebird to 3.4.0
- Improve internal impl (now splitted in few namespaces).
- Fix bug in `finally` combinator function.
- Add `do*` promise constructor (analogous to `Promise.attempt`).
- Remove `promise.monad` namespace.


## Version 1.2.0 ##

Date: 2016-05-20

- Add more bluebird externs.
- Docstrings improvements.
- Update bluebird to 3.3.5


## Version 1.1.1 ##

Date: 2016-03-19

- Fix wrong call on IPrintWriter impl.
- Add noConflict to externs.
- Update cljs compiler to 1.8.34.


## Version 1.1.0 ##

Date: 2016-03-18

- Add `err` and `error` alias as `catch` analougous function that has the parameters inverted in the same way as `map` and `mapcat`.


## Version 1.0.0 ##

Date: 2016-03-17

- Add scheduler abstraction.
- Add `map` function.
- Add `mapcat` function.
- Update bluebird to 3.3.4.
- Remove wrapping logic from -bind impl.


## Version 0.8.1 ##

Date: 2016-02-13

- Remove cats imports from core ns that causes import exception.


## Version 0.8.0 ##

Date: 2016-02-13

- BREAKING CHANGE: Cats is no longer requred dependency. If you want use it you need import the `promesa.monad` ns.
- Update bluebird to 3.3.0 (cljs).
- Add bultin support for `async/await` like syntax.


## Version 0.7.0 ##

Date: 2016-01-08

- Update bluebird to 3.1.1 (cljs).
- Add better externs (with type annotations) (cljs).
- Update cats dependency to 1.2.1.


## Version 0.6.0 ##

Date: 2015-12-03

Important changes:

- Add clojure support (only with JDK8). Tha implies major code refactor. The public api should be mostly backwad compatible but it is possible regressions.

Other changes:

- Update the cljs compiler version to 1.7.189
- Update cats library to 1.2.0


## Version 0.5.1 ##

Date: 2015-09-27

- Add 'branch' combinator


## Version 0.5.0 ##

Date: 2015-09-18

- Update cats to 1.0.0
- Adapt code to cats 1.0.0 breaking changes.
- Add more tests.
- Remove spread operator beacuse it is no longer needed (you can use clojure destructuring with `then` combinator.
- Start using the `-name` protocol naming convention.
- Update bluebird to 2.10.0


## Version 0.4.0 ##

Date: 2015-08-18

- Update cats dependency to 0.6.1


## Version 0.3.0 ##

Date: 2015-08-02

- Update bluebird version to 2.9.34
- Update cljs compiler version to 1.7.28
- Start using cljs compiler own compilation facilities instead of lein-cljsbuld.
- Now requires the clojurescript >= 1.7.28


## Version 0.2.0 ##

Date: 2015-07-18

- Remove all method related to cancellable promises.
- Implement everything in terms of protocols.
- Update bluebird version to 2.9.33


## Version 0.1.3 ##

Date: 2015-06-13

- Go back to use leiningen.
- Update bluebird version to 2.9.27


## Version 0.1.2 ##

Date: 2015-05-16

- Update bluebird version to 2.9.25
- Start using boot instead of leiningen


## Version 0.1.1 ##

Date: 2015-04-16

- Update bluebird version to 2.9.23


## Version 0.1.0 ##

Date: 2015-03-28

- First relase.
