(ns supabase.realtime-test
  (:require [cljs.test :refer [deftest is testing async]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.transport :as transport]
            [supabase.realtime :as rt]
            [supabase.realtime.connection :as conn]
            [supabase.realtime.protocol :as proto]))

(def test-client (client/make-client "https://abc.supabase.co" "anon-key"))

(defn recording-transport []
  (let [sent (atom [])
        handlers (atom nil)
        transport (reify conn/Transport
                    (send-text [_ s] (swap! sent conj s) true)
                    (close! [_ _ _] :closed))
        factory (fn [_url _headers hs]
                  (reset! handlers hs)
                  transport)]
    {:factory factory
     :sent sent
     :open (fn [] ((:on-open @handlers)))
     :feed (fn [s] ((:on-text @handlers) s))}))

(defn- with-conn
  "Calls `(f conn rt)` with a recording-transport connection, disconnecting
  after."
  [f]
  (let [rt (recording-transport)
        conn (rt/connect test-client {:transport-factory (:factory rt)
                                      :heartbeat-ms 60000})]
    (try (f conn rt)
         (finally (rt/disconnect conn)))))

(defn- last-sent-frame [rt]
  (proto/parse-frame (last @(:sent rt))))

(defn promise-http-transport
  "Captures the request and returns a resolved Promise response."
  [response]
  (let [captured (atom nil)
        t (reify transport/Transport
            (execute [_ _] nil)
            (execute-async [_ req]
              (reset! captured req)
              (js/Promise.resolve response)))]
    [captured t]))

(deftest connect-test
  (testing "returns a conn map with state and transport"
    (with-conn
      (fn [conn _]
        (is (map? conn))
        (is (some? (:transport @(:state conn)))))))
  (testing "invalid client yields an anomaly"
    (is (error/anomaly? (rt/connect {})))))

(deftest channel-test
  (testing "prefixes the topic"
    (with-conn
      (fn [conn _]
        (is (= "realtime:room:lobby" (:topic (rt/channel conn "room:lobby")))))))
  (testing "rejects invalid conn"
    (is (error/anomaly? (rt/channel {} "t")))))

(deftest subscribe-join-flow-test
  (with-conn
    (fn [conn rt]
      (let [ch (rt/channel conn "room:lobby")
            received (atom [])]
        (rt/on ch :postgres-changes
               {:event :insert :schema "public" :table "users"}
               (fn [payload] (swap! received conj payload)))
        ((:open rt))
        (rt/subscribe ch)
        (testing "sends a phx_join with the binding"
          (let [frame (last-sent-frame rt)]
            (is (= "phx_join" (:event frame)))
            (is (= "realtime:room:lobby" (:topic frame)))
            (is (= [{:event "insert" :schema "public" :table "users"}]
                   (get-in frame [:payload :config :postgres_changes])))))
        (testing "join ack flips the channel to :joined"
          (let [ref (:join-ref (conn/channel-state conn "realtime:room:lobby"))]
            ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                       :event "phx_reply"
                                       :ref ref
                                       :payload {:status "ok"
                                                 :response {:postgres_changes [{:id 7}]}}}))
            (is (= :joined (:state (conn/channel-state conn "realtime:room:lobby"))))))
        (testing "postgres_changes dispatches to the binding callback"
          ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                     :event "postgres_changes"
                                     :payload {:ids [7]
                                               :data {:type "INSERT"
                                                      :record {:id 1}}}}))
          (is (= [{:type "INSERT" :record {:id 1}}] @received)))))))

(deftest broadcast-test
  (with-conn
    (fn [conn rt]
      (let [ch (rt/channel conn "room:lobby")]
        ((:open rt))
        (rt/subscribe ch)
        (let [ref (:join-ref (conn/channel-state conn "realtime:room:lobby"))]
          ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                     :event "phx_reply"
                                     :ref ref
                                     :payload {:status "ok" :response {}}})))
        (rt/broadcast ch "typing" {:user "alice"})
        (let [frame (last-sent-frame rt)]
          (is (= "broadcast" (:event frame)))
          (is (= "typing" (get-in frame [:payload :event])))
          (is (= {:user "alice"} (get-in frame [:payload :payload]))))))))

