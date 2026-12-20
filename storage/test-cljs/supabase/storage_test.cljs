(ns supabase.storage-test
  (:require [cljs.test :refer [deftest is async]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.json :as json]
            [supabase.core.transport :as transport]
            [supabase.storage :as storage]))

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

(defn- json-response
  ([body] (json-response 200 body))
  ([status body]
   {:status status
    :headers {"content-type" "application/json"
              "x-request-id" "storage-test"}
    :body body}))

(defn- request-body [request]
  (json/read-string (:body request)))

(defn- all-promises [promises]
  (is (every? #(instance? js/Promise %) promises))
  (.all js/Promise (clj->js promises)))

(defn- assert-async
  "Runs assertions against a promise result and always completes the cljs
  test, including when the promise rejects or an assertion throws."
  [done result assertions]
  (-> (js/Promise.resolve result)
      (.then (fn [value]
               (try
                 (assertions value)
                 (catch :default e
                   (is false (str "assertion callback threw: " e))))
               (done)))
      (.catch (fn [e]
                (is false (str "promise rejected: " e))
                (done)))))

(defn- object-url-boundary-anomaly?
  [result]
  (and (error/anomaly? result)
       (= :cognitect.anomalies/incorrect
          (:cognitect.anomalies/category result))
       (= "Object path escapes the intended bucket endpoint"
          (:cognitect.anomalies/message result))
       (= :storage (:supabase/service result))))

(deftest bucket-request-shapes-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               c (test-client {:transport t})
               results [(storage/list-buckets
                         c {:limit 20
                            :offset 5
                            :search "avatar"
                            :sort-by {:column :updated-at :order :desc}})
                        (storage/get-bucket c "avatars")
                        (storage/create-bucket
                         c "photos"
                         {:public true
                          :file-size-limit 1024
                          :allowed-mime-types ["image/*"]
                          :type :standard
                          :versioning-status :enabled})
                        (storage/update-bucket
                         c "photos"
                         {:public false
                          :file-size-limit 2048
                          :allowed-mime-types ["image/png"]
                          :versioning-status :suspended})
                        (storage/empty-bucket c "photos")
                        (storage/delete-bucket c "photos")]]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (is (= 6 (.-length responses)))
              (is (= [200 200 200 200 200 200]
                     (mapv :status (array-seq responses))))
              (let [[list get create update empty delete] @requests]
                (is (= :get (:method list)))
                (is (= "https://abc.supabase.co/storage/v1/bucket"
                       (:url list)))
                (is (= {"limit" "20"
                        "offset" "5"
                        "search" "avatar"
                        "sortColumn" "updated_at"
                        "sortOrder" "desc"}
                       (:query-params list)))
                (is (= :get (:method get)))
                (is (= "https://abc.supabase.co/storage/v1/bucket/avatars"
                       (:url get)))
                (is (= :post (:method create)))
                (is (= "https://abc.supabase.co/storage/v1/bucket"
                       (:url create)))
                (is (= {:id "photos"
                        :name "photos"
                        :public true
                        :file_size_limit 1024
                        :allowed_mime_types ["image/*"]
                        :type "STANDARD"
                        :versioning_status "ENABLED"}
                       (request-body create)))
                (is (= :put (:method update)))
                (is (= "https://abc.supabase.co/storage/v1/bucket/photos"
                       (:url update)))
                (is (= {:public false
                        :file_size_limit 2048
                        :allowed_mime_types ["image/png"]
                        :versioning_status "SUSPENDED"}
                       (request-body update)))
                (is (= :post (:method empty)))
                (is (= "https://abc.supabase.co/storage/v1/bucket/photos/empty"
                       (:url empty)))
                (is (= :delete (:method delete)))
                (is (= "https://abc.supabase.co/storage/v1/bucket/photos"
                       (:url delete)))))))))

