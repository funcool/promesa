;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) Andrey Antukh <niwi@niwi.nz>

(ns promesa.protocols
  "A generic promise abstraction and related protocols.")

(defprotocol IPromise
  (-fmap [it f] [it f executor]
    "Apply function to a computation")

  (-merr [it f] [it f executor]
    "Apply function to a failed computation and flatten 1 level")

  (-mcat [it f] [it f executor]
    "Apply function to a computation and flatten 1 level")

  (-hmap [it f] [it f executor]
    "Apply function to a computation independently if is failed or
    successful.")

  (-fnly [it f] [it f executor]
    "Apply function to a computation independently if is failed or
    successful; the return value is ignored.")

  (-then [it f] [it f executor]
    "Apply function to a computation and flatten multiple levels")
  )

(defprotocol IState
  "Additional state/introspection abstraction."
  (-extract [it] [it default] "Extract the current value.")
  (-resolved? [it] "Returns true if a promise is resolved.")
  (-rejected? [it] "Returns true if a promise is rejected.")
  (-pending? [it] "Retutns true if a promise is pending."))

(defprotocol IPromiseFactory
  "A promise constructor abstraction."
  (-promise [it] "Create a promise instance from other types"))

(defprotocol ICancellable
  "Cancellation without requesting interruption of the running task."
  (-cancel! [it])
  (-cancelled? [it]))

(defprotocol IAbortable
  "Cancellation that requests interruption of the running task."
  (-abort [it]))

(defprotocol ICompletable
  (-resolve! [it v] "Deliver a value to empty promise.")
  (-reject! [it e] "Deliver an error to empty promise."))

(defprotocol IExecutor
  (-exec! [it task] "Submit a task and return nil")
  (-run! [it task] "Submit a task and return a promise.")
  (-submit! [it task] "Submit a task and return a promise."))

(defprotocol IScheduler
  "A generic abstraction for scheduler facilities."
  (-schedule! [it ms func] "Schedule a function to be executed in future."))

#?(:clj
   (defprotocol IJoinable
     (-join [it] [it duration-or-ms] "block current thread await termination")))

#?(:clj
   (defprotocol IInvoke
     (-invoke [it f] [it f duration-or-ms] "Call a function f in a context with optional timeout")))

(defprotocol ISemaphore
  "A semaphore protocol, used internally; no public api"
  (^:no-doc -try-acquire [it] [it n] [it n t] "Try acquire n or n permits, non-blocking or optional timeout")
  (^:no-doc -acquire [it] [it n] "Acquire 1 or N permits")
  (^:no-doc -release [it] [it n] "Release 1 or N permits"))

(defprotocol ILock
  "A lock protocol, used internally; no public api"
  (^:no-doc -lock [it])
  (^:no-doc -unlock [it]))

(defprotocol IReadChannel
  "Used internally; no public api"
  (^:no-doc -take [it handler]))

(defprotocol IWriteChannel
  "Used internally; no public api"
  (^:no-doc -put [it val handler]))

(defprotocol IChannelInternal
  "Used internally; no public api"
  (^:no-doc -cleanup [it]))

(defprotocol IChannelMultiplexer
  "Used internally; no public api"
  (^:no-doc -tap [it ch close?])
  (^:no-doc -untap [it ch]))

(defprotocol ICloseable
  "Used internally; no public api"
  (^:no-doc -closed? [it])
  (^:no-doc -close [it] [it reason]))

(defprotocol IChannelCause
  "Used internally; no public api"
  (^:no-doc -cause [it]))

(defprotocol IBuffer
  "Used internally; no public api"
  (^:no-doc -full? [it])
  (^:no-doc -poll [it])
  (^:no-doc -offer [it val])
  (^:no-doc -size [it]))

(defprotocol IHandler
  "Used internally; no public api"
  (^:no-doc -active? [it])
  (^:no-doc -commit [it])
  (^:no-doc -blockable? [it]))

#?(:clj
   ;; DEPRECATED
   (defprotocol IAwaitable
     (-await! [it] [it duration] "block current thread await termination")))

