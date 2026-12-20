(ns supabase.postgrest-test
  (:require [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.core.transport :as transport]
            [supabase.postgrest :as pg]
            [supabase.postgrest.encode :as enc])
  (:import (java.util.concurrent CompletableFuture)))

(def base-url "https://abc123.supabase.co")
(def test-client (client/make-client base-url "anon-key"))
(def db-url (str base-url "/rest/v1"))

(def ^:private captured (atom nil))

(defn- run-with-capture
  ([f] (run-with-capture f {:status 200 :body {:ok true} :headers {}}))
  ([f response]
   (reset! captured nil)
   (with-redefs [http/execute (fn [req]
                                (reset! captured req)
                                response)]
     [(f) @captured])))

(defn- parse-body [req] (json/read-value (:body req)))

(defn- fake-transport [handler]
  (reify transport/Transport
    (execute [_ request]
      (handler request))
    (execute-async [_ request]
      (CompletableFuture/completedFuture (handler request)))))

(defn- json-response [status body]
  {:status status
   :headers {"content-type" "application/json"}
   :body body})

(defn- capture-with-body
  "Runs `f` while recording the values passed to `http/with-body`."
  [f]
  (let [bodies (atom [])]
    (with-redefs [http/with-body
                  (fn [req body]
                    (swap! bodies conj body)
                    (assoc req :body body))]
      [(f) @bodies])))

;; ---------------------------------------------------------------------------
;; from / invalid client
;; ---------------------------------------------------------------------------

(deftest from-invalid-client-is-anomaly
  (is (error/anomaly? (pg/from {} "users"))))

(deftest from-sets-database-url
  (let [req (pg/from test-client "users")]
    (is (= :postgrest (:service req)))
    (is (= (str db-url "/users") (:url req)))
    (is (contains? (get-in req [:client :client-info]) "supabase-clj-postgrest"))
    (is (= (client/format-client-info (get-in req [:client :client-info]))
           (get-in req [:headers "x-client-info"])))))

(deftest from-opts-land-on-request
  (let [req (pg/from test-client "users"
                     {:headers {"x-trace" "t1"}
                      :schema "billing"
                      :timeout 5000
                      :retries false
                      :on-event nil
                      :log? true})]
    (is (= "t1" (get-in req [:headers "x-trace"])))
    (is (= "billing" (get-in req [:client :db :schema])))
    (is (= 5000 (:timeout req)))
    (is (false? (:retries req)))
    (is (contains? req :on-event))
    (is (true? (:log? req)))))

(deftest from-opts-schema-drives-profile-header
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users" {:schema "billing"})
                      (pg/select "*")
                      (pg/execute)))]
    (is (= "billing" (get-in req [:headers "accept-profile"])))))

(deftest from-empty-opts-match-two-arity
  (is (= (pg/from test-client "users" {})
         (pg/from test-client "users"))))

(deftest from-invalid-opts-are-anomaly
  (is (error/anomaly? (pg/from test-client "users" {:unknown true})))
  (is (error/anomaly? (pg/from test-client "users" {:timeout "soon"})))
  (is (error/anomaly? (pg/from test-client "users" {:log? "yes"})))
  (is (error/anomaly? (pg/from test-client "users" {:on-event "handler"})))
  (is (error/anomaly? (pg/from test-client "users" {:transport :invalid})))
  (is (error/anomaly? (pg/from test-client "users" {:retries :sometimes}))))

(deftest from-opts-disable-and-configure-retries
  (testing "request-level false disables the automatic GET retry"
    (let [calls (atom 0)
          t (fake-transport
             (fn [_]
               (swap! calls inc)
               (json-response 503 "{\"message\":\"temporary\"}")))
          c (client/make-client base-url "anon-key" :transport t)
          result (-> (pg/from c "users" {:retries false})
                     (pg/select [:id] {:returning true})
                     (pg/execute))]
      (is (error/anomaly? result))
      (is (= 1 @calls))))
  (testing "a retry options map retries a transient response"
    (let [calls (atom 0)
          t (fake-transport
             (fn [_]
               (if (= 1 (swap! calls inc))
                 (json-response 503 "{\"message\":\"temporary\"}")
                 (json-response 200 "[{\"id\":1}]"))))
          c (client/make-client base-url "anon-key" :transport t)
          result (-> (pg/from c "users"
                              {:retries {:max-attempts 2
                                         :initial-delay-ms 0
                                         :max-delay-ms 0
                                         :multiplier 1}})
                     (pg/select [:id] {:returning true})
                     (pg/execute))]
      (is (= 200 (:status result)))
      (is (= [{:id 1}] (:body result)))
      (is (= 2 @calls)))))