(deftest subscribe-postgres-changes-options-preserve-explicit-zero-timeout-test
  (with-conn
    (fn [conn rt]
      ((:open rt))
      (let [ch (rt/channel conn "room:lobby")]
        (rt/on ch :postgres-changes
               {:event :insert :schema "public" :table "users"} identity)
        (rt/subscribe ch {:postgres-changes-options {:wait true :timeout 0}}))
      (is (= {:wait true :timeout 0}
             (get-in (last-sent-frame rt)
                     [:payload :config :postgres_changes_options]))))))

(deftest broadcast-http-fallback-opts-test
  (async done
         (let [[captured http-transport]
               (promise-http-transport {:status 200 :body "{}" :headers {}})
               ws (recording-transport)
               ws-calls (atom 0)
               ws-factory (fn [url headers handlers]
                            (swap! ws-calls inc)
                            ((:factory ws) url headers handlers))
               c (rt/connect test-client {:transport-factory ws-factory
                                          :heartbeat-ms 60000
                                          :http-fallback-opts {:timeout 1200
                                                               :transport http-transport}})
               ch (rt/channel c "room:lobby")]
           (-> (rt/broadcast ch "typing" {:user "alice"})
               (.then (fn [result]
                        (is (= ch result))
                        (is (= 1200 (:timeout @captured)))
                        (is (= :post (:method @captured)))
                        (is (= 1 @ws-calls))
                        (is (empty? @(:sent ws)))
                        (rt/disconnect c)
                        (done)))
               (.catch (fn [e]
                         (rt/disconnect c)
                         (is false (str e))
                         (done)))))))

(deftest broadcast-http-fallback-preserves-explicit-zero-timeout-test
  (async done
         (let [[captured http-transport]
               (promise-http-transport {:status 200 :body "{}" :headers {}})
               ws (recording-transport)
               c (rt/connect test-client {:transport-factory (:factory ws)
                                          :heartbeat-ms 60000
                                          :http-fallback-opts {:timeout 0
                                                               :transport http-transport}})
               ch (rt/channel c "room:lobby")]
           (-> (rt/broadcast ch "typing" {:user "alice"})
               (.then (fn [result]
                        (is (= ch result))
                        (is (contains? @captured :timeout))
                        (is (= 0 (:timeout @captured)))
                        (rt/disconnect c)
                        (done)))
               (.catch (fn [e]
                         (rt/disconnect c)
                         (is false (str e))
                         (done)))))))

(deftest broadcast-http-fallback-omits-absent-timeout-test
  (async done
         (let [[captured http-transport]
               (promise-http-transport {:status 200 :body "{}" :headers {}})
               ws (recording-transport)
               c (rt/connect test-client {:transport-factory (:factory ws)
                                          :heartbeat-ms 60000
                                          :http-fallback-opts {:transport http-transport}})
               ch (rt/channel c "room:lobby")]
           (-> (rt/broadcast ch "typing" {:user "alice"})
               (.then (fn [result]
                        (is (= ch result))
                        (is (not (contains? @captured :timeout)))
                        (rt/disconnect c)
                        (done)))
               (.catch (fn [e]
                         (rt/disconnect c)
                         (is false (str e))
                         (done)))))))

(deftest broadcast-http-fallback-disabled-and-ack-test
  (async done
         (let [[disabled-captured disabled-http]
               (promise-http-transport {:status 200 :body "{}" :headers {}})
               disabled-ws (recording-transport)
               disabled-conn (rt/connect test-client
                                         {:transport-factory (:factory disabled-ws)
                                          :heartbeat-ms 60000
                                          :http-fallback? false
                                          :http-fallback-opts {:transport disabled-http}})
               disabled-ch (rt/channel disabled-conn "disabled")
               disabled-result (rt/broadcast disabled-ch "typing" {})
               [ack-captured ack-http]
               (promise-http-transport {:status 200 :body "{}" :headers {}})
               ack-ws (recording-transport)
               ack-conn (rt/connect test-client
                                    {:transport-factory (:factory ack-ws)
                                     :heartbeat-ms 60000
                                     :http-fallback-opts {:transport ack-http}})
               ack-ch (rt/channel ack-conn "ack" {:config {:broadcast {:ack true}}})
               ack-ref (rt/broadcast-with-ack ack-ch "typing" {})]
           (-> (js/Promise.resolve nil)
               (.then (fn [_]
                        (is (= disabled-ch disabled-result))
                        (is (nil? @disabled-captured))
                        (is (= 1 (count (:push-buf
                                         (conn/channel-state disabled-conn "realtime:disabled")))))
                        (is (string? ack-ref))
                        (is (nil? @ack-captured))
                        (is (= 1 (count (:push-buf
                                         (conn/channel-state ack-conn "realtime:ack")))))
                        (rt/disconnect disabled-conn)
                        (rt/disconnect ack-conn)
                        (done)))
               (.catch (fn [e]
                         (rt/disconnect disabled-conn)
                         (rt/disconnect ack-conn)
                         (is false (str e))
                         (done)))))))

