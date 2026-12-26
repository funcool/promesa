"use strict";

goog.provide("promesa.impl.promise");
goog.provide("promesa.impl.promise.PromiseImpl");
goog.provide("promesa.impl.promise.CancellationError");

goog.scope(function() {
  const self = promesa.impl.promise;
  const root = goog.global;

  const PENDING = Symbol("state/pending");
  const RESOLVED = Symbol("state/resolved");
  const REJECTED = Symbol("state/rejected");

  const QUEUE = Symbol("queue");
  const STATE = Symbol("state");
  const VALUE = Symbol("value");
  const REJECTION_HANDLED = Symbol("rejection-handled");

  const RESOLVE_TYPE_FLATTEN = Symbol("resolve-type/flatten");
  const RESOLVE_TYPE_BIND = Symbol("resolve-type/bind");
  const RESOLVE_TYPE_MAP = Symbol("resolve-type/map");

  const defaultResolveMapHandler = (v) => v;
  const defaultResolveBindHandler = (v) => self.resolved(v);
  const defaultResolveFlattenHandler = (v) => self.coerce(v);

  const defaultRejectHandler = (c) => {
    throw c;
  };

  class CancellationError extends Error {}

  class PromiseImpl {
    constructor (val) {
      this[QUEUE] = [];
      this[STATE] = PENDING;
      this[VALUE] = undefined;
      this[REJECTION_HANDLED] = false;

      if (val !== undefined) {
        transition(this, RESOLVED, val);
      }
    }

    get state () {
      return this[STATE];
    }

    get value () {
      return this[VALUE];
    }

    then (resolve, reject) {
      this[REJECTION_HANDLED] = true;
      const deferred = new PromiseImpl();

      this[QUEUE].push({
        type: RESOLVE_TYPE_FLATTEN,
        resolve: resolve ?? defaultResolveMapHandler,
        reject: reject ?? defaultRejectHandler,
        deferred: deferred,
        // metadata: {
        //   origin: goog.getUid(this),
        //   dest: goog.getUid(deferred)
        // }
      });

      // console.log("then",
      //             "uid:", goog.getUid(this),
      //             "return-uid:", goog.getUid(deferred),
      //             "state:", this[STATE],
      //             "value:", fmtValue(this[VALUE]));

      process(this);
      return deferred;
    }

    catch (reject) {
      return this.then(null, reject);
    }

    finally (f) {
      if (!isFunction(f)) {
        // Standard JS: a non-callable argument is treated as absent.
        // Use fmap (no flattening) so a resolved value that is itself
        // a thenable is preserved as-is instead of being waited on.
        return this.fmap();
      }
      // Standard JS finally: wait for the callback result, then
      // restore the original outcome unless the callback throws or
      // returns a rejected promise, which supersedes it.
      return this.then(
        (value) => self.coerce(f()).fmap(() => value),
        (cause) => self.coerce(f()).fmap(() => { throw cause; }));
    }

    fmap (resolve, reject) {
      this[REJECTION_HANDLED] = true;
      const deferred = new PromiseImpl();

      this[QUEUE].push({
        type: RESOLVE_TYPE_MAP,
        resolve: resolve ?? defaultResolveMapHandler,
        reject: reject ?? defaultRejectHandler,
        deferred: deferred,
        // metadata: {
        //   origin: goog.getUid(this),
        //   dest: goog.getUid(deferred)
        // }
      });

      // console.log("fmap",
      //             "uid:", goog.getUid(this),
      //             "return-uid:", goog.getUid(deferred),
      //             "state:", this[STATE],
      //             "value:", fmtValue(this[VALUE]));

      process(this);
      return deferred;
    }

    fbind (resolve, reject) {
      this[REJECTION_HANDLED] = true;
      const deferred = new PromiseImpl();

      this[QUEUE].push({
        type: RESOLVE_TYPE_BIND,
        resolve: resolve ?? defaultResolveBindHandler,
        reject: reject ?? defaultRejectHandler,
        deferred: deferred,
        // metadata: {
        //   origin: goog.getUid(this),
        //   dest: goog.getUid(deferred)
        // }
      });

      // console.log("fbind",
      //             "uid:", goog.getUid(this),
      //             "return-uid:", goog.getUid(deferred),
      //             "state:", this[STATE],
      //             "value:", fmtValue(this[VALUE]));

      process(this);
      return deferred;
    }

    handle (fn, resolveType) {
      this[REJECTION_HANDLED] = true;
      this.observe(fn, resolveType);
    }

    // Internal settlement observers do not assume responsibility for
    // a rejection and must not create a discarded derived promise.
    observe (fn, resolveType) {
      resolveType = resolveType ?? RESOLVE_TYPE_MAP;

      this[QUEUE].push({
        type: resolveType,
        resolve: defaultResolveMapHandler,
        reject: defaultRejectHandler,
        complete: fn,
        // metadata: {
        //   origin: goog.getUid(this),
        //   dest: goog.getUid(this)
        // }
      });

      process(this);
    }

    // Deferred Methods

    resolve(value) {
      if (this[STATE] === PENDING) {
        // console.log(":: [deferred:resolve]",
        //             "uid:", goog.getUid(this),
        //             "value:", fmtValue(value));

        transition(this, RESOLVED, value);
      }
      return null;
    }

    reject(cause) {
      if (this[STATE] === PENDING) {
        // console.log(":: [deferred:reject]",
        //             "uid:", goog.getUid(this),
        //             "value:", fmtValue(cause));
        transition(this, REJECTED, cause);
      }
      return null;
    }

    isPending() {
      const state = this[STATE];
      return state === PENDING;
    }

    isResolved() {
      const state = this[STATE];
      return state === RESOLVED;
    }

    isRejected() {
      const state = this[STATE];
      return state === REJECTED;
    }

    isCancelled() {
      const state = this[STATE];
      const value = this[VALUE];
      return (state === REJECTED && isCancellationError(value));
    }

    cancel() {
      this.reject(new CancellationError("promise cancelled"));
    }
  }

  const nextTick = (() => {
    if (typeof root.Promise === "function") {
      const resolved = Promise.resolve(null);
      return function queueMicrotaskWithPromise(f, p) {
        resolved.then(() => f(p));
      };
    } else if (typeof root.setImmediate === "function") {
      return root.setImmediate;
    } else if (typeof root.setTimeout === "function") {
      return (f, p) => root.setTimeout(f, 0, p);
    } else {
      // console.error("No nextTick. How we gonna do this?");
      return (f, p) => f.call(this, p);
    }
  })();

  function isCancellationError(v) {
    return v instanceof CancellationError;
  }

  function fmtValue (o) {
    if (isThenable(o)) {
      return `<PROMISE:${goog.getUid(o)}>`;
    } else if (o instanceof Error) {
      return `<EXCEPTION:'${o.message}'>`;
    } else if (o === null || o === undefined) {
      return `${o}`;
    } else if (typeof o === "function") {
      return `<FN:${goog.getUid(o)}>`;
    } else {
      return `${o.toString()}`;
    }
  }

  function isFunction (o) {
    return typeof o === "function";
  }

  function isThenable (o) {
    try {
      if (goog.isObject(o)) {
        const thenFn = o.then;
        return isFunction(thenFn);
      } else {
        return false;
      }
    } catch (e) {
      return false;
    }
  }

  function constantly(v) {
    return () => v;
  }

  function identity (v) {
    return v;
  }

  function isPromiseImpl (v) {
    return v instanceof PromiseImpl;
  }

  // Settle a task by its known state, never by the truthiness of the
  // value/cause pair: falsy rejection reasons (nil, false, 0, "")
  // must reject, not resolve. Internal tasks carry their deferred;
  // public `handle` tasks keep the (value, cause) callback contract.
  function settleTask(task, state, value) {
    if (task.deferred) {
      if (state === REJECTED) {
        task.deferred.reject(value);
      } else {
        task.deferred.resolve(value);
      }
    } else if (task.complete !== undefined) {
      if (state === REJECTED) {
        task.complete(null, value);
      } else {
        task.complete(value, null);
      }
    }
  }

  // Assimilate a thenable, guarding the `then` getter and call: a
  // throwing getter or `then` settles through the rejected callback
  // instead of escaping the drain or hanging. First settlement wins.
  // Returns false when the value is not a thenable at all.
  function assimilateThenable(value, onResolved, onRejected) {
    if (!goog.isObject(value)) {
      return false;
    }
    let thenFn;
    try {
      thenFn = value.then;
    } catch (e) {
      onRejected(e);
      return true;
    }
    if (!isFunction(thenFn)) {
      return false;
    }
    let settled = false;
    const resolveCb = (v) => {
      if (!settled) {
        settled = true;
        onResolved(v);
      }
    };
    const rejectCb = (c) => {
      if (!settled) {
        settled = true;
        onRejected(c);
      }
    };
    try {
      thenFn.call(value, resolveCb, rejectCb);
    } catch (e) {
      if (!settled) {
        settled = true;
        onRejected(e);
      }
    }
    return true;
  }

  function process(p) {
    if (p[STATE] === PENDING) return;
    nextTick(processNextTick, p);
    return p;
  }

  function processNextTick(p) {
    if (p[QUEUE].length === 0) return;

    const pstate = p[STATE];
    const pvalue = p[VALUE];

    // console.log(":: process:",
    //             "uid:", goog.getUid(p),
    //             "queue:", p[QUEUE].length,
    //             "state:", p[STATE],
    //             "value:", fmtValue(p[VALUE]));

    while (p[QUEUE].length) {
      // The outcome (state/rvalue) is task-local: each task is
      // computed only from the source promise state/value and its own
      // handler, never from the outcome of a previous task in the
      // same queue (several independent chains may share the same
      // source promise, e.g. the shared NULL_PROMISE).
      const task = p[QUEUE].shift();
      let state, rvalue;

      try {
        if (pstate === RESOLVED) {
          rvalue = task.resolve(pvalue);
          state = RESOLVED;
        } else if (pstate === REJECTED) {
          if (task.reject === defaultRejectHandler) {
            // Same outcome as calling defaultRejectHandler (which
            // rethrows the cause, see the catch block below), without
            // the cost of throwing.
            state = REJECTED;
            rvalue = pvalue;
          } else {
            rvalue = task.reject(pvalue);
            state = RESOLVED;
          }
        } else {
          rvalue = new TypeError("invalid state");
          state = REJECTED;
        }
      } catch (e) {
        state = REJECTED;
        rvalue = e;
      }

      // console.log(":: process-task:",
      //             task.metadata,
      //             "rvalue:", fmtValue(rvalue),
      //             "type:", task.type);

      try {
        resolveTask(task, state, rvalue);
      } catch (e) {
        // A throwing completion (e.g. a user `handle` callback) must
        // not abort the remaining tasks in this settlement batch.
      }
    }
  }

  function resolveTask(task, state, value) {
    if (task.deferred === undefined && task.complete === undefined) return;

    if (state === REJECTED) {
      // A rejection settles directly with its cause: never inspect the
      // cause as a thenable, it may itself be a promise or carry a
      // throwing `then` getter.
      settleTask(task, REJECTED, value);
    } else if (task.type === RESOLVE_TYPE_MAP) {
      settleTask(task, state, value);
    } else if (task.type === RESOLVE_TYPE_FLATTEN) {
      if (isPromiseImpl(value)) {
        const inner = value;
        inner.handle((v, c) => {
          const innerState = inner[STATE];
          resolveTask(task, innerState, innerState === REJECTED ? c : v);
        });
      } else if (assimilateThenable(value,
                                     (v) => resolveTask(task, RESOLVED, v),
                                     (c) => resolveTask(task, REJECTED, c))) {
        // Thenable assimilation owns the settlement.
      } else {
        settleTask(task, state, value);
      }
    } else if (task.type === RESOLVE_TYPE_BIND) {
      if (isPromiseImpl(value)) {
        const inner = value;
        inner.handle((v, c) => {
          const innerState = inner[STATE];
          settleTask(task, innerState, innerState === REJECTED ? c : v);
        });
      } else if (assimilateThenable(value,
                                    (v) => settleTask(task, RESOLVED, v),
                                    (c) => settleTask(task, REJECTED, c))) {
        // Thenable assimilation owns the settlement.
      } else {
        settleTask(task, REJECTED, new TypeError("expected thenable"));
      }
    } else {
      settleTask(task, REJECTED, new TypeError("internal: invalid resolve type"));
    }
  }

  function transition(p, state, value) {
    // console.log(">> transition",
    //             "uid:", goog.getUid(p),
    //             "from-state:", p[STATE],
    //             "to-state:", state,
    //             "value:", fmtValue(value),
    //             "queue:", p[QUEUE].length);

    if (p[STATE] === state ||
        p[STATE] !== PENDING) {
      return;
    }

    p[STATE] = state;
    p[VALUE] = value;

    // Schedule only handlers registered before settlement in this batch.
    if (p[QUEUE].length) {
      const batch = {[STATE]: state, [VALUE]: value, [QUEUE]: p[QUEUE]};
      p[QUEUE] = [];
      process(batch);
    }

    if (state === REJECTED) {
      nextTick(checkUnhandledRejection, p);
    }
  }

  function checkUnhandledRejection(p) {
    if (!p[REJECTION_HANDLED] &&
        typeof self.unhandledRejectionHandler === "function") {
      try {
        self.unhandledRejectionHandler(p[VALUE], p);
      } catch (e) {
        // A throwing handler must not abort the microtask queue.
      }
    }
  }

  self.PromiseImpl = PromiseImpl;
  self.CancellationError = CancellationError;
  self.isCancellationError = isCancellationError;

  self.deferred = () => {
    return new PromiseImpl();
  };

  const NULL_PROMISE = new PromiseImpl(null);

  self.resolved = function resolved (value) {
    if (value === null) {
      return NULL_PROMISE;
    } else {
      const p = new PromiseImpl();
      p[STATE] = RESOLVED;
      p[VALUE] = value;
      // console.log("++ [resolved]", "uid:", goog.getUid(p), "value:", value);

      return p;
    }
  };

  self.unhandledRejectionHandler = null;
  self.setUnhandledRejectionHandler = function (handler) {
    self.unhandledRejectionHandler = handler;
  };

  self.rejected = function rejected (reason) {
    const p = new PromiseImpl();
    p[STATE] = REJECTED;
    p[VALUE] = reason;
    nextTick(checkUnhandledRejection, p);

    // console.log("++ [rejected]", "uid:", goog.getUid(p), "value:", fmtValue(reason));

    return p;
  };

  self.all = function all (promises, failFast) {
    const deferred = self.deferred();
    const results = new Array(promises.length);
    const causes = new Array(promises.length);
    const rejected = new Array(promises.length).fill(false);
    let pending = promises.length;
    if (pending === 0) {
      deferred.resolve(results);
      return deferred;
    }
    // Attach a reaction to every element synchronously (like
    // Promise.all and race): lazily attaching after earlier elements
    // settle would let already-rejected elements pass their
    // unhandled check before being marked handled.
    promises.forEach((item, index) => {
      const coerced = self.coerce(item);
      coerced.handle((v, c) => {
        if (coerced[STATE] === REJECTED) {
          causes[index] = c;
          rejected[index] = true;
          if (failFast) {
            deferred.reject(c);
          }
        } else {
          results[index] = v;
        }
        pending -= 1;
        if (pending === 0) {
          if (failFast) {
            deferred.resolve(results);
          } else {
            const firstRejected = rejected.indexOf(true);
            if (firstRejected >= 0) {
              deferred.reject(causes[firstRejected]);
            } else {
              deferred.resolve(results);
            }
          }
        }
      });
    });
    return deferred;
  };

  self.allInOrder = function allInOrder (promises) {
    const deferred = self.deferred();
    const size = promises.length;
    if (size === 0) {
      deferred.resolve([]);
      return deferred;
    }

    let batch = {deferred, states: new Array(size).fill(PENDING), values: new Array(size)};
    let cursor = 0;
    promises.forEach((item, index) => {
      const coerced = self.coerce(item);
      coerced.handle((v, c) => {
        if (batch === null) return;
        const {deferred, states, values} = batch;
        const state = coerced[STATE];
        states[index] = state;
        values[index] = state === REJECTED ? c : v;

        while (cursor < size && states[cursor] === RESOLVED) {
          cursor += 1;
        }
        // Do not retain the aggregate or its values on pending inputs.
        if (cursor === size) {
          batch = null;
          deferred.resolve(values);
        } else if (states[cursor] === REJECTED) {
          batch = null;
          deferred.reject(values[cursor]);
        }
      });
    });
    return deferred;
  };

  self.create = function create (promise) {
    if (promise instanceof PromiseImpl) {
      return promise;
    }
    const deferred = self.deferred();
    if (assimilateThenable(promise,
                           (v) => deferred.resolve(v),
                           (c) => deferred.reject(c))) {
      return deferred;
    } else if (promise instanceof Error) {
      return self.rejected(promise);
    } else {
      return self.resolved(promise);
    }
  };

  self.coerce = function coerce (promise) {
    if (promise instanceof PromiseImpl) {
      return promise;
    }
    const deferred = self.deferred();
    if (assimilateThenable(promise,
                           (v) => deferred.resolve(v),
                           (c) => deferred.reject(c))) {
      return deferred;
    } else {
      return self.resolved(promise);
    }
  };

  self.race = function race (promises) {
    const deferred = self.deferred();

    promises.forEach((p) => {
      const coerced = self.coerce(p);
      coerced.handle((v, c) => {
        if (coerced[STATE] === REJECTED) {
          deferred.reject(c);
        } else {
          deferred.resolve(v);
        }
      });
    });

    return deferred;
  };

  self.nextTick = nextTick;
  self.isThenable = isThenable;

  self.PENDING = PENDING;
  self.RESOLVED = RESOLVED;
  self.REJECTED = REJECTED;
});