(deftest from-request-transport-overrides-client-transport
  (let [client-calls (atom 0)
        request-calls (atom 0)
        client-transport (fake-transport
                          (fn [_]
                            (swap! client-calls inc)
                            (json-response 200 "[]")))
        request-transport (fake-transport
                           (fn [_]
                             (swap! request-calls inc)
                             (json-response 200 "[{\"source\":\"request\"}]")))
        c (client/make-client base-url "anon-key" :transport client-transport)
        result @(pg/execute-async
                 (-> (pg/from c "users" {:transport request-transport})
                     (pg/select [:id] {:returning true})))]
    (is (= 200 (:status result)))
    (is (= [{:source "request"}] (:body result)))
    (is (zero? @client-calls))
    (is (= 1 @request-calls))))

(deftest from-request-on-event-overrides-or-disables-client-handler
  (let [client-events (atom [])
        request-events (atom [])
        t (fake-transport (fn [_] (json-response 200 "[]")))
        c (client/make-client base-url "anon-key"
                              :transport t
                              :on-event #(swap! client-events conj %))]
    (pg/execute
     (-> (pg/from c "users" {:on-event #(swap! request-events conj %)})
         (pg/select "*")))
    (is (= [:request-start :request-end] (mapv :event @request-events)))
    (is (empty? @client-events))
    (pg/execute
     (-> (pg/from c "users" {:on-event nil})
         (pg/select "*")))
    (is (empty? @client-events)
        "an explicit nil request handler suppresses the client handler")))

(deftest from-request-log-setting-overrides-client-default
  (let [c (client/make-client base-url "anon-key" :log? true)
        enabled (pg/from c "users" {:log? true})
        disabled (pg/from c "users" {:log? false})]
    (is (true? (:log? enabled)))
    (is (false? (:log? disabled)))
    (is (true? (get-in disabled [:client :log?])))))

;; ---------------------------------------------------------------------------
;; select
;; ---------------------------------------------------------------------------

(deftest select-star-uses-head-by-default
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/select "*")
                      (pg/execute)))]
    (is (= :head (:method req)))
    (is (= "*" (get-in req [:query "select"])))
    (is (= "count=exact" (get-in req [:headers "prefer"])))
    (is (= "public" (get-in req [:headers "accept-profile"])))))

(deftest select-with-returning-uses-get
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/select [:id :email] {:returning true :count :planned})
                      (pg/execute)))]
    (is (= :get (:method req)))
    (is (= "id,email" (get-in req [:query "select"])))
    (is (= "count=planned" (get-in req [:headers "prefer"])))))

;; ---------------------------------------------------------------------------
;; filter operators
;; ---------------------------------------------------------------------------

(deftest eq-filter-encodes-query
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/select "*")
                      (pg/eq "id" 1)
                      (pg/execute)))]
    (is (= "eq.1" (get-in req [:query "id"])))))

(deftest neq-lt-gt-lte-gte
  (doseq [[f expected] [[pg/neq "neq.x"] [pg/lt "lt.x"] [pg/gt "gt.x"]
                        [pg/lte "lte.x"] [pg/gte "gte.x"]]]
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t")
                        (pg/select "*")
                        (f "c" "x")
                        (pg/execute)))]
      (is (= expected (get-in req [:query "c"]))))))

(deftest like-ilike
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/like "name" "%john%")
                      (pg/execute)))]
    (is (= "like.%john%" (get-in req [:query "name"])))))

(deftest like-all-of
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/like-all-of "name" ["a" "b"])
                      (pg/execute)))]
    (is (= "like(all).{a,b}" (get-in req [:query "name"])))))

