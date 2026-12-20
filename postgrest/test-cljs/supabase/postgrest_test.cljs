(ns supabase.postgrest-test
  (:require [cljs.test :refer [deftest is testing async]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.core.transport :as transport]
            [supabase.postgrest :as pg]
            [supabase.postgrest.encode :as enc]))

(defn- fake-transport
  "Transport that replays `handler` responses. `handler` receives the
  transport request map and returns a response map."
  [handler]
  (reify transport/Transport
    (execute [_ _]
      (throw (js/Error. "sync execute unavailable in tests")))
    (execute-async [_ request]
      (js/Promise.resolve (handler request)))))

(defn- test-client
  ([] (test-client {}))
  ([opts]
   (apply client/make-client "https://abc.supabase.co" "key"
          (mapcat identity opts))))

(defn- capture-with-body
  "Runs `f` while recording the values passed to `http/with-body`."
  [f]
  (let [bodies (atom [])]
    (with-redefs [http/with-body
                  (fn [req body]
                    (swap! bodies conj body)
                    (assoc req :body body))]
      [(f) @bodies])))

(deftest builder-test
  (let [req (-> (pg/from (test-client) "users")
                (pg/select "*")
                (pg/eq "active" true)
                (pg/order "created_at")
                (pg/limit 10))]
    (testing "resolves the REST URL"
      (is (= "https://abc.supabase.co/rest/v1/users" (:url req))))
    (testing "accumulates query params"
      (is (= "*" (get-in req [:query "select"])))
      (is (= "eq.true" (get-in req [:query "active"])))
      (is (= "created_at.desc.nullslast" (get-in req [:query "order"])))
      (is (= "10" (get-in req [:query "limit"]))))
    (testing "HEAD select by default (count only)"
      (is (= :head (:method req))))))

(deftest from-opts-test
  (testing "per-request options land on the request"
    (let [req (pg/from (test-client) "users"
                       {:headers {"x-trace" "t1"}
                        :schema "billing"
                        :timeout 5000})]
      (is (= "t1" (get-in req [:headers "x-trace"])))
      (is (= "billing" (get-in req [:client :db :schema])))
      (is (= 5000 (:timeout req)))))
  (testing "invalid opts are an anomaly"
    (is (error/anomaly? (pg/from (test-client) "users" {:unknown true}))))
  (testing "empty opts match the two-arity call"
    (is (= (pg/from (test-client) "users" {})
           (pg/from (test-client) "users")))))

