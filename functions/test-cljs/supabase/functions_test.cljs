(ns supabase.functions-test
  (:require [cljs.test :refer [deftest is async]]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.transport :as transport]
            [supabase.functions :as fns]))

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

(deftest invoke-json-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "application/json"}
                     :body "{\"message\":\"Hello, world!\"}"}))]
           (-> (fns/invoke (test-client {:transport t}) "hello"
                           {:body {:name "world"}})
               (.then (fn [resp]
                        (is (= 200 (:status resp)))
                        (is (= {:message "Hello, world!"} (:body resp)))
                        (is (= "{\"name\":\"world\"}" (:body @seen)))
                        (is (= "application/json"
                               (get-in @seen [:headers "content-type"])))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-text-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200
                     :headers {"content-type" "text/plain"}
                     :body "pong"}))]
           (-> (fns/invoke (test-client {:transport t}) "ping"
                           {:body "ping"})
               (.then (fn [resp]
                        (is (= "pong" (:body resp)))
                        (is (= "text/plain"
                               (get-in @seen [:headers "content-type"])))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-error-test
  (async done
         (let [t (fake-transport (fn [_] {:status 502 :headers {} :body "{}"}))]
           (-> (fns/invoke (test-client {:transport t}) "boom" {})
               (.then (fn [resp]
                        (is (error/anomaly? resp))
                        (is (= :functions-relay-error (:supabase/code resp)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-byte-array-test
  (async done
         (let [seen (atom nil)
               t (fake-transport
                  (fn [request]
                    (reset! seen request)
                    {:status 200 :headers {} :body (js/Uint8Array. 2)}))]
           (-> (fns/invoke (test-client {:transport t}) "bin"
                           {:response-as :byte-array})
               (.then (fn [resp]
                        (is (instance? js/Uint8Array (:body resp)))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-request-transport-test
  (async done
         (let [client-calls (atom 0)
               request-calls (atom 0)
               client-transport (fake-transport
                                 (fn [_]
                                   (swap! client-calls inc)
                                   {:status 200 :headers {} :body "client"}))
               request-transport (fake-transport
                                  (fn [_]
                                    (swap! request-calls inc)
                                    {:status 200 :headers {} :body "request"}))]
           (-> (fns/invoke (test-client {:transport client-transport}) "x"
                           {:transport request-transport})
               (.then (fn [resp]
                        (is (= "request" (:body resp)))
                        (is (= 0 @client-calls))
                        (is (= 1 @request-calls))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-request-retries-test
  (async done
         (let [calls (atom 0)
               t (fake-transport
                  (fn [_]
                    (if (= 1 (swap! calls inc))
                      {:status 503
                       :headers {"retry-after" "0"}
                       :body "{}"}
                      {:status 200 :headers {} :body "{}"})))]
           (-> (fns/invoke (test-client {:transport t}) "x"
                           {:retries {:max-attempts 2
                                      :initial-delay-ms 0
                                      :max-delay-ms 0}})
               (.then (fn [resp]
                        (is (= 200 (:status resp)))
                        (is (= 2 @calls))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))

(deftest invoke-request-on-event-test
  (async done
         (let [client-events (atom [])
               request-events (atom [])
               t (fake-transport (fn [_] {:status 200 :headers {} :body "{}"}))
               c (test-client {:transport t
                               :on-event #(swap! client-events conj %)})]
           (-> (fns/invoke c "x" {:on-event #(swap! request-events conj %)})
               (.then (fn [resp]
                        (is (= 200 (:status resp)))
                        (is (= #{:request-start :request-end}
                               (set (map :event @request-events))))
                        (is (empty? @client-events))
                        (done)))
               (.catch (fn [e] (is false (str e)) (done)))))))
