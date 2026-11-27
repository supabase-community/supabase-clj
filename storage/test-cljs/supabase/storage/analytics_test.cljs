(ns supabase.storage.analytics-test
  (:require [cljs.test :refer [deftest is async]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.json :as json]
            [supabase.core.transport :as transport]
            [supabase.storage.analytics :as analytics]))

(def base-url "https://abc123.supabase.co")
(def api-key "test-api-key")
(def storage-url (str base-url "/storage/v1"))

(defn- fake-transport
  "Transport that passes each request to `handler`."
  [handler]
  (reify transport/Transport
    (execute [_ _]
      (throw (js/Error. "sync execute unavailable in tests")))
    (execute-async [_ request]
      (js/Promise.resolve (handler request)))))

(defn- test-client
  ([] (test-client {}))
  ([opts]
   (apply client/make-client base-url api-key (mapcat identity opts))))

(deftest create-bucket-request-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/json"}
                     :body "{\"created\":true}"}))]
           (-> (analytics/create-bucket (test-client {:transport t})
                                        "analytics-data")
               (.then (fn [response]
                        (is (= 200 (:status response)))
                        (is (= :post (:method @seen)))
                        (is (= (str storage-url "/iceberg/bucket") (:url @seen)))
                        (is (= {:name "analytics-data"}
                               (json/read-string (:body @seen))))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest list-buckets-request-test
  (async done
         (let [seen (atom nil)
               c (test-client {:transport
                               (fake-transport
                                (fn [request]
                                  (reset! seen request)
                                  {:status 200
                                   :headers {"content-type" "application/json"}
                                   :body "[]"}))})]
           (-> (analytics/list-buckets c
                                       {:limit 10
                                        :offset 5
                                        :sort-column :created-at
                                        :sort-order :desc
                                        :search "data"})
               (.then (fn [response]
                        (let [request @seen
                              expected-client (client/with-client-info
                                                c "supabase-clj-storage" "0.7.1")]
                          (is (= 200 (:status response)))
                          (is (= :get (:method request)))
                          (is (= (str storage-url "/iceberg/bucket") (:url request)))
                          (is (= {"limit" "10"
                                  "offset" "5"
                                  "sortColumn" "created_at"
                                  "sortOrder" "desc"
                                  "search" "data"}
                                 (:query-params request)))
                          (is (= (client/format-client-info (:client-info expected-client))
                                 (get-in request [:headers "x-client-info"])))
                          (done))))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest delete-bucket-request-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 204 :headers {} :body ""}))]
           (-> (analytics/delete-bucket (test-client {:transport t})
                                        "analytics-data")
               (.then (fn [response]
                        (is (= 204 (:status response)))
                        (is (= :delete (:method @seen)))
                        (is (= (str storage-url "/iceberg/bucket/analytics-data")
                               (:url @seen)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest validation-results-are-resolved-promises-test
  (async done
         (let [calls (atom 0)
               t (fake-transport
                  (fn [_]
                    (swap! calls inc)
                    (throw (js/Error. "transport should not be called"))))
               c (test-client {:transport t})
               results #js [(analytics/create-bucket {} "analytics-data")
                            (analytics/list-buckets {})
                            (analytics/delete-bucket {} "analytics-data")
                            (analytics/list-buckets c {:bogus true})]]
           (is (every? #(instance? js/Promise %)
                       (array-seq results)))
           (-> (js/Promise.all results)
               (.then (fn [resolved]
                        (is (every? error/anomaly? (array-seq resolved)))
                        (is (zero? @calls))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest catalog-info-remains-synchronous-test
  (let [info (analytics/catalog-info (test-client))
        invalid (analytics/catalog-info {})]
    (is (= {:url (str storage-url "/iceberg")
            :headers {"authorization" (str "Bearer " api-key)
                      "apikey" api-key}}
           info))
    (is (not (instance? js/Promise info)))
    (is (error/anomaly? invalid))
    (is (not (instance? js/Promise invalid)))))

(deftest storage-error-parser-test
  (async done
         (let [headers {"x-request-id" "request-123"}
               t (fake-transport
                  (fn [_]
                    {:status 404
                     :headers headers
                     :body "{\"message\":\"Bucket not found\"}"}))]
           (-> (analytics/delete-bucket (test-client {:transport t}) "missing")
               (.then (fn [response]
                        (is (error/anomaly? response))
                        (is (= "Bucket not found"
                               (:cognitect.anomalies/message response)))
                        (is (= :storage (:supabase/service response)))
                        (is (= headers (:http/headers response)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))