(deftest is-null-and-boolean
  (let [[_ req-nil] (run-with-capture
                     #(-> (pg/from test-client "t") (pg/select "*") (pg/is "x" nil) (pg/execute)))
        [_ req-bool] (run-with-capture
                      #(-> (pg/from test-client "t") (pg/select "*") (pg/is "x" true) (pg/execute)))]
    (is (= "is.null" (get-in req-nil [:query "x"])))
    (is (= "is.true" (get-in req-bool [:query "x"])))))

(deftest within-list
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/within "status" ["a" "b" "c"])
                      (pg/execute)))]
    (is (= "in.(a,b,c)" (get-in req [:query "status"])))))

(deftest contains-array-and-map
  (let [[_ req-arr] (run-with-capture
                     #(-> (pg/from test-client "t") (pg/select "*") (pg/contains "tags" ["a" "b"]) (pg/execute)))
        [_ req-map] (run-with-capture
                     #(-> (pg/from test-client "t") (pg/select "*") (pg/contains "meta" {:k "v"}) (pg/execute)))]
    (is (= "cs.{a,b}" (get-in req-arr [:query "tags"])))
    (is (= "cs.{\"k\":\"v\"}" (get-in req-map [:query "meta"])))))

(deftest overlaps-list
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/overlaps "tags" ["a" "b"])
                      (pg/execute)))]
    (is (= "ov.{a,b}" (get-in req [:query "tags"])))))

(deftest range-operators
  (doseq [[f expected] [[pg/range-lt "sl.5"]
                        [pg/range-gt "sr.5"]
                        [pg/range-gte "nxl.5"]
                        [pg/range-lte "nxr.5"]
                        [pg/range-adjacent "adj.5"]]]
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t")
                        (pg/select "*")
                        (f "c" 5)
                        (pg/execute)))]
      (is (= expected (get-in req [:query "c"]))))))

(deftest text-search-with-type-and-config
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/text-search "body" "elixir" {:type :plain :config "english"})
                      (pg/execute)))]
    (is (= "plfts(english).elixir" (get-in req [:query "body"])))))

;; ---------------------------------------------------------------------------
;; composite filters
;; ---------------------------------------------------------------------------

(deftest all-of-dsl
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/all-of [[:gt "age" 18] [:eq "status" "active"]])
                      (pg/execute)))]
    (is (= "(age.gt.18,status.eq.active)" (get-in req [:query "and"])))))

(deftest any-of-with-nested-and
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/any-of [[:gt "age" 18]
                                  [:and [[:lt "salary" 5000]
                                         [:eq "role" "junior"]]]])
                      (pg/execute)))]
    (is (= "(age.gt.18,and(salary.lt.5000,role.eq.junior))"
           (get-in req [:query "or"])))))

(deftest all-of-foreign-table
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/all-of [[:gt "age" 18]] {:foreign-table "profile"})
                      (pg/execute)))]
    (is (= "(age.gt.18)" (get-in req [:query "profile.and"])))))

(deftest negate-filter
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/negate "x" :eq 1)
                      (pg/execute)))]
    (is (= "not.eq.1" (get-in req [:query "x"])))))

(deftest match-shorthand
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/match {"a" 1 "b" 2})
                      (pg/execute)))]
    (is (= "eq.1" (get-in req [:query "a"])))
    (is (= "eq.2" (get-in req [:query "b"])))))

;; ---------------------------------------------------------------------------
;; insert / upsert / update / delete
;; ---------------------------------------------------------------------------

(deftest insert-default-prefer
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/insert {:email "a@b.com"})
                      (pg/execute)))]
    (is (= :post (:method req)))
    (is (= "public" (get-in req [:headers "content-profile"])))
    (is (= "return=representation,count=exact" (get-in req [:headers "prefer"])))
    (is (= {"email" "a@b.com"} (parse-body req)))))

