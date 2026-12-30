# org.replikativ/logging

Unified structured logging for [replikativ](https://github.com/replikativ) built on [taoensso/trove](https://github.com/taoensso/trove).

Provides a single logging dependency across all replikativ projects with mandatory structured keyword IDs on every log call.

## Usage

Add the dependency:

```clojure
;; deps.edn
org.replikativ/logging {:mvn/version "0.1.0"}
```

Require the namespace:

```clojure
(require '[replikativ.logging :as log])
```

### Log levels

`trace`, `debug`, `info`, `warn`, `error` — all require a namespaced keyword ID as the first argument:

```clojure
;; Message only (no ID, for backwards compatibility)
(log/info "Server started on port 8080")

;; ID + message
(log/info :myapp/startup "Server started on port 8080")

;; ID + message + data
(log/info :myapp/startup "Server started" {:port 8080})

;; ID + data map (detected at compile time)
(log/info :myapp/startup {:port 8080 :env :production})
```

Using a namespaced keyword ID is recommended and follows the `:project/component` convention, e.g. `:datahike/connector`, `:konserve/filestore`, `:kabel/client`. The 1-arity form without an ID is supported for backwards compatibility.

Each call passes its source line and column to trove.

### Exceptions

An exception (`Throwable`, `js/Error`) under `:error` in the data becomes the
record's error, which backends print with its stack trace; the rest of the map
stays the data:

```clojure
(catch Exception e
  (log/warn :myapp/gc "Background GC failed" {:error e :store id}))
```

Anything else under `:error` (a message string, say) stays in the data.

### Level chosen at run time

```clojure
(log/log (if retrying? :warn :error) :myapp/op "Request failed" {:error e})
```

`log` takes the level and then the same `[id msg-or-data]` or `[id msg data]`
arguments as the level macros.

### Error logging + throw

`raise` logs at error level and throws an `ex-info`:

```clojure
(log/raise "Invalid input: " x {:type :validation-error :input x})
```

It accepts any number of message fragments (strings or expressions) followed by a data map. Source coordinates are passed to trove automatically (CLJ-865 workaround).

### Timing

```clojure
(log/with-timing :info :myapp/query "Executed query" (run-query db q))

;; Shorthand
(log/debug-timing :myapp/index "Built index" (build-index data))
(log/info-timing :myapp/export "Exported data" (export! db))
```

Logs the duration in milliseconds as `{:duration-ms ...}` in the data map.

## Backend configuration

This library delegates to trove, which supports pluggable backends. By default, trove logs to the console. You can configure alternative backends by adding them to your classpath:

- **SLF4J** (Logback, Log4j2) — add your SLF4J implementation
- **Timbre** — add `com.taoensso/timbre` to use Timbre as the backend
- **Telemere** — add `com.taoensso/telemere` for structured observability

See the [trove documentation](https://github.com/taoensso/trove) for details on backend configuration.

## Optional JVM diagnostics

Use a Trove handler to collect structured events without retaining free text,
stack traces or arbitrary event data. Keep namespace and event IDs static.
The handler records time, level, source, event ID, Run UUID and exception
class when available. Opt in to specific additional values per field.
Sinks run inline, so keep them short.

Use the rotating EDN journal in application JVMs. It writes ordinary files
and can skip an incomplete line after an interrupted batch. Give each process its own private directory on local
storage with a separate disk quota.

```clojure
(require '[replikativ.logging :as log]
         '[replikativ.logging.diagnostics :as diagnostics]
         '[replikativ.logging.journal :as journal]
         '[taoensso.trove :as trove])

(def writer (journal/start! "/var/log/example/diagnostics"))
(def h (diagnostics/handler
        {:sinks [(:sink writer)]
         :fields {:stage #{:post :acknowledge}
                  :exception #{"java.io.IOException"}}}))

(binding [trove/*log-fn* (:log-fn h)]
  (log/warn ::slow {:stage :post})
  ;; Capture up to 100 matching events over the next minute.
  ((:trace! h) #{::timing} 60000 100)
  (log/debug ::timing {:stage :acknowledge}))

((:stats writer))
((:stats h))
;; At shutdown, after removing the handler
((:stop! writer))
```

The application owns installation and teardown. The default levels are
info through fatal. A trace temporarily admits selected event IDs, up to
one hour and 100,000 events. Stop early with `((:stop-trace! h))`. Passing
`:next trove/*log-fn*` at construction also forwards **original** events
to the previous backend, including any sensitive payloads.

For interactive diagnosis, start a separate local JVM on the same host
(for example over SSH). Count recent events by kind and level with a
read-only projection over the half-open interval in milliseconds.

```clojure
(require '[replikativ.logging.journal :as journal])
(let [end (System/currentTimeMillis)]
  (journal/project-reduce "/var/log/example/diagnostics" (- end 3600000) end
                       [[:kind] [:level]]
                       (fn [counts pair] (update counts pair (fnil inc 0))) {}))
```

The journal scans retained files. Rotation may remove a file during a scan.
By default the writer queues 1,024 records and keeps seven segments.
It rotates on writes after a day or around 64 MiB. Monitor `:dropped`,
`:failures` and `:alive?`. Overflow and failed batches can lose records.
Keep billing and audit records in durable application storage.

### Optional LMDB collector

Use `replikativ.logging.lmdb` only in a separate, disposable process.
**A full filesystem can cause native LMDB to terminate the JVM with SIGBUS.**
A background thread offers no protection from this. The collector exposes
the same start and projection functions for an independent index directory.
Use a separate local reader JVM for projections. Readers defer rotation,
which can drop batches. Avoid network mounts. Rotation starts at half the
configured map size. Install native LMDB and use JDK 22+ with
`clojure -M:lmdb` or add `org.replikativ/konserve-lmdb` 0.1.21.

Run `bin/check-full-disk` with Docker to verify that the EDN writer reports
dropped batches and resumes after space becomes available. The test fills
only an 8 MiB disposable tmpfs.

Run both test suites with `clojure -M:lmdb:test -d test -d test-lmdb`.

## License

Copyright 2026 replikativ

Licensed under the Apache 2.0 License.
