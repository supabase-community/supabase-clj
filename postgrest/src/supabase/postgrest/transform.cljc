(ns supabase.postgrest.transform
  "Result-shape transforms: order, limit, range, single, csv, geojson,
  explain, rollback, returning."
  (:refer-clojure :exclude [range])
  (:require [clojure.string :as str]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.postgrest.prefer :as prefer]
            [supabase.postgrest.specs :as specs]))

;; ---------------------------------------------------------------------------
;; Media-type table
;; ---------------------------------------------------------------------------

(def accept-headers
  {:default      "*/*"
   :csv          "text/csv"
   :json         "application/json"
   :openapi      "application/openapi+json"
   :postgis      "application/geo+json"
   :pgrst-plan   "application/vnd.pgrst.plan+json"
   :pgrst-object "application/vnd.pgrst.object+json"
   :pgrst-array  "application/vnd.pgrst.array+json"})

(defn set-accept
  "Replaces the request's `accept` header with the value mapped to
  `media-type` (a keyword from `accept-headers`)."
  [req media-type]
  (let [header (get accept-headers media-type (:default accept-headers))]
    (http/with-headers req {"accept" header})))

;; ---------------------------------------------------------------------------
;; order / limit / range
;; ---------------------------------------------------------------------------

(defn order
  "Order results by `column`. Multiple calls stack.

  Opts:
    :asc          — boolean (default false → desc, matching elixir port)
    :null-first   — boolean (default false → nullslast)
    :foreign-table — scope order to a related table"
  ([req column] (order req column {}))
  ([req column opts]
   (or (specs/ensure-valid specs/OrderOpts opts)
       (let [direction (if (:asc opts) "asc" "desc")
             nulls (if (:null-first opts) "nullsfirst" "nullslast")
             foreign (:foreign-table opts)
             k (if foreign (str foreign ".order") "order")
             value (str column "." direction "." nulls)]
         (http/merge-query-param req k value ",")))))

(defn limit
  "Limit results to `n`. Optionally scope to a foreign table."
  ([req n] (limit req n {}))
  ([req n opts]
   (or (specs/ensure-valid specs/ForeignTableOpts opts)
       (let [foreign (:foreign-table opts)
             k (if foreign (str foreign ".limit") "limit")]
         (http/with-query req {k (str n)})))))

(defn range
  "0-based inclusive range. `(range req 1 3)` returns rows 2, 3, 4."
  ([req from to] (range req from to {}))
  ([req from to opts]
   (or (specs/ensure-valid specs/ForeignTableOpts opts)
       (let [foreign (:foreign-table opts)
             offset-k (if foreign (str foreign ".offset") "offset")
             limit-k  (if foreign (str foreign ".limit") "limit")]
         (-> req
             (http/with-query {offset-k (str from)})
             (http/with-query {limit-k (str (inc (- to from)))}))))))

;; ---------------------------------------------------------------------------
;; single / maybe-single / csv / geojson
;; ---------------------------------------------------------------------------

(defn single
  "Return data as a single object instead of an array. Errors if rows != 1."
  [req]
  (set-accept req :pgrst-object))

(defn maybe-single
  "Like `single` but tolerates 0-row results. GET requests use json; other
  methods use pgrst-object."
  [req]
  (if (= :get (:method req))
    (set-accept req :json)
    (set-accept req :pgrst-object)))

(defn csv
  "Return data as a CSV string.

  Installs an identity body decoder so the response is returned as raw text
  instead of being run through the default JSON decoder (which would, e.g.,
  coerce a single-numeric-column CSV into a number). Parse the CSV with the
  library of your choice."
  [req]
  (-> req
      (http/with-headers {"accept" "text/csv"})
      (http/with-decoder identity)))

(defn geojson
  "Return data as a GeoJSON object. The response is valid JSON and is
  decoded into a map by the default decoder."
  [req]
  (http/with-headers req {"accept" "application/geo+json"}))

(defn strip-nulls
  "Omits null-valued properties from the returned JSON objects
  (`nulls=stripped`, requires PostgREST 11.2+).

  Sets the accept header to `application/vnd.pgrst.object+json;nulls=stripped`
  when `single` is in effect, otherwise
  `application/vnd.pgrst.array+json;nulls=stripped`. Cannot be combined with
  `csv` — returns an anomaly in that case. Mirrors postgrest-js
  `stripNulls()`."
  [req]
  (let [accept (get-in req [:headers "accept"])]
    (if (= "text/csv" accept)
      (error/anomaly :cognitect.anomalies/incorrect
                     {:cognitect.anomalies/message "strip-nulls cannot be used with csv"
                      :supabase/service :postgrest})
      (http/with-headers req {"accept" (if (= "application/vnd.pgrst.object+json" accept)
                                         "application/vnd.pgrst.object+json;nulls=stripped"
                                         "application/vnd.pgrst.array+json;nulls=stripped")}))))

;; ---------------------------------------------------------------------------
;; explain
;; ---------------------------------------------------------------------------

(def ^:private explain-defaults
  {:analyze false :verbose false :settings false :buffers false :wal false})

(defn explain
  "Return the EXPLAIN plan for the query. Requires `db_plan_enabled`
  on the Supabase project."
  ([req] (explain req {}))
  ([req opts]
   (or (specs/ensure-valid specs/ExplainOpts opts)
       (let [format (let [f (or (:format opts) :text)]
                      (if (#{:json :text} f) (str "+" (name f) ";") "+text;"))
             merged (merge explain-defaults (dissoc opts :format))
             flags (->> merged
                        (filter (fn [[_ v]] v))
                        (map (fn [[k _]] (name k)))
                        (str/join "|"))
             opts-str (str "options:" flags)
             current-accept (or (get-in req [:headers "accept"]) "application/json")
             for-mediatype (str "for=" current-accept)
             plan (str "application/vnd.pgrst.plan" format ";"
                       for-mediatype ";" opts-str)]
         (http/with-headers req {"accept" plan})))))

;; ---------------------------------------------------------------------------
;; rollback / returning
;; ---------------------------------------------------------------------------

(defn rollback
  "Run the query without committing. Data still returned."
  [req]
  (let [existing (get-in req [:headers "prefer"])
        new-prefer (if existing
                     (str existing ",tx=rollback")
                     "tx=rollback")]
    (http/with-headers req {"prefer" new-prefer})))

(defn returning
  "Selects which columns are returned for INSERT/UPDATE/UPSERT/DELETE.

  `columns` is `[]` (all columns), a vector of names, or `\"*\"`."
  ([req] (returning req []))
  ([req columns]
   (let [col-name (fn [c] (if (keyword? c) (name c) (str/trim (str c))))
         cols-str (cond
                    (= "*" columns) "*"
                    (or (nil? columns) (and (sequential? columns) (empty? columns))) "*"
                    (sequential? columns) (str/join "," (map col-name columns))
                    :else (str columns))
         existing-prefer (get-in req [:headers "prefer"])
         new-prefer (if existing-prefer
                      (str existing-prefer ",return=representation")
                      "return=representation")]
     (-> req
         (http/with-query {"select" cols-str})
         (http/with-headers {"prefer" new-prefer})))))

(defn max-affected
  "Sets the maximum number of rows the request may affect
  (`max-affected=<rows>` with `handling=strict`). Requires PostgREST 13+
  and is intended for UPDATE/DELETE (and RPC functions returning a SETOF).

  Replaces any earlier `max-affected` or `handling` preference, including
  one supplied by the client headers, while keeping the other preferences
  on the request."
  [req rows]
  (prefer/apply-preferences req ["handling=strict" (str "max-affected=" rows)]))
