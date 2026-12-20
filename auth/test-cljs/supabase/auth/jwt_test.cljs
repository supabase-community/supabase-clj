(ns supabase.auth.jwt-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [supabase.auth.jwt :as jwt]))

(defn- b64url [s]
  (-> (js/btoa s)
      (str/replace "+" "-")
      (str/replace "/" "_")
      (str/replace #"=+$" "")))

(deftest malformed-jwt-json-test
  (let [header (b64url "{\"alg\":\"HS256\",\"typ\":\"JWT\"}")
        payload (b64url "{\"sub\":\"u1\"}")
        signature (b64url "signature")
        malformed-anomaly {:cognitect.anomalies/category :cognitect.anomalies/incorrect
                           :cognitect.anomalies/message "Malformed JWT"
                           :supabase/service :auth}
        cases [["wrong segment count" "only.two"]
               ["malformed header JSON" (str (b64url "not json") "." payload "." signature)]
               ["malformed payload JSON" (str header "." (b64url "not json") "." signature)]
               ["empty header segment" (str "." payload "." signature)]
               ["empty payload segment" (str header ".." signature)]]]
    (doseq [[description token] cases]
      (testing description
        (is (= malformed-anomaly (jwt/decode token)))))))
