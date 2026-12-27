# AGENTS.md — promesa

`funcool/promesa`: promise + concurrency library for Clojure and ClojureScript, MPL-2.0, zero runtime dependencies.

## Commands

- JVM tests (documented; runs all suites): `clojure -M:dev -m promesa.tests.main`
- Single JVM test (no alias exists): `clojure -M:dev -e "(require 'promesa.tests.core-test) (clojure.test/test-vars [(resolve 'promesa.tests.core-test/predicates)])"` — replace namespace/var with the target `deftest`.
- ClojureScript tests: `corepack enable && corepack install && yarn install && yarn test` (= shadow-cljs compile `:test` build to `target/tests.js`, then `node target/tests.js`); pieces are `yarn run test:build`, `yarn run test:run`, and `yarn run test:watch`.
- Babashka tests: `bb test:bb` runs `core-test`, `exec-csp-test`, `exec-csp-buffers-test`, and `babashka-exec-test` (see `.bb/test_runner.clj`).
- REPL: `./scripts/repl` (sets `JAVA_OPTS` incl. `--enable-preview` for virtual threads, then `clojure -M:dev:repl`).
- Jar build: `clojure -T:build jar` (tools.build via the `:build` alias → `build.clj`; Maven version is `<VERSION>-<git rev count>`; `clojure -T:build clojars` publishes to Clojars via `mvn` — do not run casually, it needs Maven plus Clojars credentials).
- Release (tests + Clojars publish + git tag + README refresh in one go): `./scripts/release.sh [--dry-run] [--push] [--docs] [VERSION]` — same flow as `../datoteka/scripts/release.sh`; `VERSION` is the canonical version file, it requires a clean tree on `master`, a `## Version X.Y.Z` entry in `CHANGELOG.md`, Maven, and `~/.m2/settings.xml` (server id `clojars`); nothing is pushed unless `--push` is given, and `--docs` additionally publishes the codox docs to `gh-pages` (needs `ghp-import`).
- There is no lint, formatter, or typecheck script/alias configured in this repo; do not invent one.

## Layout and platform split

- `src/promesa/core.cljc` is the public API (promise operations plus macros `let`, `plet`, `loop`/`recur`, `thread`/`vthread`, `doseq`, `->`/`->>` that shadow `clojure.core` names).
- `src/promesa/protocols.cljc` defines the internal protocols (`IPromise`, `IState`, `IExecutor`, …); protocol fns use the `-xxx` prefix.
- `src/promesa/impl.cljc` is the platform implementation: on the JVM it wraps `CompletableFuture`/`CompletionStage`; on ClojureScript it delegates to `src/promesa/impl/promise.js`, a custom `PromiseImpl` (not native JS `Promise`) — edit that `.js` file for CLJS-only promise behavior.
- `src/promesa/exec.cljc` holds executors, schedulers, and virtual-thread support; `src/promesa/exec/bulkhead.clj` and `semaphore.clj` are JVM-only (`.clj`, never compiled for CLJS).
- `promesa.exec.bulkhead` is soft-deprecated in documentation only. Keep both types and Java `Executor` compatibility unchanged; see `doc/bulkhead.md` for the limitations.
- `src/promesa/exec/bulkhead_v2.clj` is a separate experimental JVM dispatcher: control threads manage admission and permits, a borrowed Java `:executor` runs the function, and `px/run`/`px/submit`/`px/invoke` own the result. The dispatcher neither implements Java `Executor` nor closes the executor it uses; see `doc/bulkhead-v2.md` for its contracts.
- `src/promesa/exec/csp.cljc` (plus `exec/csp/{channel,buffers,mutable_list}.cljc`) implements CSP channels; its `go`/`go-loop` macros run on virtual threads and throw at macroexpansion time on CLJS.
- CSP channels reject new puts after close but allow readers to drain puts queued before it; a terminating transducer can refuse remaining puts. `doc/channels.md` covers close, interruption and selection semantics. Only `nil`, not `false`, means normal end-of-channel.
- Most sources are `.cljc` with `#?(:clj … :cljs …)` reader conditionals, so a shared change usually needs both branches checked; macros live in the same `.cljc` files and CLJS self-requires them (`#?(:cljs (:require-macros [promesa.core]))`, tests use `:include-macros true`).
- Tests mirror sources: `core_test.cljc`, `exec_csp_test.cljc`, and `exec_csp_buffers_test.cljc` are cross-platform; `exec_test.clj` and `exec_bulkhead_test.clj` are JVM-only. Babashka-specific executor behavior is tested in `.bb/promesa/tests/babashka_exec_test.clj` without loading the JVM bulkheads.