(deftest file-request-shapes-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               s (storage/from (test-client {:transport t}) "avatars")
               results [(storage/list-files
                         s "docs"
                         {:limit 10
                          :offset 2
                          :search "guide"
                          :sort-by {:column "created-at" :order "asc"}
                          :noncurrent-versions :include
                          :delete-markers :only
                          :exact-match true})
                        (storage/remove s ["old/a.png"
                                           {:path "old/b.png"
                                            :version-id "version-2"}])
                        (storage/move
                         s {:from "old/a.png"
                            :to "new/a.png"
                            :destination-bucket "archive"
                            :source-version-id "version-1"})
                        (storage/copy
                         s {:from "new/a.png"
                            :to "backup/a.png"})
                        (storage/info s "new/a.png" {:version-id "version/3"})]]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (is (= 5 (.-length responses)))
              (let [[list remove move copy info] @requests]
                (is (= :post (:method list)))
                (is (= "https://abc.supabase.co/storage/v1/object/list/avatars"
                       (:url list)))
                (is (= {:limit 10
                        :offset 2
                        :search "guide"
                        :sortBy {:column "created-at" :order "asc"}
                        :noncurrentVersions "include"
                        :deleteMarkers "only"
                        :exactMatch true
                        :prefix "docs"}
                       (request-body list)))
                (is (= :delete (:method remove)))
                (is (= "https://abc.supabase.co/storage/v1/object/avatars"
                       (:url remove)))
                (is (= {:prefixes ["old/a.png"
                                   {:path "old/b.png"
                                    :versionId "version-2"}]}
                       (request-body remove)))
                (is (= :post (:method move)))
                (is (= "https://abc.supabase.co/storage/v1/object/move"
                       (:url move)))
                (is (= {:bucketId "avatars"
                        :sourceKey "old/a.png"
                        :destinationKey "new/a.png"
                        :destinationBucket "archive"
                        :sourceVersionId "version-1"}
                       (request-body move)))
                (is (= :post (:method copy)))
                (is (= "https://abc.supabase.co/storage/v1/object/copy"
                       (:url copy)))
                (is (= {:bucketId "avatars"
                        :sourceKey "new/a.png"
                        :destinationKey "backup/a.png"}
                       (request-body copy)))
                (is (= :get (:method info)))
                (is (= "https://abc.supabase.co/storage/v1/object/info/authenticated/avatars/new/a.png?versionId=version%2F3"
                       (:url info)))))))))

(deftest upload-request-shapes-and-metadata-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               s (storage/from (test-client {:transport t}) "avatars")
               bytes (js/Uint8Array. #js [1 2 255])
               results [(storage/upload
                         s "folder/string.txt" "hello"
                         {:content-type "text/plain"
                          :cache-control "42"
                          :upsert true
                          :content-encoding "gzip"
                          :metadata {"label" "café ☕"
                                     "source" "browser"}
                          :headers {"x-custom" "custom"}})
                        (storage/upload s "folder/bytes.bin" bytes)
                        (storage/update s "folder/current.txt" "replacement")
                        (storage/upload-to-signed-url
                         s "signed/path.txt" "token-1" bytes
                         {:content-type "application/octet-stream"})]]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (is (= 4 (.-length responses)))
              (let [[string-upload bytes-upload update signed-upload] @requests
                    encoded-metadata (get-in string-upload [:headers "x-metadata"])
                    decoded-metadata (.toString
                                      (.from (.-Buffer js/globalThis)
                                             encoded-metadata "base64")
                                      "utf8")]
                (is (= :post (:method string-upload)))
                (is (= "https://abc.supabase.co/storage/v1/object/avatars/folder/string.txt"
                       (:url string-upload)))
                (is (= "hello" (:body string-upload)))
                (is (= "text/plain" (get-in string-upload [:headers "content-type"])))
                (is (= "max-age=42" (get-in string-upload [:headers "cache-control"])))
                (is (= "true" (get-in string-upload [:headers "x-upsert"])))
                (is (= "gzip" (get-in string-upload [:headers "content-encoding"])))
                (is (= "custom" (get-in string-upload [:headers "x-custom"])))
                (is (= {:label "café ☕"
                        :source "browser"}
                       (json/read-string decoded-metadata)))
                (is (= :post (:method bytes-upload)))
                (is (identical? bytes (:body bytes-upload)))
                (is (= "text/plain;charset=UTF-8"
                       (get-in bytes-upload [:headers "content-type"])))
                (is (= "max-age=3600"
                       (get-in bytes-upload [:headers "cache-control"])))
                (is (= "false" (get-in bytes-upload [:headers "x-upsert"])))
                (is (= :put (:method update)))
                (is (= "replacement" (:body update)))
                (is (= :put (:method signed-upload)))
                (is (= "https://abc.supabase.co/storage/v1/object/upload/sign/avatars/signed/path.txt"
                       (:url signed-upload)))
                (is (= {"token" "token-1"} (:query-params signed-upload)))
                (is (= "application/octet-stream"
                       (get-in signed-upload [:headers "content-type"])))
                (is (identical? bytes (:body signed-upload)))))))))

