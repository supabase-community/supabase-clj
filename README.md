# Supabase Clojure

Supabase Community Clojure SDK

```clojure
;; deps.edn
{:deps
  {io.github.supabase-community/core      {:mvn/version "0.8.1"}  ;; base SDK
   io.github.supabase-community/auth      {:mvn/version "0.8.1"}  ;; auth integration
   io.github.supabase-community/postgrest {:mvn/version "1.6.1"}  ;; postgrest integration
   io.github.supabase-community/storage   {:mvn/version "0.7.1"}  ;; storage integration
   io.github.supabase-community/functions {:mvn/version "0.2.1"}  ;; edge functions integration
   io.github.supabase-community/realtime  {:mvn/version "1.6.1"}}} ;; realtime integration
```

Individual product client documentation:

- [Core](core/)
- [Auth](auth/)
- [Storage](storage/)
- [Realtime](realtime/)
- [Postgrest](postgrest/)
- [Functions](functions/)

Core documentation covers client-info, platform behavior, and request
controls; each module README documents its service API.

Task-oriented recipes (ClojureScript setup, MFA recovery codes, bucket
lifecycle rules, object versioning): [Cookbook](COOKBOOK.md)

### Clients

A Supabase client is a plain immutable Clojure map holding general information about your Supabase project. It can be passed to any of the service modules (auth, storage, postgrest, etc.) to interact with the corresponding API.

### Usage

To create a client:

```clojure
(require '[supabase.core.client :as supabase])

(supabase/make-client "https://<supabase-url>" "<supabase-api-key>")
;; => {:base-url "https://..." :api-key "..." :auth-url "..." ...}
```

Any additional config can be passed as keyword arguments:

```clojure
(supabase/make-client "https://<supabase-url>" "<supabase-api-key>"
  :db {:schema "another"}
  :auth {:flow-type "pkce"}
  :global {:headers {"custom-header" "custom-value"}})
```

Initialized clients are plain maps with no managed state.

### Error Handling

Errors are represented as [cognitect/anomalies](https://github.com/cognitect-labs/anomalies) maps instead of exceptions. Check results with `error/anomaly?`:

```clojure
(require '[supabase.core.error :as error])

(let [result (some-operation)]
  (if (error/anomaly? result)
    (println "Error:" (:cognitect.anomalies/message result))
    (println "Success:" (:body result))))
```

## Development

Run from the repo root — root `deps.edn` and `tests.edn` aggregate every module:

```bash
# Run all unit tests across modules (Kaocha; no Docker required)
clojure -M:test

# Run the live PostgreSQL + PostgREST integration tests (Docker required)
clojure -M:integration

# Check formatting (cljfmt)
clojure -M:fmt check core/src core/test auth/src auth/test

# Fix formatting
clojure -M:fmt fix core/src core/test auth/src auth/test
```

`clojure -M:test` is the default JVM suite and needs no Docker. The opt-in
`clojure -M:integration` suite uses Testcontainers to start PostgreSQL and
PostgREST (13+) containers, so it requires a running Docker daemon but no
hosted Supabase project or credentials. Run it from the repo root exactly as
shown; CI runs it in a dedicated Docker-capable job.

Each module also has its own `:test` alias, so `cd core && clojure -M:test` works for module-scoped runs.

## License

MIT