(deftest insert-on-conflict
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/insert {:email "a"} {:on-conflict "email"})
                      (pg/execute)))]
    (is (= "email" (get-in req [:query "on_conflict"])))
    (is (re-find #"on_conflict=email" (get-in req [:headers "prefer"])))
    (is (re-find #"resolution=merge-duplicates" (get-in req [:headers "prefer"])))))

(deftest upsert-prefer
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/upsert {:email "a"} {:on-conflict "email"})
                      (pg/execute)))]
    (is (= :post (:method req)))
    (is (re-find #"resolution=merge-duplicates" (get-in req [:headers "prefer"])))))

(deftest bulk-insert-passes-vector-to-with-body
  (let [rows [{:email "a@b.com"}
              {:email "c@d.com"}]
        [req bodies] (capture-with-body
                      #(-> (pg/from test-client "users")
                           (pg/insert rows)))]
    (is (= :post (:method req)))
    (is (= [rows] bodies))))

(deftest bulk-upsert-passes-vector-to-with-body
  (let [rows [{:email "a@b.com"}
              {:email "c@d.com"}]
        [req bodies] (capture-with-body
                      #(-> (pg/from test-client "users")
                           (pg/upsert rows {:on-conflict "email"})))]
    (is (= :post (:method req)))
    (is (= "email" (get-in req [:query "on_conflict"])))
    (is (= [rows] bodies))))

(deftest update-uses-patch
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/eq "id" 1)
                      (pg/update {:name "Jane"})
                      (pg/execute)))]
    (is (= :patch (:method req)))
    (is (= "eq.1" (get-in req [:query "id"])))
    (is (= {"name" "Jane"} (parse-body req)))))

(deftest delete-uses-delete
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "users")
                      (pg/eq "id" 1)
                      (pg/delete)
                      (pg/execute)))]
    (is (= :delete (:method req)))
    (is (= "eq.1" (get-in req [:query "id"])))))

;; ---------------------------------------------------------------------------
;; rpc
;; ---------------------------------------------------------------------------

(deftest rpc-default-is-post
  (let [[_ req] (run-with-capture
                 #(-> (pg/rpc test-client "ping" {:n 1}) (pg/execute)))]
    (is (= :post (:method req)))
    (is (= (str db-url "/rpc/ping") (:url req)))
    (is (= {"n" 1} (parse-body req)))
    (is (contains? (get-in req [:client :client-info]) "supabase-clj-postgrest"))
    (is (= (client/format-client-info (get-in req [:client :client-info]))
           (get-in req [:headers "x-client-info"])))))

(deftest rpc-get-puts-args-in-query
  (let [[_ req] (run-with-capture
                 #(-> (pg/rpc test-client "f" {:a 1 :b [2 3]} {:get true})
                      (pg/execute)))]
    (is (= :get (:method req)))
    (is (= "1" (get-in req [:query "a"])))
    (is (= "{2,3}" (get-in req [:query "b"])))))

(deftest rpc-head-no-body
  (let [[_ req] (run-with-capture
                 #(-> (pg/rpc test-client "f" {} {:head true})
                      (pg/execute)))]
    (is (= :head (:method req)))))

(deftest rpc-count-header
  (let [[_ req] (run-with-capture
                 #(-> (pg/rpc test-client "f" {} {:count :exact})
                      (pg/execute)))]
    (is (= "count=exact" (get-in req [:headers "prefer"])))))

(deftest rpc-preserves-client-prefer
  (let [c (client/make-client base-url "anon-key"
                              :global {:headers
                                       {"prefer" "timezone=Asia/Tashkent"}})
        req (pg/rpc c "get_status" {} {:count :exact})]
    (is (= "timezone=Asia/Tashkent, count=exact"
           (get-in req [:headers "prefer"])))))

(deftest rpc-replaces-existing-count-prefer
  (let [c (client/make-client base-url "anon-key"
                              :global {:headers
                                       {"prefer" "anything, count=planned"}})
        req (pg/rpc c "get_status" {} {:count :exact})]
    (is (= "anything, count=exact"
           (get-in req [:headers "prefer"])))))

(deftest prefer-replacement-is-case-insensitive
  (testing "rpc replaces a mixed-case count preference"
    (let [c (client/make-client base-url "anon-key"
                                :global {:headers
                                         {"prefer" "Count=planned, TimeZone=UTC"}})
          req (pg/rpc c "get_status" {} {:count :exact})]
      (is (= "TimeZone=UTC, count=exact"
             (get-in req [:headers "prefer"])))))
  (testing "max-affected replaces mixed-case handling and max-affected"
    (let [c (client/make-client base-url "anon-key"
                                :global {:headers
                                         {"prefer" "Max-Affected=10, Handling=lenient, TimeZone=UTC"}})
          req (pg/max-affected (pg/from c "messages") 2)]
      (is (= "TimeZone=UTC, handling=strict, max-affected=2"
             (get-in req [:headers "prefer"]))))))