(deftest download-and-public-url-test
  (async done
         (let [requests (atom [])
               bytes (js/Uint8Array. #js [0 127 255])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    {:status 200
                     :headers {"content-type" "application/octet-stream"}
                     :body bytes}))
               s (storage/from (test-client {:transport t}) "avatars")
               public-url (storage/get-public-url
                           s "folder/photo.png" {:download "photo.png"})
               download (storage/download
                         s "folder/photo.png"
                         {:response-as :byte-array
                          :range [2 5]
                          :transform {:width 120
                                      :height 80
                                      :resize :contain
                                      :quality 90
                                      :format "webp"}
                          :cache-nonce "fresh token"
                          :version-id "version/1"
                          :headers {"x-extra" "yes"}})]
           (is (= "https://abc.supabase.co/storage/v1/object/public/avatars/folder/photo.png?download=photo.png"
                  public-url))
           (is (not (instance? js/Promise public-url)))
           (is (instance? js/Promise download))
           (assert-async
            done download
            (fn [response]
              (is (= 200 (:status response)))
              (is (identical? bytes (:body response)))
              (let [request (first @requests)]
                (is (= :get (:method request)))
                (is (= :byte-array (:as request)))
                (is (= "https://abc.supabase.co/storage/v1/render/image/authenticated/avatars/folder/photo.png?width=120&height=80&resize=contain&quality=90&format=webp&cacheNonce=fresh+token&versionId=version%2F1"
                       (:url request)))
                (is (= "bytes=2-5" (get-in request [:headers "range"])))
                (is (= "yes" (get-in request [:headers "x-extra"])))))))))

(deftest exists-and-storage-error-test
  (async done
         (let [ok-transport (fake-transport
                             (fn [_] {:status 200 :headers {} :body ""}))
               not-found-transport (fake-transport
                                    (fn [_]
                                      (json-response
                                       404
                                       "{\"message\":\"Bucket not found\"}")))
               true-result (storage/exists?
                            (storage/from (test-client
                                           {:transport ok-transport})
                                          "avatars")
                            "present.txt")
               false-result (storage/exists?
                             (storage/from (test-client
                                            {:transport not-found-transport})
                                           "avatars")
                             "missing.txt")
               invalid-result (storage/exists? nil "missing.txt")
               error-result (storage/get-bucket
                             (test-client {:transport not-found-transport})
                             "missing")]
           (assert-async
            done (all-promises [true-result false-result invalid-result
                                error-result])
            (fn [responses]
              (let [error-response (aget responses 3)]
                (is (true? (aget responses 0)))
                (is (false? (aget responses 1)))
                (is (false? (aget responses 2)))
                (is (error/anomaly? error-response))
                (is (= "Bucket not found"
                       (:cognitect.anomalies/message error-response)))
                (is (= :storage (:supabase/service error-response)))
                (is (= {"content-type" "application/json"
                        "x-request-id" "storage-test"}
                       (:http/headers error-response)))))))))

(deftest signed-url-response-transformations-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (cond
                      (= "/object/sign/avatars/folder/photo.png"
                         (subs (:url request)
                               (count "https://abc.supabase.co/storage/v1")))
                      (json-response
                       "{\"signedURL\":\"/object/sign/avatars/folder/photo.png?token=one\"}")

                      (= "/object/sign/avatars"
                         (subs (:url request)
                               (count "https://abc.supabase.co/storage/v1")))
                      (json-response
                       "[{\"path\":\"a.png\",\"signedURL\":\"/object/sign/a?token=two\"}]")

                      :else
                      (json-response
                       "{\"url\":\"/object/upload/sign/avatars/new/file.txt?token=upload-token\"}"))))
               s (storage/from (test-client {:transport t}) "avatars")
               error-storage (storage/from
                              (test-client
                               {:transport
                                (fake-transport
                                 (fn [_]
                                   (json-response 404
                                                  "{\"message\":\"Not found\"}")))})
                              "avatars")
               results [(storage/create-signed-url
                         s "folder/photo.png"
                         {:expires-in 60
                          :download "saved.png"
                          :transform {:width 64 :format "webp"}
                          :version-id "version-2"})
                        (storage/create-signed-urls
                         s ["a.png" "folder/b.png"]
                         {:expires-in 120 :download true})
                        (storage/create-signed-upload-url
                         s "new/file.txt" {:upsert true})
                        (storage/create-signed-url
                         error-storage "missing.txt" {:expires-in 60})]]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (let [[single multiple upload] (array-seq responses)
                    [single-request multiple-request upload-request] @requests]
                (is (= "https://abc.supabase.co/storage/v1/object/sign/avatars/folder/photo.png?token=one&download=saved.png"
                       (get-in single [:body :signedURL])))
                (is (= :post (:method single-request)))
                (is (= "https://abc.supabase.co/storage/v1/object/sign/avatars/folder/photo.png"
                       (:url single-request)))
                (is (= {:expiresIn 60
                        :transform {:width 64
                                    :resize "cover"
                                    :quality 80
                                    :format "webp"}
                        :versionId "version-2"}
                       (request-body single-request)))
                (is (= {:expiresIn 120
                        :paths ["a.png" "folder/b.png"]}
                       (request-body multiple-request)))
                (is (= ["https://abc.supabase.co/storage/v1/object/sign/a?token=two&download="]
                       (mapv :signedURL (:body multiple))))
                (is (= {:signed-url "https://abc.supabase.co/storage/v1/object/upload/sign/avatars/new/file.txt?token=upload-token"
                        :token "upload-token"
                        :path "new/file.txt"}
                       (:body upload)))
                (is (= :post (:method upload-request)))
                (is (= "https://abc.supabase.co/storage/v1/object/upload/sign/avatars/new/file.txt"
                       (:url upload-request)))
                (is (= "true" (get-in upload-request [:headers "x-upsert"])))
                (is (error/anomaly? (aget responses 3)))))))))

