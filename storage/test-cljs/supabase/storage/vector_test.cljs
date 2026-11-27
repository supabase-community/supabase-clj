(ns supabase.storage.vector-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as str]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.json :as json]
            [supabase.core.transport :as transport]
            [supabase.storage.vector :as vector]))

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
  [t]
  (client/make-client "https://abc.supabase.co" "key" :transport t))

(defn- response
  [status headers body]
  {:status status
   :headers headers
   :body (json/write-string body)})

(defn- request-body [request]
  (json/read-string (:body request)))

(deftest from-and-index-are-pure-constructors-test
  (let [c (test-client (fake-transport (fn [_] (response 200 {} {}))))
        unscoped (vector/from c)
        bucket (vector/from c "embeddings")
        scoped (vector/index bucket "docs")
        invalid-from (vector/from nil)
        invalid-index (vector/index {} "docs")]
    (is (= {:client c} unscoped))
    (is (= {:client c :vector-bucket-name "embeddings"} bucket))
    (is (= {:client c
            :vector-bucket-name "embeddings"
            :vector-index-name "docs"}
           scoped))
    (is (not (instance? js/Promise unscoped)))
    (is (not (instance? js/Promise scoped)))
    (is (error/anomaly? invalid-from))
    (is (error/anomaly? invalid-index))
    (is (not (instance? js/Promise invalid-from)))
    (is (not (instance? js/Promise invalid-index)))))

(deftest vector-operations-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (response 200 {"content-type" "application/json"}
                              {:ok true})))
               c (test-client t)
               unscoped (vector/from c)
               bucket (vector/from c "embeddings")
               index (vector/index bucket "docs")
               vectors [{:key "doc-1"
                         :data {:float32 [0.1 0.2 0.3]}
                         :metadata {:source "test"}}]
               calls [["CreateVectorBucket" (vector/create-bucket unscoped "embeddings")]
                      ["GetVectorBucket" (vector/get-bucket unscoped "embeddings")]
                      ["ListVectorBuckets" (vector/list-buckets unscoped)]
                      ["ListVectorBucketsWithOptions"
                       (vector/list-buckets unscoped
                                            {:prefix "embed"
                                             :max-results 12
                                             :next-token "bucket-cursor"})]
                      ["DeleteVectorBucket" (vector/delete-bucket unscoped "embeddings")]
                      ["CreateIndex"
                       (vector/create-index
                        bucket
                        {:index-name "docs"
                         :data-type :float32
                         :dimension 3
                         :distance-metric :cosine
                         :metadata-configuration
                         {:non-filterable-metadata-keys ["private"]}})]
                      ["GetIndex" (vector/get-index bucket "docs")]
                      ["ListIndexes" (vector/list-indexes bucket)]
                      ["ListIndexesWithOptions"
                       (vector/list-indexes bucket
                                            {:prefix "doc"
                                             :max-results 7
                                             :next-token "index-cursor"})]
                      ["DeleteIndex" (vector/delete-index bucket "docs")]
                      ["PutVectors" (vector/put-vectors index vectors)]
                      ["GetVectors"
                       (vector/get-vectors index
                                           {:keys ["doc-1"]
                                            :return-data false
                                            :return-metadata true})]
                      ["ListVectors"
                       (vector/list-vectors index
                                            {:max-results 9
                                             :next-token "vector-cursor"
                                             :return-data false
                                             :return-metadata true
                                             :segment-count 3
                                             :segment-index 1})]
                      ["QueryVectors"
                       (vector/query-vectors
                        index
                        {:query-vector {:float32 [0.1 0.2 0.3]}
                         :top-k 5
                         :filter {:source "test"}
                         :return-distance false
                         :return-metadata true})]
                      ["DeleteVectors" (vector/delete-vectors index ["doc-1"])]]
               expected-ops ["CreateVectorBucket"
                             "GetVectorBucket"
                             "ListVectorBuckets"
                             "ListVectorBuckets"
                             "DeleteVectorBucket"
                             "CreateIndex"
                             "GetIndex"
                             "ListIndexes"
                             "ListIndexes"
                             "DeleteIndex"
                             "PutVectors"
                             "GetVectors"
                             "ListVectors"
                             "QueryVectors"
                             "DeleteVectors"]]
           (is (every? (fn [[_ result]] (instance? js/Promise result)) calls))
           (-> (js/Promise.all (clj->js (mapv second calls)))
               (.then
                (fn [responses]
                  (let [responses (mapv #(aget responses %) (range (.-length responses)))
                        requests @requests
                        request-at (fn [index] (nth requests index))
                        body-at (fn [index] (request-body (request-at index)))]
                    (is (= (count calls) (count responses)))
                    (is (= (count calls) (count requests)))
                    (is (= (mapv #(str "https://abc.supabase.co/storage/v1/vector/" %)
                                 expected-ops)
                           (mapv :url requests)))
                    (is (every? #(= :post (:method %)) requests))
                    (is (every? #(str/includes? (get-in % [:headers "x-client-info"])
                                                "supabase-clj-storage/0.7.1")
                                requests))
                    (is (= {:vectorBucketName "embeddings"} (body-at 0)))
                    (is (= {:vectorBucketName "embeddings"} (body-at 1)))
                    (is (= {:maxResults 100} (body-at 2)))
                    (is (= {:maxResults 12
                            :prefix "embed"
                            :nextToken "bucket-cursor"}
                           (body-at 3)))
                    (is (= {:vectorBucketName "embeddings"} (body-at 4)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :dataType "float32"
                            :dimension 3
                            :distanceMetric "cosine"
                            :metadataConfiguration
                            {:nonFilterableMetadataKeys ["private"]}}
                           (body-at 5)))
                    (is (= {:vectorBucketName "embeddings" :indexName "docs"}
                           (body-at 6)))
                    (is (= {:vectorBucketName "embeddings" :maxResults 100}
                           (body-at 7)))
                    (is (= {:vectorBucketName "embeddings"
                            :maxResults 7
                            :prefix "doc"
                            :nextToken "index-cursor"}
                           (body-at 8)))
                    (is (= {:vectorBucketName "embeddings" :indexName "docs"}
                           (body-at 9)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :vectors vectors}
                           (body-at 10)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :keys ["doc-1"]
                            :returnData false
                            :returnMetadata true}
                           (body-at 11)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :maxResults 9
                            :nextToken "vector-cursor"
                            :returnData false
                            :returnMetadata true
                            :segmentCount 3
                            :segmentIndex 1}
                           (body-at 12)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :queryVector {:float32 [0.1 0.2 0.3]}
                            :topK 5
                            :filter {:source "test"}
                            :returnDistance false
                            :returnMetadata true}
                           (body-at 13)))
                    (is (= {:vectorBucketName "embeddings"
                            :indexName "docs"
                            :keys ["doc-1"]}
                           (body-at 14)))
                    (is (every? #(= {:ok true} (:body %)) responses))
                    (done))))
               (.catch (fn [e]
                         (is false (str e))
                         (done)))))))