(deftest thread-first-request-controls-work-on-rpc
  (let [events (atom [])
        seen (atom nil)
        t (fake-transport
           (fn [request]
             (reset! seen request)
             (json-response 200 "{\"ok\":true}")))
        req (-> (pg/rpc test-client "ping" {:n 1})
                (pg/with-timeout 2500)
                (pg/with-on-event #(swap! events conj %))
                (pg/with-transport t)
                (pg/with-logging true)
                (pg/with-headers {"x-trace" "rpc"})
                (pg/with-retries false))]
    (is (= :post (:method req)))
    (is (= {"n" 1} (parse-body req)))
    (is (= :postgrest (:service req)))
    (is (contains? (get-in req [:client :client-info]) "supabase-clj-postgrest"))
    (is (= 2500 (:timeout req)))
    (is (= "rpc" (get-in req [:headers "x-trace"])))
    (is (true? (:log? req)))
    (is (false? (:retries req)))
    (let [result @(pg/execute-async req)]
      (is (= {:ok true} (:body result)))
      (is (= 2500 (:timeout @seen)))
      (is (= [:request-start :request-end] (mapv :event @events))))))

;; ---------------------------------------------------------------------------
;; transforms
;; ---------------------------------------------------------------------------

(deftest order-default-is-desc
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/order "created_at")
                      (pg/execute)))]
    (is (= "created_at.desc.nullslast" (get-in req [:query "order"])))))

(deftest order-stacks
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/order "id" {:asc true})
                      (pg/order "name" {:asc false :null-first true})
                      (pg/execute)))]
    (is (= "id.asc.nullslast,name.desc.nullsfirst"
           (get-in req [:query "order"])))))

(deftest limit-and-range
  (let [[_ req-limit] (run-with-capture
                       #(-> (pg/from test-client "t") (pg/select "*") (pg/limit 10) (pg/execute)))
        [_ req-range] (run-with-capture
                       #(-> (pg/from test-client "t") (pg/select "*") (pg/range 0 9) (pg/execute)))]
    (is (= "10" (get-in req-limit [:query "limit"])))
    (is (= "0" (get-in req-range [:query "offset"])))
    (is (= "10" (get-in req-range [:query "limit"])))))

(deftest csv-accept-header
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t") (pg/select "*") (pg/csv) (pg/execute)))]
    (is (= "text/csv" (get-in req [:headers "accept"])))
    (is (= identity (:decoder req)) "raw-text decoder installed")))

(deftest single-accept
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t") (pg/select "*") (pg/single) (pg/execute)))]
    (is (= "application/vnd.pgrst.object+json"
           (get-in req [:headers "accept"])))))

(deftest strip-nulls-accept
  (testing "array media type by default"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t") (pg/select "*") (pg/strip-nulls) (pg/execute)))]
      (is (= "application/vnd.pgrst.array+json;nulls=stripped"
             (get-in req [:headers "accept"])))))
  (testing "object media type after single"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t") (pg/select "*") (pg/single) (pg/strip-nulls) (pg/execute)))]
      (is (= "application/vnd.pgrst.object+json;nulls=stripped"
             (get-in req [:headers "accept"])))))
  (testing "anomaly with csv"
    (is (error/anomaly?
         (-> (pg/from test-client "t") (pg/select "*") (pg/csv) (pg/strip-nulls))))))

