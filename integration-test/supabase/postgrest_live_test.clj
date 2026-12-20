(ns supabase.postgrest-live-test
  "Live regression tests for the public PostgREST client.

  These tests are opt-in: they require Docker and run through the root
  `:integration` alias, never through the default `:test` alias."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.transport :as transport]
            [supabase.integration.harness :as harness]
            [supabase.postgrest :as pg]))

(use-fixtures :once harness/with-live-stack)
(use-fixtures :each harness/reset-fixture)

(defn- from-users []
  (pg/from (harness/client) "users"))

(defn- insert-users! [rows]
  (-> (from-users)
      (pg/insert rows)
      pg/execute))

(defn- insert-posts! [rows]
  (-> (pg/from (harness/client) "posts")
      (pg/insert rows)
      pg/execute))

(defn- recording-client [prefer]
  (let [request (atom nil)
        hato (transport/hato-transport)
        recording (reify transport/Transport
                    (execute [_ req]
                      (reset! request req)
                      (transport/execute hato req))
                    (execute-async [_ req]
                      (reset! request req)
                      (transport/execute-async hato req)))]
    {:client (client/make-client (harness/base-url) (harness/api-key)
                                 :global {:headers {"prefer" prefer}}
                                 :transport recording)
     :request #(deref request)}))

(deftest live-single-insert
  (testing "a single map body inserts one row through Hato and PostgREST"
    (let [result (-> (from-users)
                     (pg/insert {:email "single@live.test"
                                 :name "Single"
                                 :tags ["live"]})
                     pg/execute)]
      (is (= 201 (:status result)))
      (is (= 1 (count (:body result))))
      (is (= "single@live.test" (:email (first (:body result)))))
      (is (= "Single" (:name (first (:body result)))))
      (is (= ["live"] (:tags (first (:body result))))))))

(deftest live-bulk-insert-issue-79
  (testing "a vector body is encoded as a JSON array and reaches PostgreSQL"
    (let [rows [{:email "bulk-a@live.test" :name "Bulk A"}
                {:email "bulk-b@live.test" :name "Bulk B"}]
          result (insert-users! rows)]
      (is (= 201 (:status result)))
      (is (= 2 (count (:body result))))
      (is (= #{"bulk-a@live.test" "bulk-b@live.test"}
             (set (map :email (:body result))))
          "the representation returns both inserted rows")
      (let [selected (-> (from-users)
                         (pg/select [:email] {:returning true})
                         (pg/order "email" {:asc true})
                         (pg/execute))]
        (is (= 200 (:status selected)))
        (is (= ["bulk-a@live.test" "bulk-b@live.test"]
               (mapv :email (:body selected)))
            "both vector-body rows persist")))))

(deftest live-upsert-conflict
  (testing "upsert merges on the users.email unique key"
    (let [inserted (-> (from-users)
                       (pg/insert {:email "upsert@live.test"
                                   :name "Before"
                                   :tags ["one"]})
                       pg/execute)
          upserted (-> (from-users)
                       (pg/upsert {:email "upsert@live.test"
                                   :name "After"
                                   :tags ["one" "two"]}
                                  {:on-conflict "email"})
                       pg/execute)
          selected (-> (from-users)
                       (pg/select [:email :name :tags] {:returning true})
                       (pg/eq "email" "upsert@live.test")
                       (pg/execute))]
      (is (= 201 (:status inserted)))
      (is (= 200 (:status upserted)))
      (is (= 1 (count (:body upserted))))
      (is (= "After" (:name (first (:body upserted)))))
      (is (= 200 (:status selected)))
      (is (= [{:email "upsert@live.test"
               :name "After"
               :tags ["one" "two"]}]
             (:body selected))))))

(deftest live-filtered-update-and-delete
  (testing "filters target exactly one mutation and the changes persist"
    (let [seeded (insert-users! [{:email "a@live.test" :name "A"}
                                 {:email "b@live.test" :name "B"}
                                 {:email "c@live.test" :name "C"}])]
      (is (= 201 (:status seeded)))
      (is (= 3 (count (:body seeded))))

      (let [updated (-> (from-users)
                        (pg/eq "email" "b@live.test")
                        (pg/update {:name "B Updated"})
                        pg/execute)
            selected (-> (from-users)
                         (pg/select [:email :name] {:returning true})
                         (pg/order "email" {:asc true})
                         (pg/execute))]
        (is (= 200 (:status updated)))
        (is (= 1 (count (:body updated))))
        (is (= "B Updated" (:name (first (:body updated)))))
        (is (= [{:email "a@live.test" :name "A"}
                {:email "b@live.test" :name "B Updated"}
                {:email "c@live.test" :name "C"}]
               (:body selected))))

      (let [deleted (-> (from-users)
                        (pg/eq "email" "b@live.test")
                        (pg/delete)
                        pg/execute)
            selected (-> (from-users)
                         (pg/select [:email :name] {:returning true})
                         (pg/order "email" {:asc true})
                         (pg/execute))]
        (is (= 200 (:status deleted)))
        (is (= 1 (count (:body deleted))))
        (is (= "b@live.test" (:email (first (:body deleted)))))
        (is (= [{:email "a@live.test" :name "A"}
                {:email "c@live.test" :name "C"}]
               (:body selected)))))))

(deftest live-returning-and-count
  (testing "return=representation returns rows and count=exact returns the total"
    (let [seeded (insert-users! [{:email "one@live.test" :name "One"}
                                 {:email "two@live.test" :name "Two"}
                                 {:email "three@live.test" :name "Three"}])]
      (is (= 201 (:status seeded)))

      (let [returned (-> (from-users)
                         (pg/select [:id :email] {:returning true
                                                  :count :exact})
                         (pg/order "email" {:asc true})
                         pg/execute)
            counted (-> (from-users)
                        (pg/select [:id] {:count :exact})
                        pg/execute)]
        (is (= 200 (:status returned)))
        (is (= 3 (count (:body returned))))
        (is (= 3 (harness/content-total returned)))
        (is (= 200 (:status counted)))
        (is (= 3 (harness/content-total counted))
            "HEAD plus count=exact reports the matching row count without loading bodies")))))

(deftest live-ordering-and-pagination
  (testing "order and range are composed into one deterministic page"
    (let [seeded (insert-users! [{:email "e@live.test" :name "E"}
                                 {:email "a@live.test" :name "A"}
                                 {:email "d@live.test" :name "D"}
                                 {:email "b@live.test" :name "B"}
                                 {:email "c@live.test" :name "C"}])]
      (is (= 201 (:status seeded)))
      (let [page (-> (from-users)
                     (pg/select [:email] {:returning true})
                     (pg/order "email" {:asc true})
                     (pg/range 1 3)
                     pg/execute)]
        (is (= 206 (:status page)))
        (is (= "1-3/5" (harness/response-header page "content-range")))
        (is (= ["b@live.test" "c@live.test" "d@live.test"]
               (mapv :email (:body page))))
        (is (= 3 (count (:body page))))))))

(deftest live-rpc-get-and-post
  (testing "the stable RPC function is callable as both GET and POST"
    (let [get-result (-> (pg/rpc (harness/client) "rpc_echo" {:input "GET"} {:get true})
                         pg/execute)
          post-result (-> (pg/rpc (harness/client) "rpc_echo" {:input "POST"})
                          pg/execute)]
      (is (= 200 (:status get-result)))
      (is (= [{:value "GET"}] (:body get-result)))
      (is (= 200 (:status post-result)))
      (is (= [{:value "POST"}] (:body post-result))))))

(deftest live-embeds
  (let [users (:body (insert-users! [{:email "alice@live.test" :name "Alice"}
                                     {:email "bob@live.test" :name "Bob"}]))
        alice (first (filter #(= "alice@live.test" (:email %)) users))
        _ (insert-posts! [{:user_id (:id alice) :title "Embedded"}])]
    (testing "alias, explicit left, and a relationship hint shape child rows"
      (let [result (-> (from-users)
                       (pg/select [:email
                                   (pg/embed "posts" [:id :title]
                                             {:as "authored"
                                              :hint "user_id"
                                              :left true})]
                                  {:returning true})
                       (pg/order "email" {:asc true})
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= [{:email "alice@live.test"
                 :authored [{:id (:id alice) :title "Embedded"}]}
                {:email "bob@live.test"
                 :authored []}]
               (:body result)))))
    (testing "!inner drops parents without a related row"
      (let [result (-> (from-users)
                       (pg/select [:email
                                   (pg/embed "posts" [:title]
                                             {:hint "user_id"
                                              :inner true})]
                                  {:returning true})
                       (pg/order "email" {:asc true})
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= [{:email "alice@live.test"
                 :posts [{:title "Embedded"}]}]
               (:body result)))))))

(deftest live-single-and-maybe-single
  (let [users (:body (insert-users! [{:email "alice@live.test" :name "Alice"}
                                     {:email "bob@live.test" :name "Bob"}]))
        alice (first (filter #(= "alice@live.test" (:email %)) users))]
    (testing "single returns exactly one object"
      (let [result (-> (from-users)
                       (pg/select [:email] {:returning true})
                       (pg/eq "email" "alice@live.test")
                       (pg/single)
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= {:email "alice@live.test"} (:body result)))))
    (testing "single reports zero rows as PGRST116"
      (let [result (-> (from-users)
                       (pg/select [:email] {:returning true})
                       (pg/eq "email" "missing@live.test")
                       (pg/single)
                       pg/execute)]
        (is (error/anomaly? result))
        (is (= 406 (:http/status result)))
        (is (= "PGRST116" (:postgrest/code result)))
        (is (= :cognitect.anomalies/not-found
               (:cognitect.anomalies/category result)))))
    (testing "single reports multiple rows as PGRST116"
      (let [result (-> (from-users)
                       (pg/select [:email] {:returning true})
                       (pg/single)
                       pg/execute)]
        (is (error/anomaly? result))
        (is (= 406 (:http/status result)))
        (is (= "PGRST116" (:postgrest/code result)))
        (is (= :cognitect.anomalies/not-found
               (:cognitect.anomalies/category result)))))
    (testing "maybe-single tolerates zero rows on GET"
      (let [result (-> (from-users)
                       (pg/select [:email] {:returning true})
                       (pg/eq "email" "missing@live.test")
                       (pg/maybe-single)
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= [] (:body result)))))
    (testing "maybe-single returns a one-row GET result without PGRST116"
      (let [result (-> (from-users)
                       (pg/select [:email] {:returning true})
                       (pg/eq "email" (:email alice))
                       (pg/maybe-single)
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= ["alice@live.test"] (mapv :email (:body result))))))
    (testing "maybe-single keeps single-object cardinality for mutations"
      (let [result (-> (from-users)
                       (pg/insert [{:email "maybe-a@live.test" :name "Maybe A"}
                                   {:email "maybe-b@live.test" :name "Maybe B"}])
                       (pg/maybe-single)
                       pg/execute)]
        (is (error/anomaly? result))
        (is (= 406 (:http/status result)))
        (is (= "PGRST116" (:postgrest/code result)))
        (is (= :cognitect.anomalies/not-found
               (:cognitect.anomalies/category result)))))))

(deftest live-postgrest-anomaly-enrichment
  (insert-users! [{:email "anomaly@live.test" :name "Anomaly"}])
  (let [result (-> (from-users)
                   (pg/select [:email] {:returning true})
                   (pg/eq "email" "missing@live.test")
                   (pg/single)
                   pg/execute)]
    (is (error/anomaly? result))
    (is (= :postgrest (:supabase/service result)))
    (is (= :database-error (:supabase/code result)))
    (is (= 406 (:http/status result)))
    (is (= "PGRST116" (:postgrest/code result)))
    (is (= :cognitect.anomalies/not-found
           (:cognitect.anomalies/category result)))
    (is (string? (:postgrest/message result)))
    (is (string? (:postgrest/details result)))
    (is (map? (:http/body result)))))

(deftest live-rpc-prefer
  (testing "RPC preserves unrelated preferences and replaces count"
    (let [{:keys [client request]} (recording-client "timezone=UTC, count=planned")
          result (-> (pg/rpc client "rpc_echo" {:input "GET"} {:get true :count :exact})
                     pg/execute)]
      (is (= 200 (:status result)))
      (is (= [{:value "GET"}] (:body result)))
      (is (= "timezone=UTC, count=exact"
             (get-in (request) [:headers "prefer"])))))
  (testing "RPC POST preserves the client preference"
    (let [{:keys [client request]} (recording-client "return=minimal")
          result (-> (pg/rpc client "rpc_echo" {:input "POST"})
                     pg/execute)]
      (is (= 200 (:status result)))
      (is (= "return=minimal"
             (get-in (request) [:headers "prefer"]))))))

(deftest live-max-affected
  (let [seeded (insert-users! [{:email "max-a@live.test" :name "A"}
                               {:email "max-b@live.test" :name "B"}
                               {:email "max-c@live.test" :name "C"}])]
    (is (= 201 (:status seeded)))
    (testing "an update within the limit succeeds"
      (let [result (-> (from-users)
                       (pg/within "email" ["max-a@live.test" "max-b@live.test"])
                       (pg/update {:name "Updated"})
                       (pg/max-affected 2)
                       pg/execute)]
        (is (= 200 (:status result)))
        (is (= #{"max-a@live.test" "max-b@live.test"}
               (set (map :email (:body result)))))
        (is (= 2 (harness/content-total result)))))
    (testing "an update over the limit is rejected and leaves rows unchanged"
      (let [rejected (-> (from-users)
                         (pg/update {:name "Rejected"})
                         (pg/max-affected 1)
                         pg/execute)
            selected (-> (from-users)
                         (pg/select [:email :name] {:returning true})
                         (pg/order "email" {:asc true})
                         pg/execute)]
        (is (error/anomaly? rejected))
        (is (= :postgrest (:supabase/service rejected)))
        (is (= 400 (:http/status rejected)))
        (is (= :cognitect.anomalies/incorrect
               (:cognitect.anomalies/category rejected)))
        (is (string? (:postgrest/code rejected)))
        (is (string? (:postgrest/message rejected)))
        (is (= [["max-a@live.test" "Updated"]
                ["max-b@live.test" "Updated"]
                ["max-c@live.test" "C"]]
               (mapv (juxt :email :name) (:body selected))))))))
