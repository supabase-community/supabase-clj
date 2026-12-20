(ns supabase.storage-test
  (:require [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.core.transport :as transport]
            [supabase.storage :as storage])
  (:import (java.util.concurrent CompletableFuture)))

(def base-url "https://abc123.supabase.co")
(def api-key "test-api-key")
(def test-client (client/make-client base-url api-key))
(def storage-url (str base-url "/storage/v1"))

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

(defn- valid-storage []
  (storage/from test-client "avatars"))

(defn- object-url-boundary-anomaly?
  [result]
  (and (error/anomaly? result)
       (= :cognitect.anomalies/incorrect
          (:cognitect.anomalies/category result))
       (= "Object path escapes the intended bucket endpoint"
          (:cognitect.anomalies/message result))
       (= :storage (:supabase/service result))))

;; ---------------------------------------------------------------------------
;; Bucket ops — invalid client / input
;; ---------------------------------------------------------------------------

(deftest list-buckets-invalid-client-test
  (is (error/anomaly? (storage/list-buckets {}))))

(deftest get-bucket-invalid-client-test
  (is (error/anomaly? (storage/get-bucket {} "id"))))

(deftest create-bucket-invalid-client-test
  (is (error/anomaly? (storage/create-bucket {} "id" {}))))

(deftest create-bucket-invalid-attrs-test
  (testing "rejects unknown keys"
    (is (error/anomaly? (storage/create-bucket test-client "id" {:bogus 1})))))

(deftest update-bucket-invalid-attrs-test
  (is (error/anomaly? (storage/update-bucket test-client "id" {:bogus 1}))))

(deftest empty-bucket-invalid-client-test
  (is (error/anomaly? (storage/empty-bucket {} "id"))))

(deftest delete-bucket-invalid-client-test
  (is (error/anomaly? (storage/delete-bucket {} "id"))))

;; ---------------------------------------------------------------------------
;; Bucket ops — request shape
;; ---------------------------------------------------------------------------