(deftest default-retries
  (testing "GET requests opt into retries by default"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t") (pg/select [:id] {:returning true}) (pg/execute)))]
      (is (= :get (:method req)))
      (is (true? (:retries req)))))
  (testing "HEAD requests opt into retries by default"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t") (pg/select "*") (pg/execute)))]
      (is (= :head (:method req)))
      (is (true? (:retries req)))))
  (testing "mutations carry no implicit retry policy"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t") (pg/insert {:a 1}) (pg/execute)))]
      (is (not (contains? req :retries)))))
  (testing "explicit per-request opt-out wins"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t")
                        (pg/select [:id] {:returning true})
                        (pg/with-retries false)
                        (pg/execute)))]
      (is (false? (:retries req)))))
  (testing "explicit per-request policy wins"
    (let [[_ req] (run-with-capture
                   #(-> (pg/from test-client "t")
                        (pg/insert {:a 1})
                        (pg/with-retries 2)
                        (pg/execute)))]
      (is (= 2 (:retries req)))))
  (testing "client-level config suppresses the default"
    (let [c (client/make-client base-url "anon-key" :retries {:max-attempts 5})
          [_ req] (run-with-capture
                   #(-> (pg/from c "t") (pg/select [:id] {:returning true}) (pg/execute)))]
      (is (not (contains? req :retries))))))

(deftest explain-header-formed
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/select "*")
                      (pg/explain {:analyze true :format :json})
                      (pg/execute)))
        accept (get-in req [:headers "accept"])]
    (is (re-find #"application/vnd\.pgrst\.plan\+json;" accept))
    (is (re-find #"options:analyze" accept))))

(deftest rollback-merges-prefer
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/insert {:a 1})
                      (pg/rollback)
                      (pg/execute)))]
    (is (re-find #"tx=rollback" (get-in req [:headers "prefer"])))
    (is (re-find #"return=representation" (get-in req [:headers "prefer"])))))

(deftest returning-sets-select-and-prefer
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/insert {:a 1})
                      (pg/returning [:id :name])
                      (pg/execute)))]
    (is (= "id,name" (get-in req [:query "select"])))
    (is (re-find #"return=representation" (get-in req [:headers "prefer"])))))

(deftest max-affected-replaces-earlier-limit
  (let [req (-> (pg/from test-client "messages")
                (pg/delete)
                (pg/max-affected 10)
                (pg/max-affected 1))]
    (is (= "return=representation, count=exact, handling=strict, max-affected=1"
           (get-in req [:headers "prefer"])))))

(deftest max-affected-replaces-client-handling
  (let [c (client/make-client base-url "anon-key"
                              :global {:headers
                                       {"prefer" "handling=lenient, timezone=UTC"}})
        req (pg/max-affected (pg/from c "messages") 1)]
    (is (= "timezone=UTC, handling=strict, max-affected=1"
           (get-in req [:headers "prefer"])))))

(deftest max-affected-composes-with-count-returning-and-rollback
  (let [req (-> (pg/from test-client "messages")
                (pg/delete {:count :exact})
                (pg/returning [:id])
                (pg/rollback)
                (pg/max-affected 2))
        prefer (get-in req [:headers "prefer"])]
    (is (= "id" (get-in req [:query "select"])))
    (is (re-find #"count=exact" prefer))
    (is (re-find #"tx=rollback" prefer))
    (is (= 1 (count (re-seq #"max-affected=" prefer))))
    (is (re-find #"max-affected=2" prefer))))

(deftest max-affected-composes-with-schema
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "messages")
                      (pg/schema "private")
                      (pg/update {:body "edited"})
                      (pg/max-affected 1)
                      (pg/execute)))]
    (is (= "private" (get-in req [:headers "content-profile"])))
    (is (= "return=representation, count=exact, handling=strict, max-affected=1"
           (get-in req [:headers "prefer"])))))

;; ---------------------------------------------------------------------------
;; schema + media type
;; ---------------------------------------------------------------------------

(deftest schema-overrides-profile-header
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/schema "private")
                      (pg/select "*")
                      (pg/execute)))]
    (is (= "private" (get-in req [:headers "accept-profile"])))))

(deftest mutation-uses-content-profile
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/schema "private")
                      (pg/insert {:a 1})
                      (pg/execute)))]
    (is (= "private" (get-in req [:headers "content-profile"])))))

(deftest with-custom-media-type-csv
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "t")
                      (pg/with-custom-media-type :csv)
                      (pg/select "*")
                      (pg/execute)))]
    (is (= "text/csv" (get-in req [:headers "accept"])))))

;; ---------------------------------------------------------------------------
;; aggregations
;; ---------------------------------------------------------------------------

(deftest aggregations-build-select-strings
  (is (= "amount.sum()" (pg/sum "amount")))
  (is (= "avg_amount:amount.avg()" (pg/avg "amount" {:as "avg_amount"})))
  (is (= "amount.min()" (pg/min "amount")))
  (is (= "amount.max()" (pg/max "amount")))
  (is (= "amount.count()" (pg/count "amount"))))