(deftest broadcast-replay-test
  (testing "replay passes through on a private channel join"
    (with-conn
      (fn [conn rt]
        (let [ch (rt/channel conn "room:lobby"
                             {:config {:private true
                                       :broadcast {:replay {:since 1700000000000
                                                            :limit 10}}}})]
          ((:open rt))
          (rt/subscribe ch)
          (is (= {:since 1700000000000 :limit 10}
                 (get-in (last-sent-frame rt) [:payload :config :broadcast :replay])))))))
  (testing "replay on a public channel is rejected"
    (with-conn
      (fn [conn _]
        (let [res (rt/channel conn "room:lobby"
                              {:config {:broadcast {:replay {:since 1700000000000}}}})]
          (is (error/anomaly? res))
          (is (= :replay-on-public-channel (:supabase/code res))))))))

(deftest broadcast-with-ack-test
  (async done
         (with-conn
           (fn [conn rt]
             (let [ch (rt/channel conn "room:lobby" {:config {:broadcast {:ack true}}})]
               ((:open rt))
               (rt/subscribe ch)
               (let [ref (:join-ref (conn/channel-state conn "realtime:room:lobby"))]
                 ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                            :event "phx_reply"
                                            :ref ref
                                            :payload {:status "ok" :response {}}})))
               (let [ack (rt/broadcast-with-ack ch "typing" {:user "a"})]
                 ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                            :event "phx_reply"
                                            :ref ack
                                            :payload {:status "ok" :response {}}}))
                 (-> (rt/wait-for-ack ch ack {:timeout-ms 500})
                     (.then (fn [v]
                              (is (= :acknowledged v))
                              (done)))
                     (.catch (fn [e] (is false (str e)) (done))))))))))

(deftest wait-for-ack-timeout-test
  (async done
         (with-conn
           (fn [conn _]
             (let [ch (rt/channel conn "room:lobby")
                   ;; never joined, so the broadcast buffers and the ack never lands
                   ack (rt/broadcast-with-ack ch "typing" {:user "a"})]
               (-> (rt/wait-for-ack ch ack {:timeout-ms 20})
                   (.then (fn [v]
                            (is (error/anomaly? v))
                            (is (= :ack-timeout (:supabase/code v)))
                            (done)))
                   (.catch (fn [e] (is false (str e)) (done)))))))))

(deftest presence-test
  (with-conn
    (fn [conn rt]
      (let [ch (rt/channel conn "room:lobby")
            syncs (atom [])]
        (rt/on ch :presence {:event :sync}
               (fn [payload] (swap! syncs conj payload)))
        (rt/subscribe ch)
        ((:feed rt) (proto/encode {:topic "realtime:room:lobby"
                                   :event "presence_state"
                                   :payload {"u1" {:metas [{:phx_ref "r1"}]}}}))
        (is (= {:u1 {:metas [{:phx_ref "r1"}]}} (rt/presence-state ch)))
        (is (= 1 (count @syncs)))))))

(deftest protocol-roundtrip-test
  (testing "encode/parse-frame round-trips"
    (let [frame {:topic "realtime:x" :event "phx_join" :payload {:config {}} :ref "1"}]
      (is (= frame (proto/parse-frame (proto/encode frame))))))
  (testing "topics get the realtime: prefix"
    (is (= "realtime:a" (proto/realtime-topic "a")))
    (is (= "realtime:a" (proto/realtime-topic "realtime:a")))))

(deftest filters-test
  (is (= "amount=gt.100,status=eq.open"
         (rt/build (-> (rt/gt "amount" 100)
                       (rt/eq "status" "open")))))
  (is (= "status=not.in.(draft,archived)"
         (rt/build (rt/not "status" :in ["draft" "archived"])))))