(deftest list-buckets-request-test
  (let [[result req] (run-with-capture #(storage/list-buckets test-client))]
    (is (= 200 (:status result)))
    (is (= :get (:method req)))
    (is (= (str storage-url "/bucket") (:url req)))
    (is (contains? (get-in req [:client :client-info]) "supabase-clj-storage"))
    (is (= (client/format-client-info (get-in req [:client :client-info]))
           (get-in req [:headers "x-client-info"])))))

(deftest get-bucket-request-test
  (let [[_ req] (run-with-capture #(storage/get-bucket test-client "avatars"))]
    (is (= :get (:method req)))
    (is (= (str storage-url "/bucket/avatars") (:url req)))))

(deftest create-bucket-request-test
  (let [[_ req] (run-with-capture
                 #(storage/create-bucket test-client "avatars"
                                         {:public true
                                          :file-size-limit 1024
                                          :allowed-mime-types ["image/png"]
                                          :type :standard}))
        body (parse-body req)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/bucket") (:url req)))
    (is (= "avatars" (get body "id")))
    (is (= "avatars" (get body "name")))
    (is (= true (get body "public")))
    (is (= 1024 (get body "file_size_limit")))
    (is (= ["image/png"] (get body "allowed_mime_types")))
    (is (= "STANDARD" (get body "type")))))

(deftest create-bucket-defaults-test
  (let [[_ req] (run-with-capture #(storage/create-bucket test-client "logs"))
        body (parse-body req)]
    (is (= "logs" (get body "id")))
    (is (= "logs" (get body "name")))
    (is (not (contains? body "public")))))

(deftest update-bucket-request-test
  (let [[_ req] (run-with-capture
                 #(storage/update-bucket test-client "avatars" {:public false}))
        body (parse-body req)]
    (is (= :put (:method req)))
    (is (= (str storage-url "/bucket/avatars") (:url req)))
    (is (= false (get body "public")))
    (is (not (contains? body "id")))))

(deftest empty-bucket-request-test
  (let [[_ req] (run-with-capture #(storage/empty-bucket test-client "avatars"))]
    (is (= :post (:method req)))
    (is (= (str storage-url "/bucket/avatars/empty") (:url req)))))

(deftest delete-bucket-request-test
  (let [[_ req] (run-with-capture #(storage/delete-bucket test-client "avatars"))]
    (is (= :delete (:method req)))
    (is (= (str storage-url "/bucket/avatars") (:url req)))))

;; ---------------------------------------------------------------------------
;; list-buckets options
;; ---------------------------------------------------------------------------

(deftest list-buckets-options-test
  (let [[_ req] (run-with-capture
                 #(storage/list-buckets test-client
                                        {:limit 10
                                         :offset 5
                                         :sort-by {:column :created-at :order :desc}
                                         :search "prod"}))]
    (is (= :get (:method req)))
    (is (= (str storage-url "/bucket") (:url req)))
    (is (= {"limit" "10"
            "offset" "5"
            "search" "prod"
            "sortColumn" "created_at"
            "sortOrder" "desc"}
           (:query req)))))

(deftest list-buckets-no-options-test
  (let [[_ req] (run-with-capture #(storage/list-buckets test-client))]
    (is (empty? (:query req)))))

(deftest list-buckets-invalid-opts-test
  (is (error/anomaly? (storage/list-buckets test-client {:bogus 1})))
  (is (error/anomaly? (storage/list-buckets test-client
                                            {:sort-by {:column "bogus"}}))))

;; ---------------------------------------------------------------------------
;; purge-cache
;; ---------------------------------------------------------------------------

(deftest purge-bucket-cache-request-test
  (let [[_ req] (run-with-capture
                 #(storage/purge-bucket-cache test-client "avatars"))]
    (is (= :delete (:method req)))
    (is (= (str storage-url "/cdn/avatars") (:url req)))))

(deftest purge-bucket-cache-transformations-test
  (let [[_ req] (run-with-capture
                 #(storage/purge-bucket-cache test-client "avatars"
                                              {:transformations true}))]
    (is (= (str storage-url "/cdn/avatars?transformations=true") (:url req)))))

(deftest purge-bucket-cache-encodes-key-test
  (let [[_ req] (run-with-capture
                 #(storage/purge-bucket-cache test-client "my?bucket"))]
    (is (= (str storage-url "/cdn/my%3Fbucket") (:url req)))))

(deftest purge-bucket-cache-invalid-client-test
  (is (error/anomaly? (storage/purge-bucket-cache {} "id"))))

(deftest purge-bucket-cache-invalid-opts-test
  (is (error/anomaly?
       (storage/purge-bucket-cache test-client "id" {:transformations false}))))

(deftest purge-cache-request-test
  (let [[_ req] (run-with-capture
                 #(storage/purge-cache (valid-storage) "folder/a.png"))]
    (is (= :delete (:method req)))
    (is (= (str storage-url "/cdn/avatars/folder/a.png") (:url req)))))

(deftest purge-cache-encodes-segments-test
  (testing "URL delimiters are encoded, path separators stay literal"
    (let [[_ req] (run-with-capture
                   #(storage/purge-cache (valid-storage) "folder/a?b#c.png"))]
      (is (= (str storage-url "/cdn/avatars/folder/a%3Fb%23c.png") (:url req))))))

(deftest purge-cache-transformations-after-encoded-key-test
  (let [[_ req] (run-with-capture
                 #(storage/purge-cache (valid-storage) "folder/a?b.png"
                                       {:transformations true}))]
    (is (= (str storage-url "/cdn/avatars/folder/a%3Fb.png?transformations=true")
           (:url req)))))

(deftest purge-cache-invalid-storage-test
  (is (error/anomaly? (storage/purge-cache {} "a.png"))))

(deftest purge-cache-invalid-opts-test
  (is (error/anomaly? (storage/purge-cache (valid-storage) "a.png" {:bogus 1}))))

;; ---------------------------------------------------------------------------
;; Object URL boundary validation
;; ---------------------------------------------------------------------------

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
   ["stream download"
    (fn [path] (storage/download s path {:response-as :stream}))]
   ["transformed download"
    (fn [path] (storage/download s path {:transform {:width 100}}))]
   ["info" (fn [path] (storage/info s path))]
   ["exists" (fn [path] (storage/exists? s path))]])

(deftest object-url-absolute-and-prefix-test
  (let [validate #'supabase.storage/validate-storage-url
        expected (str storage-url "/object/avatars/")]
    (doseq [url ["https://other.invalid/storage/v1/object/avatars/file"
                 (str storage-url "/object/avatars-other/file")
                 (str storage-url "/object/avatars")
                 (str storage-url "/object/../rest/v1/example")
                 (str storage-url "/object/avatars/%2e%2e/file")]]
      (is (object-url-boundary-anomaly? (validate url expected)) url))
    (is (= (str storage-url "/object/avatars/folder/a%20b.png")
           (validate (str storage-url "/object/avatars/folder/a b.png")
                     expected)))))

(deftest object-url-boundary-rejections-test
  (let [s (valid-storage)]
    (doseq [[operation invoke] (object-url-invocations s)
            path out-of-bucket-paths]
      (let [[result req] (run-with-capture #(invoke path))]
        (is (object-url-boundary-anomaly? result)
            (str operation " rejects " path))
        (is (nil? req) (str operation " did not send " path))))))

(deftest object-url-boundary-bucket-rejections-test
  (doseq [bucket [".."
                  "%2e%2e"
                  ".%2e"
                  "%2e."
                  "../../../rest/v1/rpc"
                  "../object-other/uploads"]
          [operation invoke] (object-url-invocations
                              (storage/from test-client bucket))]
    (let [[result req] (run-with-capture #(invoke "file"))]
      (is (object-url-boundary-anomaly? result)
          (str operation " rejects bucket " bucket))
      (is (nil? req) (str operation " did not send bucket " bucket)))))

(deftest purge-cache-boundary-rejections-test
  (let [s (valid-storage)]
    (doseq [path ["../other/file"
                  ".."
                  "folder/../../other/file"]]
      (let [[result req] (run-with-capture #(storage/purge-cache s path))]
        (is (object-url-boundary-anomaly? result)
            (str "purge cache rejects " path))
        (is (nil? req) (str "purge cache did not send " path)))))
  (doseq [bucket [".."
                  "../../../rest/v1/rpc"
                  "../cdn-other/uploads"]]
    (let [s (storage/from test-client bucket)
          [result req] (run-with-capture #(storage/purge-cache s "file"))]
      (is (object-url-boundary-anomaly? result)
          (str "purge cache rejects bucket " bucket))
      (is (nil? req) (str "purge cache did not send bucket " bucket)))))

(deftest object-url-boundary-nested-bucket-test
  (doseq [[bucket path expected]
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
           [".." "object/uploads/photo.jpg"
            "/object/uploads/photo.jpg"]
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
           ["my%20bucket" "folder/a b.jpg"
            "/object/my%20bucket/folder/a%20b.jpg"]
           ["my%2520bucket" "folder/photo.jpg"
            "/object/my%2520bucket/folder/photo.jpg"]
           ["my bucket" "space name/日本語.jpg"
            "/object/my%20bucket/space%20name/%E6%97%A5%E6%9C%AC%E8%AA%9E.jpg"]
           ["日本語" "folder/photo.jpg"
            "/object/%E6%97%A5%E6%9C%AC%E8%AA%9E/folder/photo.jpg"]
           [".hidden" "folder/photo.jpg"
            "/object/.hidden/folder/photo.jpg"]
           ["a..b" "folder/photo.jpg"
            "/object/a..b/folder/photo.jpg"]
           ["uploads" "folder/../photo.jpg"
            "/object/uploads/photo.jpg"]
           ["uploads" "folder/%2e%2e/photo.jpg"
            "/object/uploads/photo.jpg"]
           ["uploads" "/folder//photo.jpg"
            "/object/uploads/folder/photo.jpg"]
           ["uploads" "folder/a%20b.jpg"
            "/object/uploads/folder/a%20b.jpg"]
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
           ["uploads" "folder/file "
            "/object/uploads/folder/file"]
           ["uploads" "folder/name?download=1"
            "/object/uploads/folder/name?download=1"]
           ["uploads" "folder/name#fragment"
            "/object/uploads/folder/name#fragment"]]]
    (let [s (storage/from test-client bucket)
          [result req] (run-with-capture #(storage/upload s path "body"))]
      (is (not (error/anomaly? result))
          (str "accepts bucket " bucket " and path " path))
      (is (= (str storage-url expected) (:url req))
          (str "normalizes bucket " bucket " and path " path)))))

(deftest purge-cache-boundary-preserves-encoding-test
  (let [s (storage/from test-client "my%20bucket")
        [_ req] (run-with-capture
                 #(storage/purge-cache s "folder/file ?#"
                                       {:transformations true}))]
    (is (= (str storage-url
                "/cdn/my%2520bucket/folder/file%20%3F%23?transformations=true")
           (:url req)))))

(deftest purge-cache-encoded-separators-are-object-names-test
  (let [s (storage/from test-client "my%2Fbucket")
        [_ req] (run-with-capture
                 #(storage/purge-cache s "folder/a%5Cb.jpg"))]
    (is (= (str storage-url "/cdn/my%252Fbucket/folder/a%255Cb.jpg")
           (:url req)))))

(deftest public-and-multiple-signed-url-boundary-audit-test
  (let [s (storage/from test-client "my%20bucket")
        public (storage/get-public-url s "../other/file")
        [_ req] (run-with-capture
                 #(storage/create-signed-urls
                   s ["../other/file" "folder/a%2Fb.png"]
                   {:expires-in 60})
                 {:status 200
                  :body [{:path "../other/file"
                          :signedURL "/object/sign/my%20bucket/../other/file?token=one"}]
                  :headers {}})]
    ;; storage-js validates per-object request URLs only. Public URL
    ;; generation and createSignedUrls' request body stay unvalidated.
    (is (= (str storage-url "/object/public/my%20bucket/../other/file")
           public))
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/sign/my%20bucket") (:url req)))
    (is (= ["../other/file" "folder/a%2Fb.png"]
           (get (parse-body req) "paths")))))

;; ---------------------------------------------------------------------------
;; from / clean-path / get-public-url — pure
;; ---------------------------------------------------------------------------

(deftest from-test
  (let [s (storage/from test-client "avatars")]
    (is (= "avatars" (:bucket-id s)))
    (is (= test-client (:client s)))))

(deftest from-invalid-client-test
  (is (error/anomaly? (storage/from {} "avatars"))))

(deftest clean-path-test
  (is (= "a/b/c" (#'supabase.storage/clean-path "/a/b/c/")))
  (is (= "a/b/c" (#'supabase.storage/clean-path "a//b///c")))
  (is (= "a/b" (#'supabase.storage/clean-path "//a/b//"))))

(deftest get-public-url-test
  (let [s (valid-storage)]
    (is (= (str storage-url "/object/public/avatars/profile.png")
           (storage/get-public-url s "profile.png")))
    (is (= (str storage-url "/object/public/avatars/folder/image.png")
           (storage/get-public-url s "/folder/image.png")))))

(deftest get-public-url-with-download-test
  (let [s (valid-storage)
        url (storage/get-public-url s "a.png" {:download true})]
    (is (.contains url "?download="))))

(deftest get-public-url-with-named-download-test
  (let [s (valid-storage)
        url (storage/get-public-url s "a.png" {:download "renamed.png"})]
    (is (.contains url "?download=renamed.png"))))

(deftest get-public-url-no-http-test
  (let [s (valid-storage)
        [_ req] (run-with-capture #(storage/get-public-url s "a.png"))]
    (is (nil? req))))

;; ---------------------------------------------------------------------------
;; File ops — invalid input
;; ---------------------------------------------------------------------------

(deftest list-files-invalid-storage-test
  (is (error/anomaly? (storage/list-files {} nil {}))))

(deftest list-files-invalid-opts-test
  (is (error/anomaly? (storage/list-files (valid-storage) nil {:bogus 1}))))

(deftest move-invalid-opts-test
  (is (error/anomaly? (storage/move (valid-storage) {:to "x"}))))

(deftest copy-invalid-opts-test
  (is (error/anomaly? (storage/copy (valid-storage) {:from "x"}))))

(deftest create-signed-url-missing-expires-test
  (is (error/anomaly? (storage/create-signed-url (valid-storage) "p" {}))))

(deftest upload-invalid-body-test
  (is (error/anomaly? (storage/upload (valid-storage) "p" 12345))))

;; ---------------------------------------------------------------------------
;; File ops — request shape
;; ---------------------------------------------------------------------------

(deftest list-files-request-test
  (let [s (valid-storage)
        [_ req] (run-with-capture
                 #(storage/list-files s "folder"
                                      {:limit 10 :offset 5
                                       :sort-by {:column "name" :order "asc"}
                                       :search "foo"}))
        body (parse-body req)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/list/avatars") (:url req)))
    (is (= "folder" (get body "prefix")))
    (is (= 10 (get body "limit")))
    (is (= 5 (get body "offset")))
    (is (= "foo" (get body "search")))
    (is (= {"column" "name" "order" "asc"} (get body "sortBy")))))

(deftest list-files-default-prefix-test
  (let [[_ req] (run-with-capture #(storage/list-files (valid-storage)))
        body (parse-body req)]
    (is (= "" (get body "prefix")))))

(deftest remove-single-path-test
  (let [[_ req] (run-with-capture #(storage/remove (valid-storage) "a.png"))
        body (parse-body req)]
    (is (= :delete (:method req)))
    (is (= (str storage-url "/object/avatars") (:url req)))
    (is (= ["a.png"] (get body "prefixes")))))

(deftest remove-vector-paths-test
  (let [[_ req] (run-with-capture
                 #(storage/remove (valid-storage) ["a.png" "b.png"]))
        body (parse-body req)]
    (is (= ["a.png" "b.png"] (get body "prefixes")))))

(deftest move-request-test
  (let [[_ req] (run-with-capture
                 #(storage/move (valid-storage)
                                {:from "a.png" :to "b.png"}))
        body (parse-body req)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/move") (:url req)))
    (is (= "avatars" (get body "bucketId")))
    (is (= "a.png" (get body "sourceKey")))
    (is (= "b.png" (get body "destinationKey")))
    (is (not (contains? body "destinationBucket")))))

(deftest move-cross-bucket-test
  (let [[_ req] (run-with-capture
                 #(storage/move (valid-storage)
                                {:from "a" :to "b" :destination-bucket "logs"}))
        body (parse-body req)]
    (is (= "logs" (get body "destinationBucket")))))

(deftest copy-request-test
  (let [[_ req] (run-with-capture
                 #(storage/copy (valid-storage)
                                {:from "a.png" :to "b.png"}))]
    (is (= (str storage-url "/object/copy") (:url req)))))

(deftest info-request-test
  (let [[_ req] (run-with-capture
                 #(storage/info (valid-storage) "/folder/a.png"))]
    (is (= :get (:method req)))
    (is (= (str storage-url "/object/info/authenticated/avatars/folder/a.png")
           (:url req)))))

(deftest exists?-true-test
  (let [[result req] (run-with-capture
                      #(storage/exists? (valid-storage) "a.png"))]
    (is (true? result))
    (is (= :head (:method req)))
    (is (= (str storage-url "/object/avatars/a.png") (:url req)))))

(deftest exists?-false-test
  (let [[result _] (run-with-capture
                    #(storage/exists? (valid-storage) "a.png")
                    (error/from-http-response 404 nil :storage))]
    (is (false? result))))

(deftest create-signed-url-request-test
  (let [resp {:status 200
              :body {:signedURL "/object/sign/avatars/a.png?token=abc"}
              :headers {}}
        [result req] (run-with-capture
                      #(storage/create-signed-url (valid-storage) "a.png"
                                                  {:expires-in 60})
                      resp)
        body (parse-body req)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/sign/avatars/a.png") (:url req)))
    (is (= 60 (get body "expiresIn")))
    (is (= (str storage-url "/object/sign/avatars/a.png?token=abc")
           (get-in result [:body :signedURL])))))

(deftest create-signed-url-with-download-test
  (let [resp {:status 200
              :body {:signedURL "/object/sign/avatars/a.png?token=abc"}
              :headers {}}
        [result _] (run-with-capture
                    #(storage/create-signed-url (valid-storage) "a.png"
                                                {:expires-in 60 :download true})
                    resp)]
    (is (.contains (get-in result [:body :signedURL]) "&download="))))

(deftest create-signed-urls-request-test
  (let [resp {:status 200
              :body [{:path "a.png" :signedURL "/object/sign/avatars/a.png?token=x"}
                     {:path "b.png" :signedURL "/object/sign/avatars/b.png?token=y"}]
              :headers {}}
        [result req] (run-with-capture
                      #(storage/create-signed-urls (valid-storage)
                                                   ["a.png" "b.png"]
                                                   {:expires-in 30})
                      resp)
        body (parse-body req)]
    (is (= (str storage-url "/object/sign/avatars") (:url req)))
    (is (= ["a.png" "b.png"] (get body "paths")))
    (is (= 30 (get body "expiresIn")))
    (is (= (str storage-url "/object/sign/avatars/a.png?token=x")
           (-> result :body first :signedURL)))))

(deftest upload-request-test
  (let [bytes (.getBytes "hello")
        [_ req] (run-with-capture
                 #(storage/upload (valid-storage) "/folder/a.txt" bytes
                                  {:content-type "text/plain"
                                   :upsert true
                                   :cache-control "120"}))]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/avatars/folder/a.txt") (:url req)))
    (is (= "text/plain" (get-in req [:headers "content-type"])))
    (is (= "max-age=120" (get-in req [:headers "cache-control"])))
    (is (= "true" (get-in req [:headers "x-upsert"])))
    (is (identical? bytes (:body req)))))

(deftest upload-default-headers-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"))]
    (is (= "text/plain;charset=UTF-8" (get-in req [:headers "content-type"])))
    (is (= "max-age=3600" (get-in req [:headers "cache-control"])))
    (is (= "false" (get-in req [:headers "x-upsert"])))))

(deftest download-request-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "/folder/a.png"))]
    (is (= :get (:method req)))
    (is (= (str storage-url "/object/authenticated/avatars/folder/a.png")
           (:url req)))
    (is (= :byte-array (:response-as req)))))

;; ---------------------------------------------------------------------------
;; Upload metadata
;; ---------------------------------------------------------------------------

(defn- decode-metadata-header [req]
  (let [b64 (get-in req [:headers "x-metadata"])
        decoded (String. (.decode (java.util.Base64/getDecoder) b64) "UTF-8")]
    (json/read-value decoded)))

(deftest upload-metadata-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"
                                  {:metadata {"owner" "zoe" "kind" "note"}}))]
    (is (= {"owner" "zoe" "kind" "note"} (decode-metadata-header req)))))

(deftest upload-no-metadata-header-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"))]
    (is (not (contains? (:headers req) "x-metadata")))))

(deftest upload-content-encoding-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"
                                  {:content-encoding "gzip"}))]
    (is (= "gzip" (get-in req [:headers "content-encoding"])))))

(deftest upload-no-content-encoding-header-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"))]
    (is (not (contains? (:headers req) "content-encoding")))))

(deftest upload-headers-override-content-encoding-test
  (let [[_ req] (run-with-capture
                 #(storage/upload (valid-storage) "a.txt" "hi"
                                  {:content-encoding "gzip"
                                   :headers {"content-encoding" "br"}}))]
    (is (= "br" (get-in req [:headers "content-encoding"])))))

;; ---------------------------------------------------------------------------
;; update (replace)
;; ---------------------------------------------------------------------------

(deftest update-request-test
  (let [bytes (.getBytes "new")
        [_ req] (run-with-capture
                 #(storage/update (valid-storage) "/folder/a.txt" bytes
                                  {:content-type "text/plain" :upsert true}))]
    (is (= :put (:method req)))
    (is (= (str storage-url "/object/avatars/folder/a.txt") (:url req)))
    (is (= "text/plain" (get-in req [:headers "content-type"])))
    (is (= "true" (get-in req [:headers "x-upsert"])))
    (is (identical? bytes (:body req)))))

(deftest update-content-encoding-test
  (let [[_ req] (run-with-capture
                 #(storage/update (valid-storage) "a.txt" "new"
                                  {:content-encoding "gzip"}))]
    (is (= "gzip" (get-in req [:headers "content-encoding"])))))

(deftest update-invalid-body-test
  (is (error/anomaly? (storage/update (valid-storage) "p" 123))))

;; ---------------------------------------------------------------------------
;; Signed upload URLs
;; ---------------------------------------------------------------------------

(deftest create-signed-upload-url-request-test
  (let [resp {:status 200
              :body {:url "/object/upload/sign/avatars/a.png?token=abc123"}
              :headers {}}
        [result req] (run-with-capture
                      #(storage/create-signed-upload-url (valid-storage) "a.png"
                                                         {:upsert true})
                      resp)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/upload/sign/avatars/a.png") (:url req)))
    (is (= "true" (get-in req [:headers "x-upsert"])))
    (is (= "abc123" (get-in result [:body :token])))
    (is (= "a.png" (get-in result [:body :path])))
    (is (= (str storage-url "/object/upload/sign/avatars/a.png?token=abc123")
           (get-in result [:body :signed-url])))))

(deftest create-signed-upload-url-error-passthrough-test
  (let [resp (error/from-http-response 409 {:message "exists"} :storage)
        [result _] (run-with-capture
                    #(storage/create-signed-upload-url (valid-storage) "a.png")
                    resp)]
    (is (error/anomaly? result))))

(deftest upload-to-signed-url-request-test
  (let [bytes (.getBytes "data")
        [_ req] (run-with-capture
                 #(storage/upload-to-signed-url (valid-storage) "/folder/a.png"
                                                "tok-xyz" bytes
                                                {:content-type "image/png"}))]
    (is (= :put (:method req)))
    (is (= (str storage-url "/object/upload/sign/avatars/folder/a.png") (:url req)))
    (is (= "tok-xyz" (get-in req [:query "token"])))
    (is (= "image/png" (get-in req [:headers "content-type"])))
    (is (identical? bytes (:body req)))))

(deftest upload-to-signed-url-content-encoding-test
  (let [[_ req] (run-with-capture
                 #(storage/upload-to-signed-url (valid-storage) "a.png" "tok"
                                                (.getBytes "data")
                                                {:content-encoding "gzip"}))]
    (is (= "gzip" (get-in req [:headers "content-encoding"])))))

(deftest upload-to-signed-url-invalid-body-test
  (is (error/anomaly?
       (storage/upload-to-signed-url (valid-storage) "p" "tok" 123))))

;; ---------------------------------------------------------------------------
;; Image transforms
;; ---------------------------------------------------------------------------

(deftest transform->query-test
  (let [q (#'supabase.storage/transform->query
           {:width 100 :height 50 :resize :contain :quality 90 :format "webp"})]
    (is (.contains q "width=100"))
    (is (.contains q "height=50"))
    (is (.contains q "resize=contain"))
    (is (.contains q "quality=90"))
    (is (.contains q "format=webp")))
  (testing "defaults applied, width/height omitted when absent"
    (let [q (#'supabase.storage/transform->query {:width 200})]
      (is (.contains q "width=200"))
      (is (.contains q "resize=cover"))
      (is (.contains q "quality=80"))
      (is (.contains q "format=origin"))
      (is (not (.contains q "height=")))))
  (testing "nil/empty transform → nil"
    (is (nil? (#'supabase.storage/transform->query nil)))
    (is (nil? (#'supabase.storage/transform->query {})))))

(deftest public-url-with-transform-test
  (let [s (valid-storage)
        url (storage/get-public-url s "a.png"
                                    {:transform {:width 100 :height 100}})]
    (is (.contains url "/render/image/public/avatars/a.png"))
    (is (.contains url "width=100"))
    (is (.contains url "height=100"))))

(deftest public-url-no-transform-uses-object-test
  (let [s (valid-storage)
        url (storage/get-public-url s "a.png")]
    (is (.contains url "/object/public/avatars/a.png"))
    (is (not (.contains url "render/image")))))

(deftest signed-url-with-transform-test
  (let [resp {:status 200
              :body {:signedURL "/object/sign/avatars/a.png?token=abc"}
              :headers {}}
        [_ req] (run-with-capture
                 #(storage/create-signed-url (valid-storage) "a.png"
                                             {:expires-in 60
                                              :transform {:width 64 :resize :fill}})
                 resp)
        body (parse-body req)]
    (is (= 60 (get body "expiresIn")))
    (is (= 64 (get-in body ["transform" "width"])))
    (is (= "fill" (get-in body ["transform" "resize"])))
    (is (= 80 (get-in body ["transform" "quality"])))))

(deftest download-with-transform-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"
                                    {:transform {:width 50}}))]
    (is (.contains (:url req) "/render/image/authenticated/avatars/a.png"))
    (is (.contains (:url req) "width=50"))))

;; ---------------------------------------------------------------------------
;; Download — streaming / range / headers
;; ---------------------------------------------------------------------------

(deftest download-stream-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png" {:response-as :stream}))]
    (is (= :stream (:response-as req)))))

(deftest download-range-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png" {:range [0 1023]}))]
    (is (= "bytes=0-1023" (get-in req [:headers "range"])))))

(deftest download-custom-headers-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"
                                    {:headers {"x-foo" "bar"}}))]
    (is (= "bar" (get-in req [:headers "x-foo"])))))

(deftest download-cache-nonce-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png" {:cache-nonce "v2"}))]
    (is (.contains (:url req) "cacheNonce=v2"))))

(deftest download-cache-nonce-with-transform-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"
                                    {:transform {:width 50} :cache-nonce "abc"}))]
    (is (.contains (:url req) "width=50"))
    (is (.contains (:url req) "cacheNonce=abc"))))

(deftest download-no-cache-nonce-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"))]
    (is (not (.contains (:url req) "cacheNonce")))))

(deftest download-invalid-opts-test
  (is (error/anomaly? (storage/download (valid-storage) "a.png" {:bogus 1}))))

;; ---------------------------------------------------------------------------
;; list-files-v2 (cursor pagination)
;; ---------------------------------------------------------------------------

(deftest list-files-v2-request-test
  (let [[_ req] (run-with-capture
                 #(storage/list-files-v2 (valid-storage) "folder"
                                         {:limit 50 :cursor "c1" :with-delimiter true}))
        body (parse-body req)]
    (is (= :post (:method req)))
    (is (= (str storage-url "/object/list-v2/avatars") (:url req)))
    (is (= "folder" (get body "prefix")))
    (is (= 50 (get body "limit")))
    (is (= "c1" (get body "cursor")))
    (is (= true (get body "with_delimiter")))))

(deftest list-files-v2-default-prefix-test
  (let [[_ req] (run-with-capture #(storage/list-files-v2 (valid-storage)))
        body (parse-body req)]
    (is (= "" (get body "prefix")))))

(deftest list-files-v2-invalid-opts-test
  (is (error/anomaly? (storage/list-files-v2 (valid-storage) nil {:bogus 1}))))

;; ---------------------------------------------------------------------------
;; Bucket versioning status
;; ---------------------------------------------------------------------------

(deftest create-bucket-versioning-status-test
  (let [[_ req] (run-with-capture
                 #(storage/create-bucket test-client "avatars"
                                         {:versioning-status :enabled}))
        body (parse-body req)]
    (is (= "ENABLED" (get body "versioning_status")))))

(deftest create-bucket-rejects-suspended-test
  (testing "SUSPENDED is not settable at creation"
    (is (error/anomaly? (storage/create-bucket test-client "avatars"
                                               {:versioning-status :suspended})))))

(deftest update-bucket-versioning-status-test
  (let [[_ req] (run-with-capture
                 #(storage/update-bucket test-client "avatars"
                                         {:versioning-status "SUSPENDED"}))
        body (parse-body req)]
    (is (= "SUSPENDED" (get body "versioning_status")))))

(deftest update-bucket-rejects-disabled-test
  (testing "no transition back to DISABLED once versioning was touched"
    (is (error/anomaly? (storage/update-bucket test-client "avatars"
                                               {:versioning-status :disabled})))))

;; ---------------------------------------------------------------------------
;; Bucket lifecycle
;; ---------------------------------------------------------------------------

(deftest get-bucket-lifecycle-request-test
  (let [[_ req] (run-with-capture
                 #(storage/get-bucket-lifecycle test-client "avatars"))]
    (is (= :get (:method req)))
    (is (= (str storage-url "/bucket/avatars/lifecycle") (:url req)))))

(deftest get-bucket-lifecycle-encodes-id-test
  (let [[_ req] (run-with-capture
                 #(storage/get-bucket-lifecycle test-client "my?bucket"))]
    (is (= (str storage-url "/bucket/my%3Fbucket/lifecycle") (:url req)))))

(deftest get-bucket-lifecycle-invalid-client-test
  (is (error/anomaly? (storage/get-bucket-lifecycle {} "id"))))

(def ^:private sample-rule
  {:id "expire-history"
   :status :enabled
   :filter {}
   :noncurrent-version-expiration {:noncurrent-days 30
                                   :newer-noncurrent-versions 2}})

(deftest update-bucket-lifecycle-request-test
  (let [[_ req] (run-with-capture
                 #(storage/update-bucket-lifecycle test-client "avatars"
                                                   {:rules [sample-rule]}))
        body (parse-body req)]
    (is (= :put (:method req)))
    (is (= (str storage-url "/bucket/avatars/lifecycle") (:url req)))
    (is (= [{"id" "expire-history"
             "status" "Enabled"
             "filter" {}
             "noncurrentVersionExpiration" {"noncurrentDays" 30
                                            "newerNoncurrentVersions" 2}}]
           (get body "rules")))))

(deftest update-bucket-lifecycle-omits-absent-fields-test
  (let [[_ req] (run-with-capture
                 #(storage/update-bucket-lifecycle test-client "avatars"
                                                   {:rules [{:status "Disabled"
                                                             :filter {}
                                                             :noncurrent-version-expiration
                                                             {:noncurrent-days 7}}]}))
        body (parse-body req)
        rule (first (get body "rules"))]
    (is (= "Disabled" (get rule "status")))
    (is (= {"noncurrentDays" 7} (get rule "noncurrentVersionExpiration")))
    (is (not (contains? rule "id")))))

(deftest update-bucket-lifecycle-invalid-config-test
  (testing "at least one rule is required"
    (is (error/anomaly? (storage/update-bucket-lifecycle test-client "avatars"
                                                         {:rules []}))))
  (testing "rule ids must be unique"
    (is (error/anomaly? (storage/update-bucket-lifecycle test-client "avatars"
                                                         {:rules [sample-rule sample-rule]}))))
  (testing "filter must be empty"
    (is (error/anomaly?
         (storage/update-bucket-lifecycle test-client "avatars"
                                          {:rules [(assoc sample-rule :filter {:prefix "tmp/"})]}))))
  (testing "status and expiration are required per rule"
    (is (error/anomaly?
         (storage/update-bucket-lifecycle test-client "avatars"
                                          {:rules [{:filter {}}]}))))
  (testing "newer-noncurrent-versions is 1-100"
    (is (error/anomaly?
         (storage/update-bucket-lifecycle
          test-client "avatars"
          {:rules [(assoc-in sample-rule
                             [:noncurrent-version-expiration :newer-noncurrent-versions]
                             101)]})))))

(deftest delete-bucket-lifecycle-request-test
  (let [[_ req] (run-with-capture
                 #(storage/delete-bucket-lifecycle test-client "avatars"))]
    (is (= :delete (:method req)))
    (is (= (str storage-url "/bucket/avatars/lifecycle") (:url req)))))

(deftest delete-bucket-lifecycle-invalid-client-test
  (is (error/anomaly? (storage/delete-bucket-lifecycle {} "id"))))

;; ---------------------------------------------------------------------------
;; Object versioning — file ops
;; ---------------------------------------------------------------------------

(deftest download-version-id-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"
                                    {:version-id "v1"}))]
    (is (.contains (:url req) "versionId=v1"))))

(deftest download-version-id-with-transform-test
  (let [[_ req] (run-with-capture
                 #(storage/download (valid-storage) "a.png"
                                    {:transform {:width 50} :version-id "v1"}))]
    (is (.contains (:url req) "width=50"))
    (is (.contains (:url req) "versionId=v1"))))

(deftest info-version-id-test
  (let [[_ req] (run-with-capture
                 #(storage/info (valid-storage) "a.png" {:version-id "v1"}))]
    (is (= :get (:method req)))
    (is (.contains (:url req) "/object/info/authenticated/avatars/a.png"))
    (is (.contains (:url req) "versionId=v1"))))

(deftest info-no-opts-test
  (let [[_ req] (run-with-capture
                 #(storage/info (valid-storage) "a.png"))]
    (is (not (.contains (:url req) "versionId")))))

(deftest info-invalid-opts-test
  (is (error/anomaly? (storage/info (valid-storage) "a.png" {:bogus 1}))))

(deftest get-public-url-version-id-test
  (let [url (storage/get-public-url (valid-storage) "a.png" {:version-id "v1"})]
    (is (.contains url "?versionId=v1"))))

(deftest get-public-url-version-id-with-transform-test
  (let [url (storage/get-public-url (valid-storage) "a.png"
                                    {:transform {:width 100} :version-id "v1"})]
    (is (.contains url "width=100"))
    (is (.contains url "versionId=v1"))))

(deftest create-signed-url-version-id-test
  (let [resp {:status 200
              :body {:signedURL "/object/sign/avatars/a.png?token=abc"}
              :headers {}}
        [_ req] (run-with-capture
                 #(storage/create-signed-url (valid-storage) "a.png"
                                             {:expires-in 60 :version-id "v1"})
                 resp)
        body (parse-body req)]
    (is (= "v1" (get body "versionId")))))

(deftest create-signed-url-no-version-id-test
  (let [resp {:status 200
              :body {:signedURL "/object/sign/avatars/a.png?token=abc"}
              :headers {}}
        [_ req] (run-with-capture
                 #(storage/create-signed-url (valid-storage) "a.png"
                                             {:expires-in 60})
                 resp)
        body (parse-body req)]
    (is (not (contains? body "versionId")))))

(deftest remove-versioned-entries-test
  (let [[_ req] (run-with-capture
                 #(storage/remove (valid-storage)
                                  ["a.png" {:path "b.png" :version-id "v9"}]))
        body (parse-body req)]
    (is (= ["a.png" {"path" "b.png" "versionId" "v9"}] (get body "prefixes")))))

(deftest remove-invalid-versioned-entry-test
  (is (error/anomaly? (storage/remove (valid-storage) [{:path "b.png"}]))))

(deftest move-source-version-id-test
  (let [[_ req] (run-with-capture
                 #(storage/move (valid-storage)
                                {:from "a.png" :to "b.png" :source-version-id "v1"}))
        body (parse-body req)]
    (is (= "v1" (get body "sourceVersionId")))))

(deftest copy-source-version-id-test
  (let [[_ req] (run-with-capture
                 #(storage/copy (valid-storage)
                                {:from "a.png" :to "b.png" :source-version-id "v1"}))
        body (parse-body req)]
    (is (= "v1" (get body "sourceVersionId")))))

(deftest list-files-version-opts-test
  (let [[_ req] (run-with-capture
                 #(storage/list-files (valid-storage) "folder"
                                      {:noncurrent-versions :only
                                       :delete-markers "include"
                                       :exact-match true}))
        body (parse-body req)]
    (is (= "only" (get body "noncurrentVersions")))
    (is (= "include" (get body "deleteMarkers")))
    (is (= true (get body "exactMatch")))))

(deftest list-files-invalid-version-opts-test
  (is (error/anomaly? (storage/list-files (valid-storage) nil
                                          {:noncurrent-versions :bogus}))))

(deftest list-files-v2-version-opts-test
  (let [[_ req] (run-with-capture
                 #(storage/list-files-v2 (valid-storage) "folder"
                                         {:noncurrent-versions :include
                                          :delete-markers :exclude
                                          :exact-match false}))
        body (parse-body req)]
    (is (= "include" (get body "noncurrentVersions")))
    (is (= "exclude" (get body "deleteMarkers")))
    (is (= false (get body "exactMatch")))))

;; ---------------------------------------------------------------------------
;; Error parser
;; ---------------------------------------------------------------------------

(deftest storage-error-parser-test
  (testing "prefers API message field"
    (let [a (#'supabase.storage/storage-error-parser
             404 {:message "Object not found" :statusCode "404"}
             {"retry-after" "0"} :storage)]
      (is (error/anomaly? a))
      (is (= "Object not found" (:cognitect.anomalies/message a)))
      (is (= :storage (:supabase/service a)))
      (is (= {"retry-after" "0"} (:http/headers a)))))
  (testing "falls back to status-derived message"
    (let [a (#'supabase.storage/storage-error-parser 500 nil nil :storage)]
      (is (error/anomaly? a)))))

(deftest storage-honors-retry-after-test
  (let [calls (atom 0)
        events (atom [])
        response (fn []
                   (if (= 1 (swap! calls inc))
                     {:status 503
                      :body "{\"message\":\"try again\"}"
                      :headers {"retry-after" "0"}}
                     {:status 200 :body "[]" :headers {}}))
        t (reify transport/Transport
            (execute [_ _] (response))
            (execute-async [_ _] (CompletableFuture/completedFuture (response))))
        c (assoc (client/make-client base-url api-key
                                     :retries {:max-attempts 2
                                               :initial-delay-ms 1000
                                               :max-delay-ms 1000}
                                     :on-event #(swap! events conj %))
                 :transport t)
        result (storage/list-buckets c)
        retry-event (first (filter #(= :request-retry (:event %)) @events))]
    (is (= 200 (:status result)))
    (is (= 2 @calls))
    (is (= 0 (:delay-ms retry-event)))))

(deftest requests-carry-error-parser-test
  (testing "file + bucket ops install the storage error parser"
    (let [[_ req] (run-with-capture #(storage/list-buckets test-client))]
      (is (fn? (:error-parser req))))
    (let [[_ req] (run-with-capture #(storage/download (valid-storage) "a.png"))]
      (is (fn? (:error-parser req))))))