(deftest validation-anomalies-resolve-as-promises-test
  (async done
         (let [calls (atom 0)
               t (fake-transport
                  (fn [_]
                    (swap! calls inc)
                    (json-response "{}")))
               c (test-client {:transport t})
               s (storage/from c "avatars")
               results [(storage/list-buckets c {:unknown true})
                        (storage/upload s "file.txt" 123)
                        (storage/create-signed-url s "file.txt" {})
                        (storage/list-files nil)]]
           (is (every? #(instance? js/Promise %) results))
           (assert-async
            done (all-promises results)
            (fn [responses]
              (doseq [response (array-seq responses)]
                (is (error/anomaly? response))
                (is (= :storage (:supabase/service response))))
              (is (zero? @calls)))))))

(def ^:private out-of-bucket-paths
  ["../other/file"
   "../uploads-other/file"
   "../../../../rest/v1/rpc/example"
   "%2e%2e/%2e%2e/%2e%2e/%2e%2e/rest/v1/rpc/example"
   "%2E%2e/other/file"
   ".%2e/other/file"
   "%2e./other/file"
   "..\\other\\file"
   ".\t./other/file"
   ".\n./other/file"
   ".\r./other/file"
   "folder/../../other/file"
   ".."
   "../uploads"])

(def ^:private out-of-route-buckets
  [".."
   "%2e%2e"
   ".%2e"
   "%2e."
   "../../../rest/v1/rpc"
   "../object-other/uploads"])

(defn- object-url-invocations
  [s]
  [["upload" (fn [path] (storage/upload s path "body"))]
   ["update" (fn [path] (storage/update s path "body"))]
   ["signed upload"
    (fn [path] (storage/upload-to-signed-url s path "token" "body"))]
   ["sign upload" (fn [path] (storage/create-signed-upload-url s path))]
   ["sign download"
    (fn [path] (storage/create-signed-url s path {:expires-in 60}))]
   ["download" (fn [path] (storage/download s path))]
   ["transformed download"
    (fn [path] (storage/download s path {:transform {:width 100}}))]
   ["info" (fn [path] (storage/info s path))]
   ["exists" (fn [path] (storage/exists? s path))]])

(def ^:private nested-object-inputs
  [["uploads/images" "photo.jpg"
    "/object/uploads/images/photo.jpg"]
   ["uploads/./images" "../photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads/images/.." "photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads/images" "../photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads/images/deep" "../../photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads//images" "../photo.jpg"
    "/object/uploads//photo.jpg"]
   ["uploads/../avatars" "photo.jpg"
    "/object/avatars/photo.jpg"]
   ["uploads/%2e%2e/avatars" "photo.jpg"
    "/object/avatars/photo.jpg"]
   ["uploads\\images" "photo.jpg"
    "/object/uploads/images/photo.jpg"]
   ["" "uploads/photo.jpg"
    "/object//uploads/photo.jpg"]
   ["." "uploads/photo.jpg"
    "/object/uploads/photo.jpg"]
   ["%2e" "uploads/photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads/.." "uploads/photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads/?query=1" "photo.jpg"
    "/object/uploads/?query=1/photo.jpg"]
   ["uploads/#fragment" "photo.jpg"
    "/object/uploads/#fragment/photo.jpg"]
   ["uploads" "folder/photo.jpg"
    "/object/uploads/folder/photo.jpg"]
   ["my%20bucket" "folder/photo.jpg"
    "/object/my%20bucket/folder/photo.jpg"]
   ["my%2Fbucket" "folder/a%2Fb.jpg"
    "/object/my%2Fbucket/folder/a%2Fb.jpg"]
   ["my%2fbucket" "folder/a%2fb.jpg"
    "/object/my%2fbucket/folder/a%2fb.jpg"]
   ["my%5Cbucket" "folder/a%5Cb.jpg"
    "/object/my%5Cbucket/folder/a%5Cb.jpg"]
   ["my%5cbucket" "folder/a%5cb.jpg"
    "/object/my%5cbucket/folder/a%5cb.jpg"]
   ["uploads%2Fimages" "photo.jpg"
    "/object/uploads%2Fimages/photo.jpg"]
   ["uploads%5Cimages" "photo.jpg"
    "/object/uploads%5Cimages/photo.jpg"]
   ["my%2520bucket" "folder/photo.jpg"
    "/object/my%2520bucket/folder/photo.jpg"]
   ["日本語" "folder/photo.jpg"
    "/object/%E6%97%A5%E6%9C%AC%E8%AA%9E/folder/photo.jpg"]
   [".hidden" "folder/photo.jpg"
    "/object/.hidden/folder/photo.jpg"]
   ["a..b" "folder/photo.jpg"
    "/object/a..b/folder/photo.jpg"]
   ["my bucket" "space name/日本語.jpg"
    "/object/my%20bucket/space%20name/%E6%97%A5%E6%9C%AC%E8%AA%9E.jpg"]
   ["uploads" "folder/../photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads" "folder/%2e%2e/photo.jpg"
    "/object/uploads/photo.jpg"]
   ["uploads" "/folder//photo.jpg"
    "/object/uploads/folder/photo.jpg"]
   ["uploads" "folder/a%20b.jpg"
    "/object/uploads/folder/a%20b.jpg"]
   ["uploads" "folder/file "
    "/object/uploads/folder/file"]
   ["uploads" "folder/a%252Fb.jpg"
    "/object/uploads/folder/a%252Fb.jpg"]
   ["uploads" "folder%2F..%2Fphoto.jpg"
    "/object/uploads/folder%2F..%2Fphoto.jpg"]
   ["uploads" "folder%2f..%2fphoto.jpg"
    "/object/uploads/folder%2f..%2fphoto.jpg"]
   ["uploads" "folder%5C..%5Cphoto.jpg"
    "/object/uploads/folder%5C..%5Cphoto.jpg"]
   ["uploads" "folder%5c..%5cphoto.jpg"
    "/object/uploads/folder%5c..%5cphoto.jpg"]
   ["uploads" "name%2e%2e/file"
    "/object/uploads/name%2e%2e/file"]
   ["uploads" "name%2E%2e/file"
    "/object/uploads/name%2E%2e/file"]
   ["uploads" "folder/name?download=1"
    "/object/uploads/folder/name?download=1"]
   ["uploads" "folder/name#fragment"
    "/object/uploads/folder/name#fragment"]])

(deftest object-url-boundary-rejections-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               s (storage/from (test-client {:transport t}) "avatars")
               cases (for [[operation invoke] (object-url-invocations s)
                           path out-of-bucket-paths]
                       [operation path (invoke path)])
               results (mapv #(nth % 2) cases)]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (doseq [[index response] (map-indexed vector
                                                    (array-seq responses))]
                (let [[operation path] (nth cases index)]
                  (is (object-url-boundary-anomaly? response)
                      (str operation " rejects " path))))
              (is (empty? @requests) "rejected paths did not send a request"))))))