## Gotchas (verified locally, 2026-12-18)

- `promesa.tests.main` requires every test namespace for the platform and exits non-zero when failures or errors are positive; its CLJS branch lists core/exec-csp/exec-csp-buffers/promise-scheduling (the shadow node-test build discovers `*-test` namespaces independently). Its separate Node entry point is built with `clojure -M:dev:shadow-cljs compile test-main` and run with `node target/test-main.js`. The isolated `test-main-reporter-fixture` build accepts `success`, `failure`, and `error` arguments to check reporter exit codes without adding failing tests to the normal suites. The `PROMESA_EXEC_ERROR_CHILD` environment variable runs only the isolated asynchronous `exec` error fixture, so child processes do not rerun the suite.
- CLJS tests run whole-suite via shadow node-test (`yarn test`); individual vars also runnable with `node target/tests.js --test=promesa.tests.core-test/<var>`. Test functions must not return rejected promises as their value (e.g. ending a `t/async` body with `(p/finally rejected-p ...)`): the runner adopts returned promises, and the leak surfaces as an unhandled rejection that kills the whole run while passing in isolation — end such bodies with `nil` (see `throw-on-fmap-and-catch-with-merr-2`).
- The `:dev` alias in `deps.edn` pins several deps as `RELEASE` (shadow-cljs, rebel-readline, tools.namespace), so resolution is non-reproducible; on this machine (Java 27) fresh `RELEASE` metadata resolution crashed tools.deps, and pinning concrete versions via `-Sdeps` worked around it. CI (`.github/workflows/test.yml`, the source of truth for the three suites) runs JVM on Java 11/21/25 and CLJS on Java 25 + Node 24.
- Base `deps.edn` has only `:paths ["src"]` (zero runtime deps); all test/dev deps and the `test`/`dev` paths live in the `:dev` alias, so tests need `-M:dev`.
- The JVM CSP `pipeline` owns termination of its stages and private result channels, not the caller's input channel. Its result promise signals that the stages have finished, not that a consumer has drained the output. Withdraw queued puts only through the cleanup function returned when creating a private result channel; preserve the normal channel close contract. Notify `:exh` independently of the stop signal and before waiting for other workers to exit.
- JVM namespaces set `*warn-on-reflection*` to true — keep new JVM code reflection-free/type-hinted.
- Do not end new function names with `!`. When implementing an existing protocol, keep its method names unchanged.
- In `let` bindings, put the binding and its value on separate lines, except for a leading group of short, aligned pairs.
- Use the `?` suffix only for bindings that hold booleans directly, not for references such as volatiles that hold booleans.
- Adding or changing a public macro also requires updating the consumer lint config in `resources/clj-kondo.exports/funcool/promesa/config.edn` (`lint-as` entries for `plet`, `let`, `go-loop`, …).
- `doc/contributing.md` is stale (mentions nonexistent `clojure -X:dev:test` and `npm test`); trust `README.md` + CI. `doc/*.md` are user docs, `doc/dist/` is generated by codox (`doc/Makefile`) — do not hand-edit it. The `-main` in `dev/user.clj` references a nonexistent namespace; use its `run-test` helper or the commands above instead.
- Version management: the root `VERSION` file is canonical and `build.clj` reads it (the published Maven version is `<VERSION>-<git rev count>`, e.g. `12.0.1-<revcount>`, while the git tag and the README `:git/tag` are the plain `VERSION`); `scripts/release.sh` bumps `VERSION`, syncs `package.json`, tags, and rewrites the README snippet — do not hand-edit version strings in `build.clj`/`package.json`/`README.md`. The root `pom.xml` (11.0) is a stale tracked artifact; the real POM is generated into `target/classes/META-INF/maven/funcool/promesa/pom.xml` by the jar build.
