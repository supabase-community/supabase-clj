(ns supabase.storage
  "Object storage against Supabase Storage.

  Provides bucket CRUD plus per-bucket file operations (list, remove, move,
  copy, info, exists?, public/signed URLs, upload, download), bucket
  lifecycle policies (`get-bucket-lifecycle` / `update-bucket-lifecycle` /
  `delete-bucket-lifecycle`), and object versioning (`:versioning-status`
  on bucket create/update, `:version-id` on download/URL/info ops,
  version-targeted `remove`/`move`/`copy`, version listing options on
  `list-files`/`list-files-v2`). Per-bucket ops take a storage instance
  returned by `from`. Analytics bucket operations live in
  `supabase.storage.analytics`. Vector bucket, index, and vector data
  operations live in `supabase.storage.vector`.

  ## Example

      (require '[supabase.core.client :as client]
               '[supabase.storage :as storage])

      (def c (client/make-client \"https://abc.supabase.co\" \"anon-key\"))

      (storage/list-buckets c)
      (storage/create-bucket c \"avatars\" {:public true})

      (def s (storage/from c \"avatars\"))
      (storage/upload s \"profile.png\" my-bytes
                      {:content-type \"image/png\" :upsert true})
      (storage/download s \"profile.png\")
      (storage/get-public-url s \"profile.png\")

  On the JVM each HTTP operation returns `{:status :body :headers}` on success
  or an anomaly map on failure. On ClojureScript, HTTP operations return a
  `js/Promise` resolving to the same response or anomaly. `from` and
  `get-public-url` are synchronous on both platforms. Uploads accept strings
  or `js/Uint8Array`; downloads return `js/Uint8Array` on ClojureScript, and the
  `:stream` response is JVM-only. See
  https://supabase.com/docs/reference/javascript/storage-api"
  (:refer-clojure :exclude [remove update exists?])
  (:require [clojure.string :as str]
            [supabase.core.json :as json]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.storage.platform :as platform]
            [supabase.storage.specs :as specs]))

(def ^:private client-name "supabase-clj-storage")
(def ^:private version "0.7.1") ;; #x-release-please-version

(def ^:private bucket-uri "/bucket")

(defn- exec
  "Executes the request synchronously on the JVM and asynchronously on
  ClojureScript."
  [req]
  #?(:clj (http/execute req)
     :cljs (http/execute-async req)))

(defn- resolve-when
  "Keeps early validation results synchronous on the JVM and promise-based
  on ClojureScript."
  [value]
  #?(:clj value
     :cljs (js/Promise.resolve value)))

(defn- map-result
  "Applies a response transformation synchronously on the JVM and with
  Promise.then on ClojureScript."
  [f result]
  #?(:clj (f result)
     :cljs (.then result f)))

(defn- ensure-client [client]
  (some-> (client/ensure-client client) resolve-when))

(defn- ensure-valid [schema value]
  (some-> (specs/ensure-valid schema value) resolve-when))

(defn- ensure-storage [storage]
  (some-> (specs/ensure-storage storage) resolve-when))

(defn- bucket-path
  ([] bucket-uri)
  ([id] (str bucket-uri "/" id)))

(defn- snake-keys [m]
  (when m
    (update-keys m #(-> % name (str/replace "-" "_") keyword))))

(defn- normalize-bucket-attrs
  "Translates kebab-case keys to the snake_case names the Storage API
  expects, dropping nils."
  [attrs]
  (cond-> {}
    (contains? attrs :public)             (assoc :public (:public attrs))
    (contains? attrs :file-size-limit)    (assoc :file_size_limit (:file-size-limit attrs))
    (contains? attrs :allowed-mime-types) (assoc :allowed_mime_types (:allowed-mime-types attrs))
    (contains? attrs :versioning-status)  (assoc :versioning_status
                                                 (-> attrs :versioning-status name str/upper-case))
    (contains? attrs :type)               (assoc :type (let [t (:type attrs)]
                                                         (if (keyword? t)
                                                           (-> t name str/upper-case)
                                                           t)))))

(defn- clean-path
  "Strips leading/trailing slashes and collapses runs of `/`."
  [path]
  (-> path
      (str/replace #"^/+|/+$" "")
      (str/replace #"/+" "/")))

(defn- encode-uri-component
  "Percent-encodes `s` following encodeURIComponent semantics: unreserved
  characters (A-Z a-z 0-9 - _ . ! ~ * ' ( )) stay literal, everything else
  is UTF-8 percent-encoded."
  [s]
  (platform/encode-uri-component s))

(defn- encode-storage-path
  "Percent-encodes each `/`-delimited segment of `path` so URL delimiters
  within a key (e.g. `?`, `#`) can't be read as querystring/fragment
  starts. Separators stay literal — the server routes on them and decodes
  each segment back to the original key. Mirrors storage-js
  `encodeStoragePath`."
  [path]
  (->> (str/split path #"/")
       (map encode-uri-component)
       (str/join "/")))

(defn- url-boundary-anomaly
  []
  (error/anomaly :cognitect.anomalies/incorrect
                 {:cognitect.anomalies/message
                  "Object path escapes the intended bucket endpoint"
                  :supabase/service :storage}))

(defn- endpoint-prefix
  [pathname]
  (cond-> pathname
    (not (str/ends-with? pathname "/")) (str "/")))

(defn- validate-storage-url
  "Validates a fully assembled URL against a trusted endpoint directory,
  returning the normalized href or a Storage anomaly."
  [input expected]
  (let [url (platform/url-parts input)
        endpoint (platform/url-parts expected)]
    (if (and url
             endpoint
             (= (:origin url) (:origin endpoint))
             (str/starts-with? (:pathname url)
                               (endpoint-prefix (:pathname endpoint))))
      (:href url)
      (url-boundary-anomaly))))

(defn- bucket-boundary-url
  "Keeps nested bucket arguments within the route's first bucket segment.
  Nested bucket names are existing shorthand for object folders, so a path
  may normalize into the bucket named by that first segment."
  [route-url bucket-url]
  (let [route (platform/url-parts route-url)
        bucket (platform/url-parts bucket-url)]
    (if (and route
             bucket
             (str/starts-with? (:pathname bucket) (:pathname route)))
      (let [rest (subs (:pathname bucket) (count (:pathname route)))
            segment (first (str/split rest #"/" -1))]
        (if (seq segment)
          (str (:origin bucket) (:pathname route) segment "/")
          bucket-url))
      bucket-url)))

(defn- with-object-url
  "Builds the object request URL exactly as the operation expects, then
  validates it against both the route and the actual bucket boundary.
  Returns the request with its normalized URL, or a Storage anomaly."
  [req route bucket path]
  (let [request (http/with-service-url req :storage-url path)
        base (get-in request [:client :storage-url])
        route-url (str base "/" route "/")
        bucket-url (str base "/" route "/" bucket "/")
        request-href (validate-storage-url (:url request) route-url)]
    (if (error/anomaly? request-href)
      request-href
      (let [href (validate-storage-url request-href
                                       (bucket-boundary-url route-url bucket-url))]
        (if (error/anomaly? href)
          href
          (assoc request :url href))))))

(defn- kw->str [v]
  (if (keyword? v) (name v) (str v)))

(defn- transform->query
  "Renders image transform options into a URL query string (no leading
  `?`). Width/height are included only when present; resize, quality,
  and format always carry their defaults, mirroring the Storage API.

  Returns nil when `transform` is nil/empty."
  [transform]
  (when (seq transform)
    (let [params (cond-> []
                   (:width transform)   (conj ["width" (str (:width transform))])
                   (:height transform)  (conj ["height" (str (:height transform))])
                   true                 (conj ["resize" (kw->str (or (:resize transform) "cover"))])
                   true                 (conj ["quality" (str (or (:quality transform) 80))])
                   true                 (conj ["format" (or (:format transform) "origin")]))
          enc platform/encode-form-component]
      (->> params
           (map (fn [[k v]] (str (enc k) "=" (enc v))))
           (str/join "&")))))

(defn- append-query
  "Appends `query` (a `k=v&...` string) to `url`, choosing `?`/`&`."
  [url query]
  (if (seq query)
    (str url (if (str/includes? url "?") "&" "?") query)
    url))

(defn- version-id->query
  "Renders the `:version-id` option as a query fragment, or nil."
  [version-id]
  (when version-id
    (str "versionId=" (platform/encode-form-component version-id))))

(defn- metadata->header
  "Encodes a metadata map as the base64 JSON the Storage API expects in
  the `x-metadata` header. Returns nil for empty metadata."
  [metadata]
  (when (seq metadata)
    (platform/utf8-base64 (json/write-string metadata))))

(defn- ok-response?
  "True when `resp` is a successful HTTP response map (status < 400)."
  [resp]
  (and (map? resp) (integer? (:status resp)) (< (:status resp) 400)))

(defn storage-error-parser
  "Maps a Storage error response to an anomaly, preferring the API's
  `message` field for the human-readable text. Wired via
  `http/with-error-parser`."
  [status body headers _service]
  (let [base (assoc (error/from-http-response status body :storage)
                    :http/headers headers)]
    (if-let [msg (and (map? body) (:message body))]
      (assoc base :cognitect.anomalies/message msg)
      base)))

(defn with-storage-errors
  "Registers Storage in `x-client-info` and installs its error parser."
  [req]
  (-> req
      (http/with-client-info client-name version)
      (http/with-error-parser storage-error-parser)))

;; ---------------------------------------------------------------------------
;; Bucket operations
;; ---------------------------------------------------------------------------

(defn- bucket-sort-column [column]
  (-> column kw->str (str/replace "-" "_")))

(defn- list-buckets-query [opts]
  (cond-> {}
    (contains? opts :limit)          (assoc "limit" (str (:limit opts)))
    (contains? opts :offset)         (assoc "offset" (str (:offset opts)))
    (:search opts)                   (assoc "search" (:search opts))
    (get-in opts [:sort-by :column]) (assoc "sortColumn" (bucket-sort-column
                                                          (get-in opts [:sort-by :column])))
    (get-in opts [:sort-by :order])  (assoc "sortOrder" (kw->str
                                                         (get-in opts [:sort-by :order])))))

(defn list-buckets
  "Lists all buckets in the project.

  ## Options

  * `:limit` — max buckets returned
  * `:offset` — number of buckets to skip
  * `:sort-by` — `{:column \"name\" :order \"asc\"}`; column is one of
    `\"id\"`, `\"name\"`, `\"created_at\"`, `\"updated_at\"` (kebab-case
    keywords accepted)
  * `:search` — substring filter on bucket names"
  ([client] (list-buckets client {}))
  ([client opts]
   (or (ensure-client client)
       (ensure-valid specs/ListBucketsOptions opts)
       (-> (http/request client)
           (http/with-method :get)
           (http/with-service-url :storage-url (bucket-path))
           (http/with-query (list-buckets-query opts))
           (with-storage-errors)
           (exec)))))

(defn get-bucket
  "Retrieves a bucket by its `id`."
  [client id]
  (or (ensure-client client)
      (-> (http/request client)
          (http/with-method :get)
          (http/with-service-url :storage-url (bucket-path id))
          (with-storage-errors)
          (exec))))

(defn create-bucket
  "Creates a new bucket with `id` and the given `attrs`.

  ## Attributes (all optional)

  * `:public` — boolean visibility flag (default false)
  * `:file-size-limit` — max file size in bytes
  * `:allowed-mime-types` — vector of allowed MIME types or wildcards
  * `:type` — `\"STANDARD\"` (default) or `\"ANALYTICS\"`
  * `:versioning-status` — initial object versioning status, `\"DISABLED\"`
    (default) or `\"ENABLED\"`"
  ([client id] (create-bucket client id {}))
  ([client id attrs]
   (or (ensure-client client)
       (ensure-valid specs/BucketCreate attrs)
       (let [body (assoc (normalize-bucket-attrs attrs)
                         :id id
                         :name (or (:name attrs) id))]
         (-> (http/request client)
             (http/with-method :post)
             (http/with-service-url :storage-url (bucket-path))
             (with-storage-errors)
             (http/with-body body)
             (exec))))))

(defn update-bucket
  "Updates the bucket identified by `id` with `attrs`.

  Same attributes as `create-bucket` (without `:id`). Note
  `:versioning-status` here accepts `\"ENABLED\"` or `\"SUSPENDED\"` only —
  there is no transition back to `\"DISABLED\"` once versioning has been
  touched."
  [client id attrs]
  (or (ensure-client client)
      (ensure-valid specs/BucketUpdate attrs)
      (-> (http/request client)
          (http/with-method :put)
          (http/with-service-url :storage-url (bucket-path id))
          (with-storage-errors)
          (http/with-body (normalize-bucket-attrs attrs))
          (exec))))

(defn empty-bucket
  "Removes every object from the bucket without deleting it."
  [client id]
  (or (ensure-client client)
      (-> (http/request client)
          (http/with-method :post)
          (http/with-service-url :storage-url (str (bucket-path id) "/empty"))
          (with-storage-errors)
          (exec))))

(defn delete-bucket
  "Deletes the bucket and every object inside it."
  [client id]
  (or (ensure-client client)
      (-> (http/request client)
          (http/with-method :delete)
          (http/with-service-url :storage-url (bucket-path id))
          (with-storage-errors)
          (exec))))

(defn- purge-cache-query
  "Renders purge-cache options as a query string (no leading `?`), or nil."
  [opts]
  (when (:transformations opts)
    "transformations=true"))

(defn purge-bucket-cache
  "Purges the CDN cache for an entire bucket (`DELETE /cdn/{bucket}`). The
  server issues a CDN invalidation and returns `{:message \"success\"}`.

  Requires the service-role key — the endpoint rejects anon and user JWTs.
  On self-hosted Storage the `purgeCache` tenant feature must be enabled.

  ## Options

  * `:transformations` — when true, purges only transformed variants
    (resized/formatted), leaving original cached files intact"
  ([client id] (purge-bucket-cache client id {}))
  ([client id opts]
   (or (ensure-client client)
       (ensure-valid specs/PurgeCacheOpts opts)
       (-> (http/request client)
           (http/with-method :delete)
           (http/with-service-url :storage-url
             (append-query (str "/cdn/" (encode-storage-path id))
                           (purge-cache-query opts)))
           (with-storage-errors)
           (exec)))))

;; ---------------------------------------------------------------------------
;; Bucket lifecycle
;; ---------------------------------------------------------------------------

(defn- lifecycle-path
  [id]
  (str bucket-uri "/" (encode-storage-path id) "/lifecycle"))

(defn- lifecycle-rule->wire
  "Renders a kebab-case lifecycle rule into the shape the Storage API
  expects."
  [rule]
  (let [nve (:noncurrent-version-expiration rule)]
    (cond-> {:status (if (keyword? (:status rule))
                       (str/capitalize (name (:status rule)))
                       (:status rule))
             :filter (:filter rule)
             :noncurrentVersionExpiration
             (cond-> {:noncurrentDays (:noncurrent-days nve)}
               (contains? nve :newer-noncurrent-versions)
               (assoc :newerNoncurrentVersions (:newer-noncurrent-versions nve)))}
      (:id rule) (assoc :id (:id rule)))))

(defn get-bucket-lifecycle
  "Returns the lifecycle policy stored on bucket `id`.

  Fails with `NoSuchLifecycleConfiguration` when the bucket has no policy.
  The rules expire previous versions of objects, not the current one —
  enable versioning or there is nothing for the policy to act on. Standard
  buckets only; the server returns `FeatureNotEnabled` when lifecycle is
  off for the project.

      (get-bucket-lifecycle client \"avatars\")
      ;; => {:rules [{:id \"expire-history\" :status \"Enabled\" :filter {}
      ;;              :noncurrentVersionExpiration {:noncurrentDays 30}}]}"
  [client id]
  (or (ensure-client client)
      (-> (http/request client)
          (http/with-method :get)
          (http/with-service-url :storage-url (lifecycle-path id))
          (with-storage-errors)
          (exec))))

(defn update-bucket-lifecycle
  "Replaces the lifecycle policy on bucket `id`. The `:rules` vector sent
  is the whole policy: anything previously stored is overwritten. Call
  `delete-bucket-lifecycle` to remove the policy.

  Each rule supports only `:noncurrent-version-expiration` today;
  `:filter` is required and must be `{}`. `:id` is optional — the server
  generates one when omitted. Rule ids must be unique when set.

      (update-bucket-lifecycle client \"avatars\"
        {:rules [{:id \"expire-history\"
                  :status :enabled
                  :filter {}
                  :noncurrent-version-expiration {:noncurrent-days 30
                                                  :newer-noncurrent-versions 2}}]})"
  [client id configuration]
  (or (ensure-client client)
      (ensure-valid specs/LifecycleConfiguration configuration)
      (-> (http/request client)
          (http/with-method :put)
          (http/with-service-url :storage-url (lifecycle-path id))
          (with-storage-errors)
          (http/with-body {:rules (mapv lifecycle-rule->wire (:rules configuration))})
          (exec))))

(defn delete-bucket-lifecycle
  "Removes the lifecycle policy from bucket `id`. Safe to call when no
  policy is stored; the response is still success."
  [client id]
  (or (ensure-client client)
      (-> (http/request client)
          (http/with-method :delete)
          (http/with-service-url :storage-url (lifecycle-path id))
          (with-storage-errors)
          (exec))))

;; ---------------------------------------------------------------------------
;; Storage instance
;; ---------------------------------------------------------------------------

(defn from
  "Returns a storage instance bound to `bucket-id`. Pass it as the first
  argument to file operations.

      (def s (from client \"avatars\"))
      (list-files s)"
  [client bucket-id]
  (let [s {:client client :bucket-id bucket-id}]
    (or (specs/ensure-storage s) s)))

;; ---------------------------------------------------------------------------
;; File operations
;; ---------------------------------------------------------------------------

(defn- search-options-body [opts]
  (cond-> {}
    (contains? opts :limit)               (assoc :limit (:limit opts))
    (contains? opts :offset)              (assoc :offset (:offset opts))
    (contains? opts :search)              (assoc :search (:search opts))
    (contains? opts :sort-by)             (assoc :sortBy (snake-keys (:sort-by opts)))
    (contains? opts :noncurrent-versions) (assoc :noncurrentVersions
                                                 (kw->str (:noncurrent-versions opts)))
    (contains? opts :delete-markers)      (assoc :deleteMarkers
                                                 (kw->str (:delete-markers opts)))
    (contains? opts :exact-match)         (assoc :exactMatch (:exact-match opts))))

(defn list-files
  "Lists files in the bucket, optionally filtered by `prefix`.

  ## Options

  * `:limit` — max results (default server-side: 100)
  * `:offset` — pagination offset
  * `:sort-by` — `{:column \"name\" :order \"asc\"}`
  * `:search` — substring filter
  * `:noncurrent-versions` — `:exclude` (default), `:include` or `:only`;
    controls whether noncurrent object versions appear in the results
    (requires bucket versioning)
  * `:delete-markers` — `:exclude` (default), `:include` or `:only`
  * `:exact-match` — only objects whose key exactly matches `prefix`"
  ([s] (list-files s nil {}))
  ([s prefix] (list-files s prefix {}))
  ([s prefix opts]
   (or (ensure-storage s)
       (ensure-valid specs/SearchOptions opts)
       (let [{:keys [client bucket-id]} s
             body (assoc (search-options-body opts) :prefix (or prefix ""))]
         (-> (http/request client)
             (http/with-method :post)
             (http/with-service-url :storage-url (str "/object/list/" bucket-id))
             (with-storage-errors)
             (http/with-body body)
             (exec))))))

(defn- list-v2-body [opts]
  (cond-> {}
    (contains? opts :limit)               (assoc :limit (:limit opts))
    (contains? opts :cursor)              (assoc :cursor (:cursor opts))
    (contains? opts :with-delimiter)      (assoc :with_delimiter (:with-delimiter opts))
    (contains? opts :noncurrent-versions) (assoc :noncurrentVersions
                                                 (kw->str (:noncurrent-versions opts)))
    (contains? opts :delete-markers)      (assoc :deleteMarkers
                                                 (kw->str (:delete-markers opts)))
    (contains? opts :exact-match)         (assoc :exactMatch (:exact-match opts))))

(defn list-files-v2
  "Lists files using cursor-based pagination (the `list-v2` endpoint).

  Cursor pagination is O(1) regardless of position, unlike the
  offset-based `list-files`.

  ## Options

  * `:limit` — page size (default server-side 100)
  * `:cursor` — pagination cursor from a previous response
  * `:with-delimiter` — group results by folder hierarchy when true
  * `:noncurrent-versions` — `:exclude` (default), `:include` or `:only`;
    controls whether noncurrent object versions appear in the results
    (requires bucket versioning)
  * `:delete-markers` — `:exclude` (default), `:include` or `:only`
  * `:exact-match` — only objects whose key exactly matches `prefix`"
  ([s] (list-files-v2 s nil {}))
  ([s prefix] (list-files-v2 s prefix {}))
  ([s prefix opts]
   (or (ensure-storage s)
       (ensure-valid specs/ListV2Options opts)
       (let [{:keys [client bucket-id]} s
             body (assoc (list-v2-body opts) :prefix (or prefix ""))]
         (-> (http/request client)
             (http/with-method :post)
             (http/with-service-url :storage-url (str "/object/list-v2/" bucket-id))
             (with-storage-errors)
             (http/with-body body)
             (exec))))))

(defn- remove-entry->wire
  "A remove entry is a plain path (deletes the version currently at that
  path) or `{:path :version-id}` (deletes an exact version, current or
  archived)."
  [entry]
  (if (map? entry)
    {:path (:path entry) :versionId (:version-id entry)}
    entry))

(defn remove
  "Deletes one or more objects from the bucket.

  `paths` may be a single path string or a vector. Each entry is either a
  plain path or a `{:path ... :version-id ...}` map targeting an exact
  object version (requires bucket versioning)."
  [s paths]
  (or (ensure-storage s)
      (let [{:keys [client bucket-id]} s
            prefixes (if (coll? paths) (vec paths) [paths])]
        (or (ensure-valid specs/RemovePaths prefixes)
            (-> (http/request client)
                (http/with-method :delete)
                (http/with-service-url :storage-url (str "/object/" bucket-id))
                (with-storage-errors)
                (http/with-body {:prefixes (mapv remove-entry->wire prefixes)})
                (exec))))))

(defn purge-cache
  "Purges the CDN cache for a single object
  (`DELETE /cdn/{bucket}/{path}`). No wildcard or recursion: `path` must be
  the exact object key. Requires the service-role key (see
  `purge-bucket-cache`).

  ## Options

  * `:transformations` — when true, purges only transformed variants
    (resized/formatted), leaving the original cached file intact"
  ([s path] (purge-cache s path {}))
  ([s path opts]
   (or (ensure-storage s)
       (ensure-valid specs/PurgeCacheOpts opts)
       (let [{:keys [client bucket-id]} s
             full-path (str bucket-id "/" (clean-path path))
             request-path (append-query
                           (str "/cdn/" (encode-storage-path full-path))
                           (purge-cache-query opts))
             request (with-object-url (http/request client)
                       "cdn"
                       (encode-storage-path bucket-id)
                       request-path)]
         (if (error/anomaly? request)
           (resolve-when request)
           (-> request
               (http/with-method :delete)
               (with-storage-errors)
               (exec)))))))

(defn move
  "Moves an object within or across buckets.

  ## Options

  * `:from` — source path (required)
  * `:to` — destination path (required)
  * `:destination-bucket` — target bucket id (optional, same bucket if omitted)
  * `:source-version-id` — move a specific version of the source object
    instead of the current one (requires bucket versioning)"
  [s opts]
  (or (ensure-storage s)
      (ensure-valid specs/MoveCopyOpts opts)
      (let [{:keys [client bucket-id]} s
            {:keys [from to destination-bucket source-version-id]} opts
            body (cond-> {:bucketId bucket-id
                          :sourceKey from
                          :destinationKey to}
                   destination-bucket (assoc :destinationBucket destination-bucket)
                   source-version-id (assoc :sourceVersionId source-version-id))]
        (-> (http/request client)
            (http/with-method :post)
            (http/with-service-url :storage-url "/object/move")
            (with-storage-errors)
            (http/with-body body)
            (exec)))))

(defn copy
  "Copies an object within or across buckets. Options match `move`."
  [s opts]
  (or (ensure-storage s)
      (ensure-valid specs/MoveCopyOpts opts)
      (let [{:keys [client bucket-id]} s
            {:keys [from to destination-bucket source-version-id]} opts
            body (cond-> {:bucketId bucket-id
                          :sourceKey from
                          :destinationKey to}
                   destination-bucket (assoc :destinationBucket destination-bucket)
                   source-version-id (assoc :sourceVersionId source-version-id))]
        (-> (http/request client)
            (http/with-method :post)
            (http/with-service-url :storage-url "/object/copy")
            (with-storage-errors)
            (http/with-body body)
            (exec)))))

(defn info
  "Retrieves metadata for the object at `path`.

  ## Options

  * `:version-id` — metadata for a specific object version instead of the
    current one (requires bucket versioning)"
  ([s path] (info s path {}))
  ([s path opts]
   (or (ensure-storage s)
       (ensure-valid specs/InfoOpts opts)
       (let [{:keys [client bucket-id]} s
             request-path (append-query
                           (str "/object/info/authenticated/"
                                bucket-id "/" (clean-path path))
                           (version-id->query (:version-id opts)))
             request (with-object-url (http/request client)
                       "object/info/authenticated"
                       bucket-id
                       request-path)]
         (if (error/anomaly? request)
           (resolve-when request)
           (-> request
               (http/with-method :get)
               (with-storage-errors)
               (exec)))))))

(defn exists?
  "Returns true if the object exists, false otherwise. URL boundary
  validation errors are surfaced; other HTTP errors are still reported as
  false — call `info` if you need detail."
  [s path]
  (if (ensure-storage s)
    (resolve-when false)
    (let [{:keys [client bucket-id]} s
          request (with-object-url (http/request client)
                    "object"
                    bucket-id
                    (str "/object/" bucket-id "/" (clean-path path)))]
      (if (error/anomaly? request)
        (resolve-when request)
        (map-result (fn [resp]
                      (and (map? resp)
                           (integer? (:status resp))
                           (< (:status resp) 400)))
                    (-> request
                        (http/with-method :head)
                        (with-storage-errors)
                        (exec)))))))

(defn- append-download [url download]
  (if download
    (str url (if (str/includes? url "?") "&" "?")
         "download=" (if (true? download) "" download))
    url))

(defn get-public-url
  "Builds the public download URL for an object. Does not call the API.

  ## Options

  * `:download` — `true` triggers browser download with the object's name;
    a string sets a custom download filename.
  * `:transform` — image transform map; routes through the image render
    endpoint and appends the transform query.
  * `:version-id` — URL for a specific object version instead of the
    current one (requires bucket versioning)."
  ([s path] (get-public-url s path {}))
  ([s path opts]
   (or (specs/ensure-storage s)
       (specs/ensure-valid specs/PublicUrlOpts opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             transform (:transform opts)
             render (if (seq transform) "render/image" "object")
             base (str (:storage-url client) "/" render "/public/" bucket-id "/" cleaned)
             with-dl (append-download base (:download opts))
             query (->> [(transform->query transform)
                         (version-id->query (:version-id opts))]
                        (filter some?)
                        (str/join "&"))]
         (append-query with-dl query)))))

(defn- transform->body
  "Renders transform options into the body shape the sign endpoint
  expects (snake/camel mix matching the Storage API)."
  [transform]
  (when (seq transform)
    (cond-> {}
      (:width transform)  (assoc :width (:width transform))
      (:height transform) (assoc :height (:height transform))
      true                (assoc :resize (kw->str (or (:resize transform) "cover")))
      true                (assoc :quality (or (:quality transform) 80))
      true                (assoc :format (or (:format transform) "origin")))))

(defn create-signed-url
  "Creates a time-limited signed download URL for `path`.

  ## Options

  * `:expires-in` — TTL in seconds (required)
  * `:download` — see `get-public-url`
  * `:transform` — image transform map applied to the signed asset
  * `:version-id` — sign a specific object version instead of the current
    one (requires bucket versioning)"
  [s path opts]
  (or (ensure-storage s)
      (ensure-valid specs/SignedUrlOpts opts)
      (let [{:keys [client bucket-id]} s
            cleaned (clean-path path)
            transform (:transform opts)
            body (cond-> {:expiresIn (:expires-in opts)}
                   (seq transform) (assoc :transform (transform->body transform))
                   (:version-id opts) (assoc :versionId (:version-id opts)))
            request (with-object-url (http/request client)
                      "object/sign"
                      bucket-id
                      (str "/object/sign/" bucket-id "/" cleaned))]
        (if (error/anomaly? request)
          (resolve-when request)
          (map-result
           (fn [resp]
             (if (ok-response? resp)
               (let [signed (get-in resp [:body :signedURL])
                     full (append-download (str (:storage-url client) signed)
                                           (:download opts))]
                 (assoc resp :body (assoc (:body resp) :signedURL full)))
               resp))
           (-> request
               (http/with-method :post)
               (with-storage-errors)
               (http/with-body body)
               (exec)))))))

(defn create-signed-urls
  "Creates signed URLs for multiple `paths`.

  ## Options

  * `:expires-in` — TTL in seconds (required)
  * `:download` — applied to every returned URL"
  [s paths opts]
  (or (ensure-storage s)
      (ensure-valid specs/SignedUrlsOpts opts)
      (let [{:keys [client bucket-id]} s
            cleaned (mapv clean-path paths)]
        (map-result
         (fn [resp]
           (if (and (map? resp) (integer? (:status resp)) (< (:status resp) 400)
                    (sequential? (:body resp)))
             (let [dl (:download opts)
                   items (mapv (fn [item]
                                 (let [signed (:signedURL item)
                                       full (append-download
                                             (str (:storage-url client) signed) dl)]
                                   (assoc item :signedURL full)))
                               (:body resp))]
               (assoc resp :body items))
             resp))
         (-> (http/request client)
             (http/with-method :post)
             (http/with-service-url :storage-url (str "/object/sign/" bucket-id))
             (with-storage-errors)
             (http/with-body {:expiresIn (:expires-in opts)
                              :paths cleaned})
             (exec))))))

(defn- upload-headers
  "Builds the common header map shared by upload, update, and
  upload-to-signed-url."
  [opts]
  (let [content-type (or (:content-type opts) "text/plain;charset=UTF-8")
        cache-control (or (:cache-control opts) "3600")
        upsert (boolean (:upsert opts))]
    (cond-> {"content-type" content-type
             "cache-control" (str "max-age=" cache-control)
             "x-upsert" (str upsert)}
      (metadata->header (:metadata opts)) (assoc "x-metadata" (metadata->header (:metadata opts)))
      (seq (:content-encoding opts)) (assoc "content-encoding" (:content-encoding opts))
      (:headers opts) (merge (:headers opts)))))

(defn upload
  "Uploads `body` to `path` in the bucket via POST. On the JVM, `body` may be
  `byte[]`, `InputStream`, `File`, or a string. On ClojureScript, it may be a
  string or `js/Uint8Array`.

  Fails if the object already exists unless `:upsert`.

  ## Options

  * `:content-type` — defaults to `\"text/plain;charset=UTF-8\"`
  * `:cache-control` — number of seconds (default `\"3600\"`)
  * `:content-encoding` — e.g. `\"gzip\"`; sent as the `content-encoding`
    request header (only when present)
  * `:upsert` — overwrite if the object exists (default false)
  * `:metadata` — map of string→string stored as object metadata
  * `:headers` — extra HTTP headers"
  ([s path body] (upload s path body {}))
  ([s path body opts]
   (or (ensure-storage s)
       (ensure-valid specs/UploadBody body)
       (ensure-valid specs/FileOptions opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             request (with-object-url (http/request client)
                       "object"
                       bucket-id
                       (str "/object/" bucket-id "/" cleaned))]
         (if (error/anomaly? request)
           (resolve-when request)
           (-> request
               (http/with-method :post)
               (with-storage-errors)
               (http/with-headers (upload-headers opts))
               (http/with-body body)
               (exec)))))))

(defn update
  "Replaces the object at `path` with `body` via PUT. Unlike `upload`,
  this targets an existing object. Same options as `upload`."
  ([s path body] (update s path body {}))
  ([s path body opts]
   (or (ensure-storage s)
       (ensure-valid specs/UploadBody body)
       (ensure-valid specs/FileOptions opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             request (with-object-url (http/request client)
                       "object"
                       bucket-id
                       (str "/object/" bucket-id "/" cleaned))]
         (if (error/anomaly? request)
           (resolve-when request)
           (-> request
               (http/with-method :put)
               (with-storage-errors)
               (http/with-headers (upload-headers opts))
               (http/with-body body)
               (exec)))))))

(defn create-signed-upload-url
  "Creates a signed URL that lets a client upload to `path` without
  further authentication. Valid for two hours.

  ## Options

  * `:upsert` — allow overwriting an existing object (default false)

  On success returns `{:status :body :headers}` where `:body` is
  `{:signed-url <url> :token <token> :path <clean-path>}`. The token can
  be fed to `upload-to-signed-url`."
  ([s path] (create-signed-upload-url s path {}))
  ([s path opts]
   (or (ensure-storage s)
       (ensure-valid specs/SignedUploadOpts opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             upsert (boolean (:upsert opts))
             request (with-object-url (http/request client)
                       "object/upload/sign"
                       bucket-id
                       (str "/object/upload/sign/" bucket-id "/" cleaned))]
         (if (error/anomaly? request)
           (resolve-when request)
           (map-result
            (fn [resp]
              (if (ok-response? resp)
                (let [relative (get-in resp [:body :url])
                      full (str (:storage-url client) relative)
                      token (second (re-find #"[?&]token=([^&]+)" (or relative "")))]
                  (assoc resp :body {:signed-url full
                                     :token token
                                     :path cleaned}))
                resp))
            (-> request
                (http/with-method :post)
                (with-storage-errors)
                (http/with-headers {"x-upsert" (str upsert)})
                (exec))))))))

(defn upload-to-signed-url
  "Uploads `body` to a previously created signed upload URL using its
  `token` (see `create-signed-upload-url`). Same options as `upload`."
  ([s path token body] (upload-to-signed-url s path token body {}))
  ([s path token body opts]
   (or (ensure-storage s)
       (ensure-valid specs/UploadBody body)
       (ensure-valid specs/FileOptions opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             request (with-object-url (http/request client)
                       "object/upload/sign"
                       bucket-id
                       (str "/object/upload/sign/" bucket-id "/" cleaned))]
         (if (error/anomaly? request)
           (resolve-when request)
           (-> request
               (http/with-method :put)
               (with-storage-errors)
               (http/with-query {"token" token})
               (http/with-headers (upload-headers opts))
               (http/with-body body)
               (exec)))))))

(defn- download-path
  "Builds the object download path, switching to the image render
  endpoint when a transform is supplied."
  [bucket-id cleaned transform]
  (if (seq transform)
    (str "/render/image/authenticated/" bucket-id "/" cleaned)
    (str "/object/authenticated/" bucket-id "/" cleaned)))

(defn- cache-nonce->query
  "Renders the cache-nonce download option as a query fragment, or nil.
  Appending a nonce invalidates cached CDN copies of the object."
  [cache-nonce]
  (when cache-nonce
    (str "cacheNonce=" (platform/encode-form-component cache-nonce))))

(defn download
  "Downloads the object at `path` from a private bucket.

  Returns `{:status :body :headers}`. By default `:body` is a byte array
  (`byte[]` on the JVM, `js/Uint8Array` on ClojureScript). On the JVM,
  pass `:response-as :stream` to receive a `java.io.InputStream` (the
  caller is responsible for closing it). `:stream` is JVM-only.

  ## Options

  * `:response-as` — `:byte-array` (default), or JVM-only `:stream`
  * `:range` — `[start end]` inclusive byte range for a partial download
  * `:transform` — image transform map (renders via render/image)
  * `:cache-nonce` — value for the `cacheNonce` query param (cache busting)
  * `:version-id` — download a specific object version instead of the
    current one (requires bucket versioning)
  * `:headers` — extra request headers"
  ([s path] (download s path {}))
  ([s path opts]
   (or (ensure-storage s)
       (ensure-valid specs/DownloadOpts opts)
       (let [{:keys [client bucket-id]} s
             cleaned (clean-path path)
             transform (:transform opts)
             route (if (seq transform)
                     "render/image/authenticated"
                     "object/authenticated")
             as (or (:response-as opts) :byte-array)
             [rstart rend] (:range opts)
             range-header (when (:range opts)
                            {"range" (str "bytes=" rstart "-" rend)})
             query (->> [(transform->query transform)
                         (cache-nonce->query (:cache-nonce opts))
                         (version-id->query (:version-id opts))]
                        (filter some?)
                        (str/join "&"))
             request-path (append-query
                           (download-path bucket-id cleaned transform)
                           query)
             request (with-object-url (http/request client)
                       route
                       bucket-id
                       request-path)]
         (if (error/anomaly? request)
           (resolve-when request)
           (cond-> request
             true (http/with-method :get)
             true (with-storage-errors)
             true (http/with-response-as as)
             range-header (http/with-headers range-header)
             (:headers opts) (http/with-headers (:headers opts))
             true (exec)))))))