(deftest object-url-boundary-bucket-rejections-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               c (test-client {:transport t})
               cases (for [bucket out-of-route-buckets
                           [operation invoke] (object-url-invocations
                                               (storage/from c bucket))]
                       [bucket operation (invoke "file")])
               results (mapv #(nth % 2) cases)]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (doseq [[index response] (map-indexed vector
                                                    (array-seq responses))]
                (let [[bucket operation] (nth cases index)]
                  (is (object-url-boundary-anomaly? response)
                      (str operation " rejects bucket " bucket))))
              (is (empty? @requests) "rejected buckets did not send a request"))))))

(deftest purge-cache-boundary-rejections-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               c (test-client {:transport t})
               path-cases (mapv (fn [path] [(storage/from c "avatars") path])
                                ["../other/file"
                                 ".."
                                 "folder/../../other/file"])
               bucket-cases (mapv (fn [bucket] [(storage/from c bucket) "file"])
                                  [".."
                                   "../../../rest/v1/rpc"
                                   "../cdn-other/uploads"])
               cases (into path-cases bucket-cases)
               results (mapv (fn [[s path]] (storage/purge-cache s path))
                             cases)]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (doseq [[index response] (map-indexed vector
                                                    (array-seq responses))]
                (let [[s path] (nth cases index)]
                  (is (object-url-boundary-anomaly? response)
                      (str "purge cache rejects " path " for bucket "
                           (:bucket-id s)))))
              (is (empty? @requests) "rejected purges did not send a request"))))))

