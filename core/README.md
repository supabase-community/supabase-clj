# io.github.supabase-community/core

Core module for the Supabase Clojure SDK. Provides client configuration, HTTP request building, and error handling used by all service modules.

Runs on the **JVM** and **ClojureScript** (browser and Node.js >= 18). On
ClojureScript the default transport is `js/fetch` and HTTP execution is
async-only: use `supabase.core.http/execute-async`, which returns a
`js/Promise` instead of a `CompletableFuture`.

## Installation

```clojure
;; deps.edn
{:deps {io.github.supabase-community/core {:mvn/version "0.9.1"}}} ;; x-release-please-version
```

## Quick Start

```clojure
(require '[supabase.core.client :as supabase])

;; 1. Create a client
(def my-client
  (supabase/make-client "https://abc123.supabase.co" "my-api-key"))
```

## Namespaces

### `supabase.core.client`

Creates and manages immutable client configuration maps.

```clojure
;; Create with defaults
(supabase/make-client "https://abc123.supabase.co" "my-api-key")

;; Create with options
(supabase/make-client "https://abc123.supabase.co" "my-api-key"
  :db {:schema "private"}
  :auth {:flow-type "pkce" :debug true}
  :global {:headers {"x-custom" "value"}}
  :storage {:use-new-hostname true})

;; Update access token (returns a new map)
(supabase/update-access-token my-client "new-jwt-token")

;; Register a service module in the x-client-info header
(supabase/with-client-info my-client "supabase-clj-postgrest" "1.6.1")
```

The `:client-info` map is sent as a structured `x-client-info` header on
every request (`"name/version; name/version"`). Service modules call
`with-client-info` so the header identifies every SDK layer in use. The
default entry is `supabase-clj/<core-version>`; each module adds its own
entry (`supabase-clj-auth`, `-postgrest`, `-storage`, `-functions`, or
`-realtime`) to its outgoing requests. A `:client-info` option passed to
`make-client` is merged over the core default.

#### Client Map Structure

```clojure
{:base-url       "https://abc123.supabase.co"
 :api-key        "my-api-key"
 :access-token   "my-api-key"
 :auth-url       "https://abc123.supabase.co/auth/v1"
 :database-url   "https://abc123.supabase.co/rest/v1"
 :storage-url    "https://abc123.supabase.co/storage/v1"
 :functions-url  "https://abc123.supabase.co/functions/v1"
 :realtime-url   "https://abc123.supabase.co/realtime/v1"
 :db             {:schema "public"}
 :client-info    {"supabase-clj" "0.8.1"}
 :global         {:headers {}}
 :auth           {:auto-refresh-token true
                  :debug false
                  :detect-session-in-url true
                  :flow-type "implicit"
                  :persist-session true
                  :storage-key "sb-abc123-auth-token"}
 :storage        {:use-new-hostname false}}
```

### `supabase.core.http`

Composable HTTP request builder and executor.

```clojure
;; Build a request step by step
(-> (http/request client)
    (http/with-service-url :storage-url "/bucket/avatars")
    (http/with-method :get)
    (http/with-headers {"prefer" "return=representation"})
    (http/with-query {"limit" "10" "offset" "0"})
    (http/execute))

;; Throwing variant
(http/execute! req)  ;; throws ex-info on error

;; JVM async variant
@(http/execute-async req)  ;; returns a CompletableFuture
;; ClojureScript: (http/execute-async req) returns a js/Promise; do not deref or block.
```

#### Request bodies

