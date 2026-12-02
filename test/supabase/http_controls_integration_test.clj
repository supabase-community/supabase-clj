(ns supabase.http-controls-integration-test
  (:require [clojure.test :refer [deftest is testing]]
            [supabase.auth :as auth]
            [supabase.core.client :as client]
            [supabase.core.json :as json]
            [supabase.core.transport :as http-transport]
            [supabase.functions :as fns]
            [supabase.postgrest :as pg]
            [supabase.realtime :as rt]
            [supabase.realtime.connection :as realtime-connection]
            [supabase.storage :as storage])
  (:import (java.util.concurrent CompletableFuture)))

(def ^:private base-url "https://abc123.supabase.co")
(def ^:private api-key "test-api-key")
(def ^:private retry-options
  {:max-attempts 2
   :initial-delay-ms 0
   :max-delay-ms 0
   :multiplier 1})

(defn- response
  ([status body]
   (response status body {}))
  ([status body headers]
   {:status status
    :body body
    :headers (merge {"content-type" "application/json"} headers)}))

(defn- retry-response []
  (response 503 "{\"message\":\"retry\"}" {"retry-after" "0"}))

(defn- scripted-transport
  "Returns a fake Transport that records every request and replays responses."
  [responses]
  (let [requests (atom [])
        responses (vec responses)
        respond (fn [request]
                  (let [attempt (count (swap! requests conj request))]
                    (nth responses (min (dec attempt) (dec (count responses))))))]
    [requests
     (reify http-transport/Transport
       (execute [_ request]
         (respond request))
       (execute-async [_ request]
         (CompletableFuture/completedFuture (respond request))))]))

(defn- assert-request-identity [request module]
  (let [headers (:headers request)
        client-info (get headers "x-client-info")]
    (is (= "Bearer test-api-key" (get headers "authorization")))
    (is (= "test-api-key" (get headers "apikey")))
    (is (string? client-info))
    (is (re-find (re-pattern (str module "/[^; ]+")) client-info))))