(deftest object-url-nested-and-encoded-path-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               c (test-client {:transport t})
               cases (for [[bucket path expected] nested-object-inputs]
                       [bucket path expected
                        (storage/upload (storage/from c bucket) path "body")])
               results (mapv #(nth % 3) cases)]
           (assert-async
            done (all-promises results)
            (fn [responses]
              (is (= (count nested-object-inputs) (.-length responses)))
              (doseq [[index response] (map-indexed vector
                                                    (array-seq responses))]
                (let [[bucket path expected] (nth cases index)]
                  (is (= 200 (:status response))
                      (str "accepts bucket " bucket " and path " path))
                  (is (= (str "https://abc.supabase.co/storage/v1" expected)
                         (:url (nth @requests index)))
                      (str "normalizes bucket " bucket " and path " path)))))))))

(deftest purge-cache-encoded-separators-are-object-names-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               s (storage/from (test-client {:transport t}) "my%2Fbucket")]
           (assert-async
            done (storage/purge-cache s "folder/a%5Cb.jpg")
            (fn [response]
              (is (= 200 (:status response)))
              (is (= (str "https://abc.supabase.co/storage/v1"
                          "/cdn/my%252Fbucket/folder/a%255Cb.jpg")
                     (:url (first @requests)))))))))

(deftest public-and-multiple-signed-url-boundary-audit-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response
                     "[{\"path\":\"../other/file\",\"signedURL\":\"/object/sign/my%20bucket/../other/file?token=one\"}]")))
               s (storage/from (test-client {:transport t}) "my%20bucket")
               public (storage/get-public-url s "../other/file")
               multi (storage/create-signed-urls
                      s ["../other/file" "folder/a%2Fb.png"]
                      {:expires-in 60})]
           ;; storage-js validates per-object request URLs only. Public URL
           ;; generation and createSignedUrls' request body stay unvalidated.
           (is (not (instance? js/Promise public)))
           (is (= "https://abc.supabase.co/storage/v1/object/public/my%20bucket/../other/file"
                  public))
           (is (instance? js/Promise multi))
           (assert-async
            done multi
            (fn [response]
              (is (= 200 (:status response)))
              (let [request (first @requests)]
                (is (= :post (:method request)))
                (is (= "https://abc.supabase.co/storage/v1/object/sign/my%20bucket"
                       (:url request)))
                (is (= ["../other/file" "folder/a%2Fb.png"]
                       (:paths (request-body request))))))))))

(deftest storage-path-encoding-test
  (async done
         (let [requests (atom [])
               t (fake-transport
                  (fn [request]
                    (swap! requests conj request)
                    (json-response "{}")))
               c (test-client {:transport t})
               s (storage/from c "avatars")
               results [(storage/purge-cache
                         s "folder/a?b#c" {:transformations true})
                        (storage/purge-bucket-cache
                         c "bucket?/nested#id" {:transformations true})
                        (storage/get-bucket-lifecycle c "bucket?/nested#id")]]
           (assert-async
            done (all-promises results)
            (fn [_]
              (let [[object-purge bucket-purge lifecycle] @requests]
                (is (= "https://abc.supabase.co/storage/v1/cdn/avatars/folder/a%3Fb%23c?transformations=true"
                       (:url object-purge)))
                (is (= "https://abc.supabase.co/storage/v1/cdn/bucket%3F/nested%23id?transformations=true"
                       (:url bucket-purge)))
                (is (= "https://abc.supabase.co/storage/v1/bucket/bucket%3F/nested%23id/lifecycle"
                       (:url lifecycle)))))))))