`http/with-body` JSON-encodes maps and sequential collections (vectors and
lists) and sets `content-type: application/json`. Nested maps and keyword
values are encoded normally, and empty collections become `[]`. This fixes
[#79](https://github.com/supabase-community/supabase-clj/issues/79), where
collection bodies reached PostgREST unencoded.

```clojure
(-> (http/request client)
    (http/with-body [{:email "a@b.com"} {:email "c@d.com"}]))
;; => :body "[{\"email\":\"a@b.com\"},{\"email\":\"c@d.com\"}]"
;;    :headers {"content-type" "application/json"}
```

Raw strings, binary payloads, files, and streams pass through unchanged
(files and streams are JVM-only), and `with-body` leaves their
`content-type` untouched, so callers set the appropriate type. Passing `nil`
clears the body without changing headers.

### `supabase.core.transport`

Transport protocol and default implementations. Hato on the JVM (with
per-client `HttpClient` pooling via `:pool` client option), `js/fetch`
on ClojureScript (timeouts enforced with an `AbortController`). Implement
`supabase.core.transport/Transport` and pass it via the `:transport`
client option or `http/with-transport` to plug in any HTTP stack.

### `supabase.core.json`

Platform JSON seam: jsonista on the JVM, `js/JSON` on ClojureScript.
Used internally; service modules should call it rather than a JSON
library directly so they stay platform-portable.

#### Retries

Transient failures (status 429, 502, 503, 504, and connection resets or
timeouts) can be retried with exponential backoff and jitter, honoring
`Retry-After`. Retries are off by default; enable them on the client and
override per request:

```clojure
;; Client-level: true for defaults, an integer max-attempts, or an opts map
(supabase/make-client url key
  :retries {:max-attempts 3 :initial-delay-ms 200
            :max-delay-ms 5000 :multiplier 2.0})

;; Per-request override
(-> (http/request client)
    (http/with-retries false) ;; opt this request out
    (http/execute))
```

Requests with non-replayable bodies (`InputStream`, multipart) are never
retried.

Other request controls are set on the request. Client-level `:transport`,
`:log?`, and `:on-event` options act as defaults; request values override
them. `:timeout` is request-level only. `with-logging` accepts `false` to
disable client logging for one request, and `with-on-event` accepts `nil`
to disable the client telemetry handler:

```clojure
(-> (http/request my-client)
    (http/with-service-url :storage-url "/bucket")
    (http/with-timeout 5000)
    (http/with-transport one-off-transport)
    (http/with-logging false)
    (http/with-on-event nil)
    (http/execute-async))
```

`one-off-transport` is a `supabase.core.transport/Transport` value. Omit
`with-transport` to use the client transport or platform default.

#### Telemetry

Set `:on-event` on the client (or per request) to observe request
lifecycle events without any metrics dependency:

```clojure
(supabase/make-client url key
  :on-event (fn [event] (prn event)))
;; {:event :request-start :service :auth :method :post :url "..." :attempt 1}
;; {:event :request-retry ... :delay-ms 400 :status 503}
;; {:event :request-end   ... :elapsed-ms 12 :status 200}
```

Handler exceptions are logged and swallowed: telemetry never breaks a
request.

The request's `:on-event` value wins when present, including explicit
`nil`; similarly, request `:log? false` disables a client-level `:log? true`.

#### Response Format

Success (status < 400):

```clojure
{:status 200
 :body {:id "..." :email "..."}
 :headers {"content-type" "application/json" ...}}
```

Error (status >= 400) returns an anomaly map (see below).

### `supabase.core.error`

Anomaly-based error handling following [cognitect/anomalies](https://github.com/cognitect-labs/anomalies).

```clojure
;; Check if a result is an error
(error/anomaly? result)  ;; => true/false

;; Create anomalies manually
(error/anomaly :cognitect.anomalies/incorrect
  {:cognitect.anomalies/message "Invalid email"
   :supabase/service :auth})

;; HTTP errors are created automatically by execute
(error/from-http-response 404 {:message "Not found"} :storage)
;; => {:cognitect.anomalies/category :cognitect.anomalies/not-found
;;     :cognitect.anomalies/message  "Not Found"
;;     :supabase/service :storage
;;     :supabase/code    :not-found
;;     :http/status      404
;;     :http/body        {:message "Not found"}}
```

#### Anomaly Category Mapping

| HTTP Status | Anomaly Category                   | Code                          |
| ----------- | ---------------------------------- | ----------------------------- |
| 400         | `:cognitect.anomalies/incorrect`   | `:bad-request`                |
| 401, 403    | `:cognitect.anomalies/forbidden`   | `:unauthorized`, `:forbidden` |
| 404         | `:cognitect.anomalies/not-found`   | `:not-found`                  |
| 409         | `:cognitect.anomalies/conflict`    | `:resource-already-exists`    |
| 429         | `:cognitect.anomalies/busy`        | `:too-many-requests`          |
| 500         | `:cognitect.anomalies/fault`       | `:server-error`               |
| 503         | `:cognitect.anomalies/unavailable` | `:service-unavailable`        |

## Development

```bash
# Run all tests (Kaocha)
clojure -M:test

# Run specific test namespace
clojure -M:test --focus supabase.core.client-test

# Run ClojureScript tests (shadow-cljs node-test, requires Node.js)
clojure -M:cljs compile node-test && node target/node-tests.js

# Check formatting (cljfmt)
clojure -M:fmt check src test test-cljs

# Fix formatting
clojure -M:fmt fix src test test-cljs
```

## License

MIT