;; ---------------------------------------------------------------------------
;; error enrichment
;; ---------------------------------------------------------------------------

(deftest error-body-fields-enrich-anomaly
  (let [[result _] (run-with-capture
                    #(-> (pg/from test-client "t") (pg/select "*") (pg/execute))
                    (error/from-http-response 400
                                              {:message "boom" :hint "try X"
                                               :code "PGRST123" :details "row 5"}
                                              :postgrest))]
    (is (error/anomaly? result))
    (is (= :database-error (:supabase/code result)))
    (is (= "boom" (:cognitect.anomalies/message result)))
    (is (= "boom" (:postgrest/message result)))
    (is (= "try X" (:postgrest/hint result)))
    (is (= "PGRST123" (:postgrest/code result)))
    (is (= "row 5" (:postgrest/details result)))))

(deftest error-known-code-refines-category
  (testing "PGRST116 -> not-found"
    (let [[result _] (run-with-capture
                      #(-> (pg/from test-client "t") (pg/single) (pg/execute))
                      (error/from-http-response 406
                                                {:message "no rows" :code "PGRST116"}
                                                :postgrest))]
      (is (= :cognitect.anomalies/not-found (:cognitect.anomalies/category result)))
      (is (= "PGRST116" (:postgrest/code result)))))
  (testing "42501 -> forbidden"
    (let [[result _] (run-with-capture
                      #(-> (pg/from test-client "t") (pg/select "*") (pg/execute))
                      (error/from-http-response 400
                                                {:message "denied" :code "42501"}
                                                :postgrest))]
      (is (= :cognitect.anomalies/forbidden (:cognitect.anomalies/category result))))))

;; ---------------------------------------------------------------------------
;; embed (resource embedding / join hints)
;; ---------------------------------------------------------------------------

(deftest embed-builds-select-strings
  (is (= "messages(id,content)" (pg/embed "messages" [:id :content])))
  (is (= "messages!inner(id,content)" (pg/embed "messages" [:id :content] {:inner true})))
  (is (= "messages!left(*)" (pg/embed "messages" "*" {:left true})))
  (is (= "author:users!author_id(name)"
         (pg/embed "users" [:name] {:as "author" :hint "author_id"}))))

(deftest embed-inside-select
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "threads")
                      (pg/select ["id" (pg/embed "messages" [:body] {:inner true})]
                                 {:returning true})
                      (pg/execute)))]
    (is (= "id,messages!inner(body)" (get-in req [:query "select"])))))

;; ---------------------------------------------------------------------------
;; encode (type coercion helpers)
;; ---------------------------------------------------------------------------

(deftest encode-helpers
  (is (= "{a,b,c}" (enc/pg-array ["a" "b" "c"])))
  (is (= "{1,2,NULL}" (enc/pg-array [1 2 nil])))
  (is (= "{\"a,b\",c}" (enc/pg-array ["a,b" "c"]))
      "elements with commas are quoted")
  (is (= "[1,10)" (enc/pg-range 1 10)))
  (is (= "[1,10]" (enc/pg-range 1 10 "[]")))
  (is (= "(,5)" (enc/pg-range nil 5 "()")) "unbounded low")
  (is (= "true" (enc/pg-bool true)))
  (is (= "false" (enc/pg-bool false)))
  (is (= "2026-06-20T00:00:00Z"
         (enc/->iso (java.time.Instant/parse "2026-06-20T00:00:00Z")))))

(deftest encode-range-with-instants
  (let [lo (java.time.Instant/parse "2026-01-01T00:00:00Z")
        hi (java.time.Instant/parse "2026-02-01T00:00:00Z")]
    (is (= "[2026-01-01T00:00:00Z,2026-02-01T00:00:00Z)" (enc/pg-range lo hi)))))

;; ---------------------------------------------------------------------------
;; execute-async
;; ---------------------------------------------------------------------------

(deftest execute-async-enriches-anomaly
  (with-redefs [http/execute-async
                (fn [_]
                  (CompletableFuture/completedFuture
                   (error/from-http-response 406 {:message "no rows" :code "PGRST116"}
                                             :postgrest)))]
    (let [res @(pg/execute-async (-> (pg/from test-client "t") (pg/single)))]
      (is (= :cognitect.anomalies/not-found (:cognitect.anomalies/category res)))
      (is (= "PGRST116" (:postgrest/code res))))))