(defn- assert-events [events service event-types]
  (is (= event-types (mapv :event events)))
  (is (every? #(= service (:service %)) events)))

(defn- assert-retried-events [events service]
  (assert-events events service
                 [:request-start :request-retry :request-start :request-end]))

(defn- recording-websocket []
  (let [sent (atom [])
        factory-calls (atom 0)
        transport (reify realtime-connection/Transport
                    (send-text [_ text]
                      (swap! sent conj text)
                      true)
                    (close! [_ _ _] :closed))]
    {:sent sent
     :factory-calls factory-calls
     :factory (fn [_url _headers _handlers]
                (swap! factory-calls inc)
                transport)}))

(deftest auth-http-controls-through-public-entry-point
  (testing "client-level transport, retries, telemetry, service, and client-info"
    (let [events (atom [])
          [requests transport] (scripted-transport
                                [(retry-response)
                                 (response 200 "{}")])
          c (client/make-client base-url api-key
                                :transport transport
                                :retries retry-options
                                :on-event #(swap! events conj %))
          result (auth/get-server-health c)
          request (first @requests)]
      (is (= 200 (:status result)))
      (is (= {} (:body result)))
      (is (= 2 (count @requests)))
      (is (every? #(= :get (:method %)) @requests))
      (is (every? #(= (str base-url "/auth/v1/health") (:url %)) @requests))
      (is (every? #(nil? (:body %)) @requests))
      (assert-request-identity request "supabase-clj-auth")
      (assert-retried-events @events :auth))))

(deftest storage-http-controls-through-public-entry-point
  (testing "client-level transport, retries, telemetry, service, and client-info"
    (let [events (atom [])
          [requests transport] (scripted-transport
                                [(retry-response)
                                 (response 200 "[]")])
          c (client/make-client base-url api-key
                                :transport transport
                                :retries retry-options
                                :on-event #(swap! events conj %))
          result (storage/list-buckets c)
          request (first @requests)]
      (is (= 200 (:status result)))
      (is (= [] (:body result)))
      (is (= 2 (count @requests)))
      (is (every? #(= :get (:method %)) @requests))
      (is (every? #(= (str base-url "/storage/v1/bucket") (:url %)) @requests))
      (is (every? #(nil? (:body %)) @requests))
      (assert-request-identity request "supabase-clj-storage")
      (assert-retried-events @events :storage))))

(deftest postgrest-http-controls-through-public-entry-point
  (testing "request transport overrides client transport and retries false disables GET retry"
    (let [events (atom [])
          [client-requests client-transport] (scripted-transport [(response 200 "[]")])
          [request-requests request-transport] (scripted-transport [(retry-response)])
          c (client/make-client base-url api-key :transport client-transport)
          result (-> (pg/from c "users"
                              {:transport request-transport
                               :retries false
                               :on-event #(swap! events conj %)})
                     (pg/select "*" {:returning true})
                     pg/execute)
          request (first @request-requests)]
      (is (= 503 (:http/status result)))
      (is (empty? @client-requests))
      (is (= 1 (count @request-requests)))
      (is (= :get (:method request)))
      (is (= (str base-url "/rest/v1/users") (:url request)))
      (is (nil? (:body request)))
      (is (= "*" (get-in request [:query-params "select"])))
      (is (= "public" (get-in request [:headers "accept-profile"])))
      (assert-request-identity request "supabase-clj-postgrest")
      (assert-events @events :postgrest [:request-start :request-end])))

  (testing "request retry options retry a transient GET response"
    (let [events (atom [])
          [requests transport] (scripted-transport
                                [(retry-response)
                                 (response 200 "[{\"id\":1}]")])
          c (client/make-client base-url api-key)
          result (-> (pg/from c "users"
                              {:transport transport
                               :retries retry-options
                               :on-event #(swap! events conj %)})
                     (pg/select "*" {:returning true})
                     pg/execute)
          request (first @requests)]
      (is (= 200 (:status result)))
      (is (= [{:id 1}] (:body result)))
      (is (= 2 (count @requests)))
      (is (every? #(= :get (:method %)) @requests))
      (is (every? #(= (str base-url "/rest/v1/users") (:url %)) @requests))
      (is (every? #(nil? (:body %)) @requests))
      (assert-request-identity request "supabase-clj-postgrest")
      (assert-retried-events @events :postgrest))))

(deftest functions-http-controls-through-public-entry-point
  (testing "request-level transport, retries, telemetry, service, and client-info"
    (let [events (atom [])
          [client-requests client-transport] (scripted-transport [(response 200 "{}")])
          [request-requests request-transport] (scripted-transport
                                                [(retry-response)
                                                 (response 200 "{}")])
          c (client/make-client base-url api-key :transport client-transport)
          result (fns/invoke c "hello"
                             {:body {}
                              :transport request-transport
                              :retries retry-options
                              :on-event #(swap! events conj %)})
          request (first @request-requests)]
      (is (= 200 (:status result)))
      (is (= {} (:body result)))
      (is (empty? @client-requests))
      (is (= 2 (count @request-requests)))
      (is (every? #(= :post (:method %)) @request-requests))
      (is (every? #(= (str base-url "/functions/v1/hello") (:url %)) @request-requests))
      (is (every? #(= {} (json/read-string (:body %))) @request-requests))
      (is (every? #(= "application/json" (get-in % [:headers "content-type"]))
                  @request-requests))
      (assert-request-identity request "supabase-clj-functions")
      (assert-retried-events @events :functions))))

(deftest realtime-http-fallback-controls-through-public-entry-point
  (testing "fallback options enable HTTP, select the request transport, retry, and emit telemetry"
    (let [events (atom [])
          [client-requests client-transport] (scripted-transport [(response 200 "{}")])
          [fallback-requests fallback-transport] (scripted-transport
                                                  [(retry-response)
                                                   (response 200 "{}")])
          c (client/make-client base-url api-key :transport client-transport)
          websocket (recording-websocket)
          conn (rt/connect c {:transport-factory (:factory websocket)
                              :heartbeat-ms 60000
                              :http-fallback-opts
                              {:transport fallback-transport
                               :retries retry-options
                               :on-event #(swap! events conj %)}})]
      (try
        (let [ch (rt/channel conn "room")
              result (rt/broadcast ch "ping" {:n 1})
              request (first @fallback-requests)]
          (is (= ch result))
          (is (= 1 @(:factory-calls websocket)))
          (is (empty? @client-requests))
          (is (= 2 (count @fallback-requests)))
          (is (every? #(= :post (:method %)) @fallback-requests))
          (is (every? #(= (str base-url "/realtime/v1/api/broadcast") (:url %))
                      @fallback-requests))
          (is (every? #(= {:messages [{:topic "realtime:room"
                                       :event "ping"
                                       :payload {:n 1}}]}
                          (json/read-string (:body %)))
                      @fallback-requests))
          (assert-request-identity request "supabase-clj-realtime")
          (assert-retried-events @events :realtime)
          (is (empty? @(:sent websocket)) "HTTP fallback must not send a WebSocket frame"))
        (finally
          (rt/disconnect conn)))))

  (testing "legacy :http-fallback? true still sends while the socket is connecting"
    (let [[requests transport] (scripted-transport [(response 200 "{}")])
          c (client/make-client base-url api-key :transport transport)
          websocket (recording-websocket)
          conn (rt/connect c {:transport-factory (:factory websocket)
                              :heartbeat-ms 60000
                              :http-fallback? true})]
      (try
        (let [ch (rt/channel conn "room")
              result (rt/broadcast ch "ping" {:n 1})
              request (first @requests)]
          (is (= ch result))
          (is (= 1 (count @requests)))
          (is (= :post (:method request)))
          (is (= (str base-url "/realtime/v1/api/broadcast") (:url request)))
          (assert-request-identity request "supabase-clj-realtime")
          (is (empty? @(:sent websocket)) "HTTP fallback must not send a WebSocket frame"))
        (finally
          (rt/disconnect conn))))))
