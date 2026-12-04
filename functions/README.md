# io.github.supabase-community/functions

Invoke Supabase Edge Functions over HTTP.

## Installation

```clojure
;; deps.edn
{:deps
 {io.github.supabase-community/core {:mvn/version "0.8.1"}
  io.github.supabase-community/functions {:mvn/version "0.3.0"}}} ;; x-release-please-version
```

## Quick Start

```clojure
(require '[supabase.core.client :as client]
         '[supabase.functions :as functions])

(def c (client/make-client "https://abc.supabase.co" "anon-key"))

(functions/invoke c "hello" {:body {:name "world"}})
;; => {:status 200 :body {...} :headers {...}} or an anomaly
```

`invoke` returns a response map or anomaly on the JVM and a `js/Promise`
resolving to that value on ClojureScript.

Its optional request options are:

- `:body`: request body. Maps are JSON-encoded, printable strings are sent
  as text, and other strings or byte arrays are sent as octet-stream. Byte
  arrays are `byte[]` on the JVM and `js/Uint8Array` on ClojureScript.
  `File` and `InputStream` bodies are JVM-only; set their
  `:content-type` in `:headers`.
- `:headers`: extra HTTP headers.
- `:method`: `:get`, `:post` (default), `:put`, `:patch`, or `:delete`.
- `:region`: region keyword; `:any` does not add a region header.
- `:response-as`: `:auto` (default), `:json`, `:text`, or `:byte-array`.
  The byte-array result is `byte[]` on the JVM and `js/Uint8Array` on
  ClojureScript. `:stream` returns a `java.io.InputStream` and is JVM-only;
  on ClojureScript it returns bytes.
- `:timeout`: timeout in milliseconds, default `15000`.
- `:access-token`: access-token override for this call.
- `:retries`: retry policy override.
- `:on-event`: request event handler, or `nil` to suppress the client's
  handler.
- `:transport`: transport override for this request.
- `:log?`: enable or disable request logging for this call.

## License

MIT