(deftest execute-async-short-circuits-bad-client
  (let [res @(pg/execute-async (pg/from {} "t"))]
    (is (error/anomaly? res))))

(deftest execute-async-cancellation
  (let [raw (CompletableFuture.)
        t (reify transport/Transport
            (execute [_ _] (throw (UnsupportedOperationException.)))
            (execute-async [_ _] raw))
        c (client/make-client base-url "anon-key" :transport t)
        fut (pg/execute-async (-> (pg/from c "t") (pg/select "*")))]
    (is (true? (future-cancel fut)))
    (is (true? (.isCancelled raw)) "cancellation reaches the in-flight request")))

;; ---------------------------------------------------------------------------
;; rls headers
;; ---------------------------------------------------------------------------

(deftest with-access-token-overrides-authorization
  (let [[_ req] (run-with-capture
                 #(-> (pg/from test-client "documents")
                      (pg/select "*")
                      (pg/with-access-token "user-jwt")
                      (pg/execute)))]
    (is (= "Bearer user-jwt" (get-in req [:headers "authorization"])))))

(deftest with-jwt-claim-sets-single-header
  (let [req (-> (pg/from test-client "documents")
                (pg/select "*")
                (pg/with-jwt-claim :tenant "t1"))]
    (is (= "t1" (get-in req [:headers "x-jwt-tenant"])))))

(deftest with-jwt-claims-merge-and-stringify
  (let [req (-> (pg/from test-client "documents")
                (pg/select "*")
                (pg/with-jwt-claims {:tenant "t1" "role" :admin :level 3}))]
    (is (= "t1" (get-in req [:headers "x-jwt-tenant"])))
    (is (= ":admin" (get-in req [:headers "x-jwt-role"]))
        "values are stringified via `str`")
    (is (= "3" (get-in req [:headers "x-jwt-level"])))
    (is (= "count=exact" (get-in req [:headers "prefer"]))
        "unrelated headers already on the request are preserved")))

;; ---------------------------------------------------------------------------
;; get-openapi-spec
;; ---------------------------------------------------------------------------

(deftest get-openapi-spec-requests-rest-root
  (let [[resp req] (run-with-capture
                    #(pg/get-openapi-spec test-client)
                    {:status 200 :headers {}
                     :body {:swagger "2.0" :info {:title "PostgREST API"}
                            :paths {"/users" {}}}})]
    (is (= :get (:method req)))
    (is (= (str db-url "/") (:url req)))
    (is (= :postgrest (:service req)))
    (is (= "application/openapi+json" (get-in req [:headers "accept"])))
    (is (= "public" (get-in req [:headers "accept-profile"])))
    (is (= true (:retries req)) "idempotent GET picks up the default retry policy")
    (is (= "2.0" (get-in resp [:body :swagger])))
    (is (contains? (get-in req [:client :client-info]) "supabase-clj-postgrest"))
    (is (= (client/format-client-info (get-in req [:client :client-info]))
           (get-in req [:headers "x-client-info"])))))

(deftest get-openapi-spec-schema-variant
  (let [[_ req] (run-with-capture
                 #(pg/get-openapi-spec test-client {:schema "billing"}))]
    (is (= "billing" (get-in req [:headers "accept-profile"])))))

(deftest get-openapi-spec-uses-client-schema
  (let [c (client/make-client base-url "anon-key" :db {:schema "private"})
        [_ req] (run-with-capture #(pg/get-openapi-spec c))]
    (is (= "private" (get-in req [:headers "accept-profile"])))))

(deftest get-openapi-spec-invalid-client
  (is (error/anomaly? (pg/get-openapi-spec {}))))

(deftest get-openapi-spec-enriches-anomaly
  (with-redefs [http/execute
                (fn [_]
                  (error/from-http-response 400 {:message "schema not exposed"
                                                 :code "PGRST106"}
                                            :postgrest))]
    (let [res (pg/get-openapi-spec test-client)]
      (is (error/anomaly? res))
      (is (= "schema not exposed" (:cognitect.anomalies/message res)))
      (is (= "PGRST106" (:postgrest/code res))))))