(deftest from-opts-disable-default-retries-test
  (async done
         (let [calls (atom 0)
               t (fake-transport
                  (fn [_]
                    (swap! calls inc)
                    {:status 503
                     :headers {"content-type" "application/json"}
                     :body "{\"message\":\"temporary\"}"}))]
           (-> (-> (pg/from (test-client {:transport t}) "users"
                            {:retries false})
                   (pg/select [:id] {:returning true})
                   (pg/execute))
               (.then (fn [resp]
                        (is (error/anomaly? resp))
                        (is (= 1 @calls))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest from-request-transport-overrides-client-test
  (async done
         (let [client-calls (atom 0)
               request-calls (atom 0)
               client-t (fake-transport
                         (fn [_]
                           (swap! client-calls inc)
                           {:status 200
                            :headers {"content-type" "application/json"}
                            :body "[]"}))
               request-t (fake-transport
                          (fn [_]
                            (swap! request-calls inc)
                            {:status 200
                             :headers {"content-type" "application/json"}
                             :body "[{\"source\":\"request\"}]"}))]
           (-> (-> (pg/from (test-client {:transport client-t}) "users"
                            {:transport request-t})
                   (pg/select [:id] {:returning true})
                   (pg/execute))
               (.then (fn [resp]
                        (is (= 200 (:status resp)))
                        (is (= [{:source "request"}] (:body resp)))
                        (is (zero? @client-calls))
                        (is (= 1 @request-calls))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest rpc-request-control-helpers-test
  (async done
         (let [events (atom [])
               seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/json"}
                     :body "{\"ok\":true}"}))
               rpc-req (pg/rpc (test-client) "ping" {:n 1})
               req (-> rpc-req
                       (pg/with-timeout 2500)
                       (pg/with-on-event #(swap! events conj %))
                       (pg/with-transport t)
                       (pg/with-logging true)
                       (pg/with-headers {"x-trace" "rpc"})
                       (pg/with-retries false))]
           (is (= :post (:method req)))
           (is (= (:body rpc-req) (:body req)))
           (is (= :postgrest (:service req)))
           (is (contains? (get-in req [:client :client-info])
                          "supabase-clj-postgrest"))
           (is (= 2500 (:timeout req)))
           (is (= "rpc" (get-in req [:headers "x-trace"])))
           (is (true? (:log? req)))
           (is (false? (:retries req)))
           (-> (pg/execute-async req)
               (.then (fn [resp]
                        (is (= {:ok true} (:body resp)))
                        (is (= 2500 (:timeout @seen)))
                        (is (= [:request-start :request-end]
                               (mapv :event @events)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest rpc-preserves-client-prefer-test
  (let [c (test-client {:global {:headers
                                 {"prefer" "timezone=Asia/Tashkent"}}})
        req (pg/rpc c "get_status" {} {:count :exact})]
    (is (= "timezone=Asia/Tashkent, count=exact"
           (get-in req [:headers "prefer"])))))

(deftest rpc-replaces-existing-count-prefer-test
  (let [c (test-client {:global {:headers
                                 {"prefer" "anything, count=planned"}}})
        req (pg/rpc c "get_status" {} {:count :exact})]
    (is (= "anything, count=exact"
           (get-in req [:headers "prefer"])))))

(deftest prefer-replacement-is-case-insensitive-test
  (testing "rpc replaces a mixed-case count preference"
    (let [c (test-client {:global {:headers
                                   {"prefer" "Count=planned, TimeZone=UTC"}}})
          req (pg/rpc c "get_status" {} {:count :exact})]
      (is (= "TimeZone=UTC, count=exact"
             (get-in req [:headers "prefer"])))))
  (testing "max-affected replaces mixed-case handling and max-affected"
    (let [c (test-client {:global {:headers
                                   {"prefer" "Max-Affected=10, Handling=lenient, TimeZone=UTC"}}})
          req (pg/max-affected (pg/from c "messages") 2)]
      (is (= "TimeZone=UTC, handling=strict, max-affected=2"
             (get-in req [:headers "prefer"]))))))

(deftest bulk-insert-passes-vector-to-with-body-test
  (let [rows [{:email "a@b.com"}
              {:email "c@d.com"}]
        [req bodies] (capture-with-body
                      #(-> (pg/from (test-client) "users")
                           (pg/insert rows)))]
    (is (= :post (:method req)))
    (is (= [rows] bodies))))

(deftest bulk-upsert-passes-vector-to-with-body-test
  (let [rows [{:email "a@b.com"}
              {:email "c@d.com"}]
        [req bodies] (capture-with-body
                      #(-> (pg/from (test-client) "users")
                           (pg/upsert rows {:on-conflict "email"})))]
    (is (= :post (:method req)))
    (is (= "email" (get-in req [:query "on_conflict"])))
    (is (= [rows] bodies))))

(deftest max-affected-replaces-earlier-limit-test
  (let [req (-> (pg/from (test-client) "messages")
                (pg/delete)
                (pg/max-affected 10)
                (pg/max-affected 1))]
    (is (= "return=representation, count=exact, handling=strict, max-affected=1"
           (get-in req [:headers "prefer"])))))

(deftest max-affected-replaces-client-handling-test
  (let [c (test-client {:global {:headers
                                 {"prefer" "handling=lenient, timezone=UTC"}}})
        req (pg/max-affected (pg/from c "messages") 1)]
    (is (= "timezone=UTC, handling=strict, max-affected=1"
           (get-in req [:headers "prefer"])))))

(deftest max-affected-composes-with-count-returning-and-rollback-test
  (let [req (-> (pg/from (test-client) "messages")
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

(deftest max-affected-composes-with-schema-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/json"}
                     :body "[]"}))]
           (-> (-> (pg/from (test-client {:transport t}) "messages")
                   (pg/schema "private")
                   (pg/update {:body "edited"})
                   (pg/max-affected 1)
                   (pg/execute))
               (.then (fn [_]
                        (is (= "private"
                               (get-in @seen [:headers "content-profile"])))
                        (is (= "return=representation, count=exact, handling=strict, max-affected=1"
                               (get-in @seen [:headers "prefer"])))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest execute-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/json"}
                     :body "[{\"id\":1}]"}))]
           (-> (-> (pg/from (test-client {:transport t}) "users")
                   (pg/select "*")
                   (pg/execute))
               (.then (fn [resp]
                        (is (= 200 (:status resp)))
                        (is (= [{:id 1}] (:body resp)))
                        (is (= "public" (get-in @seen [:headers "accept-profile"])))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest execute-error-enrichment-test
  (async done
         (let [t (fake-transport
                  (fn [_]
                    {:status 406
                     :headers {}
                     :body "{\"code\":\"PGRST116\",\"message\":\"0 or >1 rows\",\"hint\":\"Use limit\"}"}))]
           (-> (-> (pg/from (test-client {:transport t}) "users")
                   (pg/select "*")
                   (pg/single)
                   (pg/execute))
               (.then (fn [resp]
                        (is (error/anomaly? resp))
                        (is (= :database-error (:supabase/code resp)))
                        (is (= "PGRST116" (:postgrest/code resp)))
                        (is (= "Use limit" (:postgrest/hint resp)))
                        (is (= :cognitect.anomalies/not-found
                               (:cognitect.anomalies/category resp)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest get-openapi-spec-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/openapi+json"}
                     :body "{\"openapi\":\"3.0.0\",\"paths\":{}}"}))]
           (-> (pg/get-openapi-spec (test-client {:transport t})
                                    {:schema "billing"})
               (.then (fn [resp]
                        (is (= "3.0.0" (get-in resp [:body :openapi])))
                        (is (= "application/openapi+json"
                               (get-in @seen [:headers "accept"])))
                        (is (= "billing" (get-in @seen [:headers "accept-profile"])))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest encode-test
  (testing "pg-array quotes special elements"
    (is (= "{a,b,c}" (enc/pg-array ["a" "b" "c"])))
    (is (= "{NULL}" (enc/pg-array [nil]))))
  (testing "->iso accepts js/Date"
    (is (= "2026-01-02T03:04:05.000Z"
           (enc/->iso (js/Date. "2026-01-02T03:04:05.000Z")))))
  (testing "pg-range with js/Date endpoints"
    (is (= "[2026-01-01T00:00:00.000Z,)"
           (enc/pg-range (js/Date. "2026-01-01T00:00:00.000Z") nil)))))
