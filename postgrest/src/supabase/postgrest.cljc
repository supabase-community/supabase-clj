(ns supabase.postgrest
  "Idiomatic Clojure builder for the PostgREST API.

  Builds a request map via thread-first, then `execute` runs it through
  `supabase.core.http` and returns either a response or an anomaly.

  ## Quick start

      (require '[supabase.core.client :as sc]
               '[supabase.postgrest :as pg])

      (def client (sc/make-client \"https://abc.supabase.co\" \"anon-key\"))

      ;; SELECT
      (-> (pg/from client \"users\")
          (pg/select \"*\")
          (pg/eq \"active\" true)
          (pg/order \"created_at\")
          (pg/limit 10)
          (pg/execute))

      ;; INSERT
      (-> (pg/from client \"users\")
          (pg/insert {:email \"a@b.com\"})
          (pg/execute))

      ;; UPDATE filtered
      (-> (pg/from client \"users\")
          (pg/eq \"id\" 42)
          (pg/update {:name \"Jane\"})
          (pg/execute))

      ;; DELETE filtered
      (-> (pg/from client \"users\")
          (pg/eq \"id\" 42)
          (pg/delete)
          (pg/execute))

      ;; RPC
      (-> (pg/rpc client \"my_function\" {:arg 1})
          (pg/execute))

  See sub-namespaces for the full API:
    - `supabase.postgrest.filters`  — eq / gt / like / contains / and / or / not / ...
    - `supabase.postgrest.query`    — select / embed / insert / upsert / update / delete / rpc / aggregations
    - `supabase.postgrest.transform`— order / limit / range / single / csv / explain / returning / ...
    - `supabase.postgrest.rls`      — with-access-token / with-jwt-claim / with-jwt-claims
    - `supabase.postgrest.encode`   — pg-array / pg-range / pg-bool / ->iso (type coercion helpers)"
  (:refer-clojure :exclude [count filter min max range update])
  (:require [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.postgrest.client-info :as client-info]
            [supabase.postgrest.error :as pg-error]
            [supabase.postgrest.filters :as filters]
            [supabase.postgrest.query :as query]
            [supabase.postgrest.rls :as rls]
            [supabase.postgrest.specs :as specs]
            [supabase.postgrest.transform :as transform])
  #?(:clj (:import (java.util.concurrent CancellationException CompletableFuture))))

;; ---------------------------------------------------------------------------
;; Entry points
;; ---------------------------------------------------------------------------

(defn- apply-from-opts
  "Threads the mappable per-request `from` options onto the request:
  `:headers` merge over the client's, `:schema` overrides the request
  schema (rendered as `Accept-Profile`/`Content-Profile` at execute
  time), and the remaining options override their client-level
  request-control defaults. Core uses explicit-presence semantics, so
  `:on-event nil` and `:log? false` suppress inherited controls without
  mutating the client."
  [req {:keys [headers schema timeout retries on-event transport log?] :as opts}]
  (cond-> req
    (contains? opts :headers)   (http/with-headers headers)
    (contains? opts :schema)    (assoc-in [:client :db :schema] schema)
    (contains? opts :timeout)   (http/with-timeout timeout)
    (contains? opts :retries)   (http/with-retries retries)
    (contains? opts :on-event)  (http/with-on-event on-event)
    (contains? opts :transport) (http/with-transport transport)
    (contains? opts :log?)      (http/with-logging log?)))

(defn from
  "Starts a builder bound to `table`. Returns a request map you can
  thread through filters / verbs / transforms before calling `execute`.
  Returns an anomaly if the client or `opts` are invalid.

  `opts` are per-request overrides, mirroring supabase-js
  `.from(table, options)`:

    * `:headers`: extra headers, merged over the client's.
    * `:schema`: overrides the schema for this request only; rendered as
      the `Accept-Profile` (reads) / `Content-Profile` (mutations)
      header. Same as threading [[schema]].
    * `:timeout`: per-request timeout in milliseconds.
    * `:retries`: per-request retry policy; `false` disables retries,
      including the default GET/HEAD policy.
    * `:on-event`: per-request telemetry handler, or `nil` to suppress the
      client's handler.
    * `:transport`: per-request `supabase.core.transport/Transport`.
    * `:log?`: enables or disables request logging for this request."
  ([c table]
   (from c table {}))
  ([c table opts]
   (or (client/ensure-client c)
       (specs/ensure-valid specs/FromOpts opts)
       (-> (http/request c)
           (http/with-service-url :database-url (str "/" table))
           (assoc :service :postgrest)
           (client-info/with-postgrest-client-info)
           (apply-from-opts opts)))))

(defn schema
  "Override the schema used for THIS request only. Defaults to the
  client's `:db :schema`."
  [req new-schema]
  (assoc-in req [:client :db :schema] new-schema))

(defn with-custom-media-type
  "Override the accept header via a media-type keyword.

  Valid keys: `:default`, `:csv`, `:json`, `:openapi`, `:postgis`,
  `:pgrst-plan`, `:pgrst-object`, `:pgrst-array`."
  [req media-type]
  (transform/set-accept req media-type))

(defn- apply-profile-header
  "Adds the `accept-profile` (GET/HEAD) or `content-profile` (mutations)
  header for the schema."
  [req]
  (let [schema (get-in req [:client :db :schema] "public")
        k (if (#{:get :head} (:method req)) "accept-profile" "content-profile")]
    (http/with-headers req {k schema})))

(defn- with-default-retries
  "Enables the core retry policy by default for idempotent requests
  (GET/HEAD), unless retries were explicitly configured on the request or
  the client. Safe to replay: these methods carry no body and no side
  effects. Disable per-request with `(with-retries req false)` or on the
  client via `:retries false`."
  [req]
  (if (and (#{:get :head} (:method req))
           (not (contains? req :retries))
           (not (contains? (:client req) :retries)))
    (assoc req :retries true)
    req))

(defn- prepare
  "Applies the pre-execution defaults: idempotent retry policy + schema
  profile header."
  [req]
  (-> req with-default-retries apply-profile-header))

#?(:clj
   (defn execute
     "Runs the built request. Returns `{:status :body :headers}` or an
     anomaly enriched with PostgREST error metadata."
     [req]
     (if (error/anomaly? req)
       req
       (-> req prepare http/execute pg-error/enrich))))

#?(:cljs
   (defn execute
     "Runs the built request. ClojureScript has no synchronous HTTP, so this
     returns a `js/Promise` resolving to `{:status :body :headers}` or an
     anomaly enriched with PostgREST error metadata. Identical to
     [[execute-async]] on this platform."
     [req]
     (if (error/anomaly? req)
       (js/Promise.resolve req)
       (-> req prepare http/execute-async (.then pg-error/enrich)))))

#?(:clj
   (defn execute-async
     "Async variant of [[execute]]. Returns a `CompletableFuture` resolving to
     the same value [[execute]] would, with PostgREST error enrichment applied.

     The future is cancellable: `(future-cancel fut)` aborts the in-flight
     request (see `supabase.core.http/execute-async`). Wire it to a core.async
     channel or any external cancel signal:

         (let [fut (-> (pg/from c \"big_table\") (pg/select \"*\") (pg/execute-async))]
           ;; on some signal:
           (future-cancel fut))"
     [req]
     (if (error/anomaly? req)
       (CompletableFuture/completedFuture req)
       (let [fut (-> req prepare http/execute-async)
             out (.thenApply fut (reify java.util.function.Function
                                   (apply [_ r] (pg-error/enrich r))))]
         ;; Preserve cancellation across the enrichment stage.
         (.whenComplete out (reify java.util.function.BiConsumer
                              (accept [_ _ ex]
                                (when (instance? CancellationException ex)
                                  (future-cancel fut)))))
         out))))

#?(:cljs
   (defn execute-async
     "Async variant of [[execute]]. Returns a `js/Promise` resolving to the
     same value [[execute]] would. On ClojureScript the two are identical."
     [req]
     (execute req)))

;; ---------------------------------------------------------------------------
;; OpenAPI
;; ---------------------------------------------------------------------------

(defn get-openapi-spec
  "Fetches the OpenAPI description PostgREST publishes for a schema: a GET
  on the REST root with `Accept: application/openapi+json`. The document
  lists only the tables, views and functions the caller's role holds
  privileges on; PostgREST applies that filtering server-side.

  `opts`:

    * `:schema`: describe a schema other than the client's configured one.
      Sent as the `Accept-Profile` header; defaults to the client's
      `:db :schema`.

  Returns `{:status :body :headers}` with the parsed spec under `:body`, or
  an anomaly enriched with PostgREST error metadata. Being idempotent, the
  request follows the same default retry policy as [[execute]].
  ClojureScript: returns a `js/Promise` of that value.

      (pg/get-openapi-spec client)
      (pg/get-openapi-spec client {:schema \"billing\"})"
  ([c] (get-openapi-spec c {}))
  ([c {:keys [schema]}]
   (let [req-or-anomaly
         (or (client/ensure-client c)
             (-> (http/request c)
                 (http/with-service-url :database-url "/")
                 (assoc :service :postgrest)
                 (client-info/with-postgrest-client-info)
                 (http/with-headers {"accept" "application/openapi+json"
                                     "accept-profile" (or schema
                                                          (get-in c [:db :schema] "public"))})
                 with-default-retries))]
     #?(:clj  (if (error/anomaly? req-or-anomaly)
                req-or-anomaly
                (-> req-or-anomaly http/execute pg-error/enrich))
        :cljs (if (error/anomaly? req-or-anomaly)
                (js/Promise.resolve req-or-anomaly)
                (-> req-or-anomaly http/execute-async (.then pg-error/enrich)))))))

;; ---------------------------------------------------------------------------
;; Re-exports — flat surface so callers `(pg/eq req col val)` etc.
;; ---------------------------------------------------------------------------

;; Filters
(def eq            filters/eq)
(def neq           filters/neq)
(def gt            filters/gt)
(def gte           filters/gte)
(def lt            filters/lt)
(def lte           filters/lte)
(def like          filters/like)
(def ilike         filters/ilike)
(def like-all-of   filters/like-all-of)
(def like-any-of   filters/like-any-of)
(def ilike-all-of  filters/ilike-all-of)
(def ilike-any-of  filters/ilike-any-of)
(def is            filters/is)
(def within        filters/within)
(def contains      filters/contains)
(def contained-by  filters/contained-by)
(def overlaps      filters/overlaps)
(def range-lt      filters/range-lt)
(def range-gt      filters/range-gt)
(def range-gte     filters/range-gte)
(def range-lte     filters/range-lte)
(def range-adjacent filters/range-adjacent)
(def text-search   filters/text-search)
(def all-of        filters/all-of)
(def any-of        filters/any-of)
(def negate        filters/negate)
(def filter        filters/filter)
(def match         filters/match)

;; Query verbs
(def embed   query/embed)
(def select  query/select)
(def insert  query/insert)
(def upsert  query/upsert)
(def update  query/update)
(def delete  query/delete)
(def rpc     query/rpc)

;; Aggregations
(def sum   query/sum)
(def avg   query/avg)
(def min   query/min)
(def max   query/max)
(def count query/count)

;; Transforms
(def order        transform/order)
(def limit        transform/limit)
(def range        transform/range)
(def single       transform/single)
(def maybe-single transform/maybe-single)
(def csv          transform/csv)
(def geojson      transform/geojson)
(def strip-nulls  transform/strip-nulls)
(def explain      transform/explain)
(def rollback     transform/rollback)
(def returning    transform/returning)
(def max-affected transform/max-affected)

;; Request options
(def with-retries http/with-retries)
(def with-timeout http/with-timeout)
(def with-on-event http/with-on-event)
(def with-transport http/with-transport)
(def with-logging http/with-logging)
(def with-headers http/with-headers)

;; RLS headers
(def with-access-token rls/with-access-token)
(def with-jwt-claim    rls/with-jwt-claim)
(def with-jwt-claims   rls/with-jwt-claims)