(deftest validation-and-scope-failures-resolve-as-anomalies-test
  (async done
         (let [calls (atom 0)
               t (fake-transport
                  (fn [_]
                    (swap! calls inc)
                    (response 200 {} {})))
               c (test-client t)
               unscoped (vector/from c)
               bucket (vector/from c "embeddings")
               index (vector/index bucket "docs")
               valid-vectors [{:key "doc-1" :data {:float32 [0.1]}}]
               results [(vector/create-bucket {} "embeddings")
                        (vector/create-index unscoped
                                             {:index-name "docs"
                                              :data-type :float32
                                              :dimension 1
                                              :distance-metric :cosine})
                        (vector/get-index unscoped "docs")
                        (vector/list-indexes unscoped)
                        (vector/delete-index unscoped "docs")
                        (vector/put-vectors bucket valid-vectors)
                        (vector/get-vectors bucket {:keys ["doc-1"]})
                        (vector/list-vectors bucket)
                        (vector/query-vectors bucket {:query-vector {:float32 [0.1]}})
                        (vector/delete-vectors bucket ["doc-1"])
                        (vector/list-buckets unscoped {:unknown true})
                        (vector/create-index bucket {})
                        (vector/put-vectors index [])
                        (vector/delete-vectors index [])
                        (vector/get-vectors index {:keys []})
                        (vector/list-vectors index
                                             {:segment-count 2 :segment-index 2})
                        (vector/query-vectors index {})]]
           (is (every? #(instance? js/Promise %) results))
           (-> (js/Promise.all (clj->js results))
               (.then
                (fn [responses]
                  (let [responses (mapv #(aget responses %) (range (.-length responses)))]
                    (is (every? error/anomaly? responses))
                    (is (every? #(= :storage (:supabase/service %)) responses))
                    (is (= 0 @calls))
                    (done))))
               (.catch (fn [e]
                         (is false (str e))
                         (done)))))))

(deftest storage-error-parser-is-preserved-test
  (async done
         (let [headers {"x-request-id" "request-404"}
               t (fake-transport
                  (fn [_]
                    (response 404 headers {:message "Index not found"})))
               c (test-client t)
               result (vector/get-index (vector/from c "embeddings") "missing")]
           (is (instance? js/Promise result))
           (-> result
               (.then (fn [anomaly]
                        (is (error/anomaly? anomaly))
                        (is (= :storage (:supabase/service anomaly)))
                        (is (= "Index not found"
                               (:cognitect.anomalies/message anomaly)))
                        (is (= headers (:http/headers anomaly)))
                        (done)))
               (.catch (fn [e]
                         (is false (str e))
                         (done)))))))
