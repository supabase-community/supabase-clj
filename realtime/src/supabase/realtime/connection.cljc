(ns supabase.realtime.connection
  "WebSocket connection lifecycle for Supabase Realtime.

  Holds a single WebSocket per `connect` call — hato-backed on the JVM,
  `js/WebSocket` on ClojureScript. State lives in one atom; mutation goes
  through `swap!`; user callbacks run outside the swap to avoid running
  user code under contention.

  The `Transport` protocol is the test seam — tests substitute a recording
  transport (see `realtime_test`) without redefining the platform socket.

  Platform notes: browsers cannot set headers on the WebSocket upgrade, so
  on ClojureScript the `Authorization` header is skipped (the `apikey`
  query param and the `access_token` join payload carry auth instead), and
  timers use `js/setInterval`/`js/setTimeout` in place of JVM executors."
  (:require [clojure.string :as str]
            #?@(:clj [[hato.websocket :as ws]])
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.realtime.protocol :as proto])
  #?(:clj (:import (java.util.concurrent Executors ScheduledExecutorService TimeUnit))))

(def ^:private client-name "supabase-clj-realtime")
(def ^:private version "1.7.0") ;; #x-release-please-version

;; ---------------------------------------------------------------------------
;; Transport protocol
;; ---------------------------------------------------------------------------

(defprotocol Transport
  (send-text [this text]
    "Sends `text` as a single text frame. Returns truthy on success or
     throws/returns an exception object on failure.")
  (close! [this code reason]
    "Initiates an orderly close of the underlying connection."))

;; ---------------------------------------------------------------------------
;; URL
;; ---------------------------------------------------------------------------

(defn- http->ws [url]
  (-> url
      (str/replace-first #"^http://" "ws://")
      (str/replace-first #"^https://" "wss://")))

(defn build-ws-url
  "Returns the full Realtime WebSocket URL for `client` with `params`
  (default: `apikey` + `vsn`) merged into the query string."
  ([client] (build-ws-url client {}))
  ([client extra-params]
   (let [base (str (http->ws (:realtime-url client)) "/websocket")
         params (merge {"apikey" (:api-key client) "vsn" "1.0.0"} extra-params)
         qs (->> params
                 (map (fn [[k v]] (str (name k) "=" v)))
                 (str/join "&"))]
     (str base "?" qs))))

;; ---------------------------------------------------------------------------
;; Token resolution + headers
;; ---------------------------------------------------------------------------

(defn- resolve-token*
  "Calls `access-token-fn` (guarding exceptions); returns the string result
  or nil."
  [access-token-fn]
  (when access-token-fn
    (try (let [v (access-token-fn)]
           (when (string? v) v))
         (catch #?(:clj Throwable :cljs :default) _ nil))))

(defn resolve-token
  "Resolves the bearer token for `conn`: the `:access-token-fn` result when
  supplied and successful, then the last token set via `set-auth` (cleared
  on sign-out), then the client's `:access-token`, then `:api-key`."
  [conn]
  (or (resolve-token* (:access-token-fn conn))
      (:auth-token @(:state conn))
      (:access-token (:client conn))
      (:api-key (:client conn))))

(defn set-auth-token!
  "Records `token` as the connection's current auth token (nil clears it,
  e.g. on sign-out). Later channel joins and reconnect rejoins resolve the
  token via `resolve-token`, so a cleared token no longer leaks into join
  payloads. Mirrors realtime-js updating the join payload on auth change."
  [conn token]
  (swap! (:state conn) assoc :auth-token token)
  nil)

(defn- upgrade-headers
  "Builds WS upgrade headers for `conn`. Called per dial attempt so a
  refreshed `:access-token-fn` result is picked up on reconnect."
  [#?(:clj conn :cljs _conn)]
  #?(:clj {"Authorization" (str "Bearer " (resolve-token conn))
           "X-Client-Info" (client/format-client-info
                            (:client-info (:client conn)))}
     :cljs {}))

;; ---------------------------------------------------------------------------
;; Platform Transport impls
;; ---------------------------------------------------------------------------

#?(:clj
   (do
     (defn- buffering-on-message
       "Wraps `dispatch` with logic to reassemble partial text frames."
       [dispatch]
       (let [buf (StringBuilder.)]
         (fn [_ws data last?]
           (.append buf (str data))
           (when last?
             (let [text (.toString buf)]
               (.setLength buf 0)
               (try (dispatch text)
                    (catch #?(:clj Throwable :cljs :default) t
                      (dispatch ::error t))))))))

     (defn ws-transport
       "Opens a hato WebSocket to `url` with the given upgrade `headers` and
       `handlers` map. Returns a reified `Transport`. JVM only.

       `handlers` keys:
         :on-open    (fn [])
         :on-text    (fn [text])
         :on-close   (fn [code reason])
         :on-error   (fn [throwable])

       Partial text frames are buffered until `last?` is true."
       [url headers handlers]
       (let [{:keys [on-open on-text on-close on-error]} handlers
             socket @(ws/websocket url
                                   {:headers headers
                                    :on-open    (fn [_ws] (when on-open (on-open)))
                                    :on-message (buffering-on-message
                                                 (fn [text]
                                                   (when on-text (on-text text))))
                                    :on-close   (fn [_ws code reason]
                                                  (when on-close (on-close code reason)))
                                    :on-error   (fn [_ws err]
                                                  (when on-error (on-error err)))})]
         (reify Transport
           (send-text [_ text] (ws/send! socket text) true)
           (close! [_ code reason] (ws/close! socket (or code 1000) (or reason ""))))))))

#?(:cljs
   (defn ws-transport
     "Opens a `js/WebSocket` to `url` with the given `handlers` map and
     returns a reified `Transport`. ClojureScript only.

     `headers` is ignored: the browser WebSocket API cannot set upgrade
     headers. Auth still reaches the server via the `apikey` query param
     and the `access_token` join payload.

     Works in browsers and in Node.js >= 22 (global `WebSocket`). Messages
     arrive as whole text frames, so no reassembly is needed."
     [url _headers handlers]
     (let [{:keys [on-open on-text on-close on-error]} handlers
           socket (js/WebSocket. url)]
       (set! (.-onopen socket) (fn [_] (when on-open (on-open))))
       (set! (.-onmessage socket) (fn [e] (when on-text (on-text (.-data e)))))
       (set! (.-onclose socket) (fn [e]
                                  (when on-close (on-close (.-code e) (.-reason e)))))
       (set! (.-onerror socket) (fn [e]
                                  (when on-error (on-error (js/Error. "WebSocket error" #js {:cause e})))))
       (reify Transport
         (send-text [_ text] (.send socket text) true)
         (close! [_ code reason] (.close socket (or code 1000) (or reason "")))))))

;; ---------------------------------------------------------------------------
;; State helpers
;; ---------------------------------------------------------------------------

(defn- initial-state []
  {:status   :connecting
   :ref-seq  0
   :channels {}
   :send-buf []
   :transport nil
   :auth-token nil
   :reconnect-attempts 0
   :closing? false})

(defn- new-ref [state-atom]
  (-> (swap! state-atom update :ref-seq inc) :ref-seq str))

(defn- open? [state-atom]
  (= :open (:status @state-atom)))

(defn- transport
  "Current transport for `conn`. Lives in the state atom so a reconnect can
  swap it without invalidating channel maps holding `conn`."
  [conn]
  (:transport @(:state conn)))

;; ---------------------------------------------------------------------------
;; Send + buffering
;; ---------------------------------------------------------------------------

(defn enqueue!
  "Buffers a frame if the socket isn't open yet, otherwise sends it now.
  Returns true on send, false on buffer."
  [conn frame]
  (let [text (proto/encode frame)]
    (if (open? (:state conn))
      (do (send-text (transport conn) text) true)
      (do (swap! (:state conn) update :send-buf conj text) false))))

(defn- flush-send-buf! [conn]
  (let [[old _] (swap-vals! (:state conn) assoc :send-buf [])]
    (doseq [text (:send-buf old)]
      (try (send-text (transport conn) text)
           (catch #?(:clj Throwable :cljs :default) t
             (when-let [f (:on-error conn)] (f (error/from-exception t :realtime))))))))

;; ---------------------------------------------------------------------------
;; Channel-state helpers
;; ---------------------------------------------------------------------------

(defn channel-state
  "Reads the current channel-state map for `topic`, or nil."
  [conn topic]
  (get-in @(:state conn) [:channels topic]))

(defn upsert-channel!
  "Initializes channel-state for `topic` if absent. Returns the updated
  channel-state."
  [conn topic config]
  (let [s (swap! (:state conn) update-in [:channels topic]
                 (fn [cs]
                   (or cs {:topic topic
                           :state :idle
                           :config config
                           :join-ref nil
                           :bindings []
                           :presence {}
                           :push-buf []
                           :pending-acks {}})))]
    (get-in s [:channels topic])))

(defn update-channel!
  "Applies `f` (with extra `args`) to the channel-state at `topic`. Returns
  the new channel-state, or nil if the topic isn't tracked."
  [conn topic f & args]
  (let [s (swap! (:state conn) update-in [:channels topic]
                 (fn [cs] (when cs (apply f cs args))))]
    (get-in s [:channels topic])))

(defn add-binding!
  "Appends a binding to channel `topic`. Returns the new channel-state or nil."
  [conn topic binding]
  (update-channel! conn topic update :bindings (fnil conj []) binding))

(defn remove-channel!
  "Drops `topic` from the channels map."
  [conn topic]
  (swap! (:state conn) update :channels dissoc topic)
  nil)

;; ---------------------------------------------------------------------------
;; Inbound frame dispatch
;; ---------------------------------------------------------------------------

(defn- safe-call [f & args]
  (try (apply f args)
       (catch #?(:clj Throwable :cljs :default) _ nil)))

(defn- handle-join-reply
  "Server ack of a `phx_join`: flip channel to :joined, capture
  server-assigned postgres_changes ids, flush push-buf."
  [conn frame]
  (let [topic (:topic frame)
        payload (:payload frame)
        response (:response payload)
        pg-ids (mapv :id (:postgres_changes response))
        cs (update-channel! conn topic
                            (fn [cs]
                              (let [assigned (atom 0)
                                    bindings (mapv (fn [b]
                                                     (if (= :postgres-changes (:type b))
                                                       (let [idx @assigned]
                                                         (swap! assigned inc)
                                                         (if (< idx (count pg-ids))
                                                           (assoc b :server-id (nth pg-ids idx))
                                                           b))
                                                       b))
                                                   (:bindings cs))]
                                (assoc cs :state :joined :bindings bindings))))]
    (when cs
      ;; flush push buffer
      (let [[old _] (swap-vals! (:state conn)
                                update-in [:channels topic :push-buf]
                                (constantly []))
            pushes (get-in old [:channels topic :push-buf])]
        (doseq [text pushes]
          (try (send-text (transport conn) text)
               (catch #?(:clj Throwable :cljs :default) t
                 (when-let [f (:on-error conn)]
                   (f (error/from-exception t :realtime)))))))
      cs)))

(defn- handle-join-error
  [conn frame]
  (let [topic (:topic frame)
        payload (:payload frame)]
    (update-channel! conn topic assoc :state :errored)
    (when-let [f (:on-error conn)]
      (f (error/anomaly :cognitect.anomalies/fault
                        {:cognitect.anomalies/message "Channel join failed"
                         :supabase/service :realtime
                         :supabase/code :join-failed
                         :realtime/topic topic
                         :realtime/payload payload})))))

(defn- deliver-ack!
  "Delivers `:acknowledged` to a pending-ack slot: a JVM `promise`, or a
  `{:promise :resolve}` map on ClojureScript (see
  `supabase.realtime/broadcast-with-ack`)."
  [slot v]
  #?(:clj  (deliver slot v)
     :cljs ((:resolve slot) v)))

(defn- handle-ack-reply
  "Server ack for a `broadcast-with-ack` frame: the reply ref carries the
  `ack:`-prefixed ref we sent. Delivers the pending slot on status ok —
  the entry stays until `wait-for-ack` collects it (ack may land first)."
  [conn frame]
  (when (= "ok" (get-in frame [:payload :status]))
    (let [topic (:topic frame)
          ref (:ref frame)
          slot (get-in @(:state conn) [:channels topic :pending-acks ref])]
      (when slot (deliver-ack! slot :acknowledged))))
  nil)

(defn- handle-phx-reply [conn frame]
  (let [payload (:payload frame)
        status (:status payload)
        topic (:topic frame)
        ref (:ref frame)
        cs (channel-state conn topic)]
    (cond
      ;; broadcast ack — ref carries our "ack:"-prefixed ref
      (and (string? ref) (str/starts-with? ref "ack:"))
      (handle-ack-reply conn frame)

      ;; reply to a phx_join we sent
      (and cs (= :joining (:state cs)) (= "ok" status))
      (handle-join-reply conn frame)

      (and cs (= :joining (:state cs)))
      (handle-join-error conn frame)

      ;; reply to a phx_leave
      (and cs (= :leaving (:state cs)))
      (do (remove-channel! conn topic) nil)

      :else nil)))

(defn- dispatch-binding-callbacks
  "Invokes every binding callback whose filter matches `predicate-fn`."
  [bindings binding-type predicate-fn payload]
  (doseq [b bindings
          :when (and (= binding-type (:type b))
                     (predicate-fn b))]
    (when-let [cb (:callback b)]
      (safe-call cb payload))))

(defn- handle-postgres-changes [conn frame]
  (let [topic (:topic frame)
        payload (:payload frame)
        ids (set (get-in payload [:ids]))
        data (:data payload)
        bindings (:bindings (channel-state conn topic))]
    (dispatch-binding-callbacks
     bindings :postgres-changes
     (fn [b]
       (or (empty? ids)
           (contains? ids (:server-id b))))
     data)))

(defn- handle-broadcast [conn frame]
  (let [topic (:topic frame)
        inner (:payload frame)
        event (:event inner)
        ;; replayed broadcasts (channel joined with `broadcast.replay`)
        ;; carry the server's `meta` map (`{:replayed bool ...}`); attach
        ;; it to the dispatched payload — mirroring realtime-js exposing
        ;; `meta.replayed` — instead of dropping it with the frame wrapper.
        ;; Only map payloads can carry the extra key: broadcast payloads
        ;; are arbitrary JSON and may be scalars/vectors.
        inner-payload (cond-> (:payload inner)
                        (and (:meta inner) (map? (:payload inner)))
                        (assoc :meta (:meta inner)))
        bindings (:bindings (channel-state conn topic))]
    (dispatch-binding-callbacks
     bindings :broadcast
     (fn [b]
       (let [pattern (get-in b [:filter :event])]
         (or (= "*" pattern) (= event pattern))))
     inner-payload)))

(defn- presence-event-binding-match? [event b]
  (let [pattern (get-in b [:filter :event])]
    (or (= :sync pattern) (= pattern event))))

(defn- handle-presence-state [conn frame]
  (let [topic (:topic frame)
        payload (:payload frame)
        bindings (:bindings (channel-state conn topic))]
    (update-channel! conn topic assoc :presence payload)
    (dispatch-binding-callbacks
     bindings :presence
     (partial presence-event-binding-match? :sync)
     payload)))

(defn- merge-presence-joins
  "Merges `joins` into `presence` per key: the join's metas win, and current
  metas whose `:phx_ref` is not replaced are kept (phoenix
  `Presence.syncDiff` join semantics)."
  [presence joins]
  (reduce-kv
   (fn [state k new-presence]
     (let [current (get state k)
           new-metas (vec (:metas new-presence))
           metas (if current
                   (let [joined-refs (set (map :phx_ref new-metas))
                         kept (remove #(contains? joined-refs (:phx_ref %))
                                      (:metas current))]
                     (into (vec kept) new-metas))
                   new-metas)]
       (assoc state k (assoc new-presence :metas metas))))
   presence
   joins))

(defn- merge-presence-leaves
  "Removes metas whose `:phx_ref` appears in `leaves`; drops keys left with
  no metas (phoenix `Presence.syncDiff` leave semantics)."
  [presence leaves]
  (reduce-kv
   (fn [state k left]
     (if-let [current (get state k)]
       (let [refs (set (map :phx_ref (:metas left)))
             remaining (vec (remove #(contains? refs (:phx_ref %))
                                    (:metas current)))]
         (if (empty? remaining)
           (dissoc state k)
           (assoc state k (assoc current :metas remaining))))
       state))
   presence
   leaves))

(defn- merge-presence-diff
  "Applies a presence diff to the stored state, matching metas by their
  `:phx_ref` so one device's join/leave never disturbs the others."
  [presence joins leaves]
  (-> presence
      (merge-presence-joins joins)
      (merge-presence-leaves leaves)))

(defn- handle-presence-diff [conn frame]
  (let [topic (:topic frame)
        payload (:payload frame)
        joins (:joins payload)
        leaves (:leaves payload)
        bindings (:bindings (channel-state conn topic))]
    (update-channel! conn topic update :presence merge-presence-diff joins leaves)
    (when (seq joins)
      (dispatch-binding-callbacks
       bindings :presence
       (partial presence-event-binding-match? :join)
       joins))
    (when (seq leaves)
      (dispatch-binding-callbacks
       bindings :presence
       (partial presence-event-binding-match? :leave)
       leaves))))

(defn- handle-phx-error [conn frame]
  (let [topic (:topic frame)]
    (update-channel! conn topic assoc :state :errored)
    (when-let [f (:on-error conn)]
      (f (error/anomaly :cognitect.anomalies/fault
                        {:cognitect.anomalies/message "Channel error"
                         :supabase/service :realtime
                         :supabase/code :channel-error
                         :realtime/topic topic
                         :realtime/payload (:payload frame)})))))

(defn- handle-phx-close [conn frame]
  (remove-channel! conn (:topic frame)))

(defn dispatch-frame
  "Routes a decoded inbound `frame` to the matching state-update + user
  callbacks. Pure mechanism; user callbacks run after state updates."
  [conn frame]
  (case (proto/event-kind frame)
    :heartbeat-reply nil
    :phx-reply       (handle-phx-reply conn frame)
    :phx-error       (handle-phx-error conn frame)
    :phx-close       (handle-phx-close conn frame)
    :postgres-changes (handle-postgres-changes conn frame)
    :broadcast       (handle-broadcast conn frame)
    :presence-state  (handle-presence-state conn frame)
    :presence-diff   (handle-presence-diff conn frame)
    :system          nil
    :unknown         nil))

;; ---------------------------------------------------------------------------
;; Heartbeat
;; ---------------------------------------------------------------------------

(defn- start-heartbeat!
  "Starts the heartbeat timer. Returns a platform handle: a
  `ScheduledExecutorService` on the JVM, a `js/setInterval` id on
  ClojureScript. [[stop-timer!]] shuts either down."
  [conn interval-ms]
  (let [tick (fn []
               (try
                 (when (open? (:state conn))
                   (let [ref (new-ref (:state conn))
                         frame (proto/heartbeat-frame ref)]
                     (send-text (transport conn) (proto/encode frame))))
                 (catch #?(:clj Throwable :cljs :default) t
                   (when-let [f (:on-error conn)]
                     (f (error/from-exception t :realtime))))))]
    #?(:clj  (let [exec (Executors/newSingleThreadScheduledExecutor
                         (reify java.util.concurrent.ThreadFactory
                           (newThread [_ r]
                             (doto (Thread. r "supabase-realtime-heartbeat")
                               (.setDaemon true)))))]
               (.scheduleAtFixedRate exec tick interval-ms interval-ms TimeUnit/MILLISECONDS)
               exec)
       :cljs (js/setInterval tick interval-ms))))

(defn- stop-timer!
  "Stops a timer handle returned by [[start-heartbeat!]] or a reconnect
  timeout id (ClojureScript)."
  [handle]
  #?(:clj  (when-let [^ScheduledExecutorService exec handle]
             (.shutdownNow exec))
     :cljs (when handle
             (js/clearInterval handle)
             (js/clearTimeout handle))))

;; ---------------------------------------------------------------------------
;; Reconnect
;; ---------------------------------------------------------------------------

(def ^:private max-backoff-ms 10000)

(defn default-reconnect-after-ms
  "Default backoff: `min(10s, 2s^tries)` — 2s, 4s, 8s, then 10s cap.
  Matches realtime-ex."
  [tries]
  (min max-backoff-ms (long #?(:clj (Math/pow 2000 (max 1 tries))
                               :cljs (js/Math.pow 2000 (max 1 tries))))))

(defn- mark-channels-disconnected!
  "Flips every :joined/:joining channel back to :idle, keeping `:join-ref`
  as the 'was subscribed' marker for rejoin."
  [conn]
  (swap! (:state conn) update :channels
         (fn [channels]
           (into {} (map (fn [[topic cs]]
                           [topic (if (#{:joined :joining} (:state cs))
                                    (assoc cs :state :idle)
                                    cs)]))
                 channels))))

(defn- rejoin-channels!
  "Re-subscribes every channel that was joined before the drop (non-nil
  `:join-ref`, not leaving): fresh `phx_join` with stored config + bindings."
  [conn]
  (let [to-rejoin (filter (fn [[_ cs]]
                            (and (:join-ref cs) (#{:idle :errored} (:state cs))))
                          (:channels @(:state conn)))]
    (when (seq to-rejoin)
      (let [token (resolve-token conn)]
        (doseq [[topic cs] to-rejoin]
          (let [ref (new-ref (:state conn))
                frame (proto/join-frame ref topic (:config cs) (:bindings cs)
                                        token (:postgres-changes-options cs))]
            (update-channel! conn topic assoc :state :joining :join-ref ref)
            (enqueue! conn frame)))))))

(declare schedule-reconnect!)

(defn- attempt-reconnect!
  "Opens a fresh transport via the stored factory. Failure reschedules.
  Upgrade headers are rebuilt per attempt so a refreshed token is used."
  [conn]
  (when-not (:closing? @(:state conn))
    (swap! (:state conn) update :reconnect-attempts inc)
    (try
      (let [t ((:transport-factory conn) (:url conn) (upgrade-headers conn) (:handlers conn))]
        (swap! (:state conn) assoc :transport t :status :connecting))
      (catch #?(:clj Throwable :cljs :default) t
        (when-let [f (:on-error conn)]
          (f (error/from-exception t :realtime)))
        (schedule-reconnect! conn)))))

(defn- schedule-reconnect!
  "Schedules the next reconnect attempt, or gives up with :errored when
  `:max-reconnect-attempts` is exhausted."
  [conn]
  (let [{:keys [reconnect-attempts closing?]} @(:state conn)
        max-attempts (:max-reconnect-attempts conn)]
    (cond
      closing? nil

      (and max-attempts (>= reconnect-attempts max-attempts))
      (do (swap! (:state conn) assoc :status :errored)
          (when-let [f (:on-error conn)]
            (f (error/anomaly :cognitect.anomalies/fault
                              {:cognitect.anomalies/message "Realtime reconnect attempts exhausted"
                               :supabase/service :realtime
                               :supabase/code :reconnect-exhausted
                               :realtime/attempts reconnect-attempts}))))

      :else
      (let [delay ((:reconnect-after-ms conn) (inc reconnect-attempts))]
        (swap! (:state conn) assoc :status :reconnecting)
        #?(:clj  (.schedule ^ScheduledExecutorService (:reconnect-exec conn)
                            ^Runnable (fn [] (attempt-reconnect! conn))
                            delay TimeUnit/MILLISECONDS)
           :cljs (let [id (js/setTimeout (fn [] (attempt-reconnect! conn)) delay)]
                   (swap! (:state conn) assoc :reconnect-timer id)))
        nil))))

;; ---------------------------------------------------------------------------
;; connect / disconnect
;; ---------------------------------------------------------------------------

(defn- on-text-handler [conn-promise]
  (fn [text]
    (when-let [conn @conn-promise]
      (let [frame (try (proto/parse-frame text)
                       (catch #?(:clj Throwable :cljs :default) t
                         (when-let [f (:on-error conn)]
                           (f (error/from-exception t :realtime)))
                         nil))]
        (when frame
          (dispatch-frame conn frame))))))

(defn- on-open-handler [conn-promise]
  (fn []
    (when-let [conn @conn-promise]
      (swap! (:state conn) assoc :status :open :reconnect-attempts 0)
      (flush-send-buf! conn)
      (rejoin-channels! conn))))

(defn- on-close-handler [conn-promise]
  (fn [_code _reason]
    (when-let [conn @conn-promise]
      (if (:closing? @(:state conn))
        (swap! (:state conn) assoc :status :closed)
        (do (mark-channels-disconnected! conn)
            (schedule-reconnect! conn))))))

(defn- on-error-handler [conn-promise]
  (fn [err]
    (when-let [conn @conn-promise]
      (when-let [f (:on-error conn)]
        (f (error/from-exception err :realtime))))))

(defn connect
  "Opens a Realtime connection for `client`.

  ## Options

    - `:on-error`               — `(fn [anomaly])` for async transport/server errors
    - `:heartbeat-ms`           — heartbeat interval in ms (default 30000)
    - `:params`                 — extra query params merged into the WS URL
    - `:transport-factory`      — `(fn [url headers handlers])` returning a
                                  `Transport`. Defaults to `ws-transport`.
                                  Useful for tests.
    - `:auto-reconnect?`        — reconnect on unexpected close (default true)
    - `:reconnect-after-ms`     — `(fn [tries])` → delay before attempt `tries`.
                                  Defaults to `default-reconnect-after-ms`.
    - `:max-reconnect-attempts` — give up after N attempts (default: never)
    - `:access-token-fn`        — zero-arity fn returning a token string.
                                  Called for the initial upgrade and re-resolved
                                  at every reconnect and channel (re)join, so a
                                  refreshed token is picked up. On exception or
                                  non-string result, falls back to the token set
                                  via `set-auth`, then the client's
                                  `:access-token`, then `:api-key`.
     - `:http-fallback?`         — send plain broadcasts over HTTP POST when the
                                   socket is not `:open` (default false). See
                                   `supabase.realtime/broadcast`.
     - `:http-fallback-opts`     — request-scoped HTTP options for fallback:
                                   `:timeout`, `:retries`, `:on-event`,
                                   `:transport`, and `:log?`. Supplying a
                                   non-empty map enables fallback unless
                                   `:http-fallback?` is explicitly set.

  Returns a connection map, or an anomaly on failure."
  ([client] (connect client {}))
  ([client opts]
   (let [client (client/with-client-info client client-name version)
         {:keys [on-error heartbeat-ms params transport-factory
                 auto-reconnect? reconnect-after-ms max-reconnect-attempts
                 access-token-fn
                 http-fallback? http-fallback-opts]
          :or   {heartbeat-ms 30000
                 transport-factory ws-transport
                 auto-reconnect? true
                 reconnect-after-ms default-reconnect-after-ms
                 http-fallback-opts {}}} opts
         http-fallback-opts (or http-fallback-opts {})
         http-fallback {:enabled? (if (contains? opts :http-fallback?)
                                    http-fallback?
                                    (boolean (seq http-fallback-opts)))
                        :opts http-fallback-opts}
         url (build-ws-url client (or params {}))
         state (atom (initial-state))
         conn-promise (atom nil)
         handlers {:on-open  (on-open-handler conn-promise)
                   :on-text  (on-text-handler conn-promise)
                   :on-close (if auto-reconnect?
                               (on-close-handler conn-promise)
                               (fn [_ _]
                                 (when-let [conn @conn-promise]
                                   (swap! (:state conn) assoc :status :closed))))
                   :on-error (on-error-handler conn-promise)}
         reconnect-exec #?(:clj (Executors/newSingleThreadScheduledExecutor
                                 (reify java.util.concurrent.ThreadFactory
                                   (newThread [_ r]
                                     (doto (Thread. r "supabase-realtime-reconnect")
                                       (.setDaemon true)))))
                           ;; Reconnects run on js/setTimeout; the marker keeps
                           ;; the connection map's shape identical across
                           ;; platforms (and `valid-conn?` passing).
                           :cljs ::js-timers)]
     (try
       (let [conn {:client    client
                   :state     state
                   :on-error  on-error
                   :url       url
                   :handlers  handlers
                   :transport-factory transport-factory
                   :reconnect-after-ms reconnect-after-ms
                   :max-reconnect-attempts max-reconnect-attempts
                   :access-token-fn access-token-fn
                   :http-fallback http-fallback
                   :reconnect-exec reconnect-exec}
             t (transport-factory url (upgrade-headers conn) handlers)
             _ (swap! state assoc :transport t)
             heartbeat (start-heartbeat! conn heartbeat-ms)
             conn (assoc conn :heartbeat heartbeat)]
         (reset! conn-promise conn)
         conn)
       (catch #?(:clj Throwable :cljs :default) t
         (stop-timer! reconnect-exec)
         (error/from-exception t :realtime))))))

(defn disconnect
  "Closes the connection: stops the heartbeat and reconnect timer, closes the
  socket, and marks state as `:closed`. Idempotent; no reconnect is
  scheduled."
  [conn]
  (when conn
    (swap! (:state conn) assoc :closing? true)
    (stop-timer! (:heartbeat conn))
    #?(:clj (stop-timer! (:reconnect-exec conn))
       :cljs (stop-timer! (:reconnect-timer @(:state conn))))
    (try (close! (transport conn) 1000 "client closing")
         (catch #?(:clj Throwable :cljs :default) _ nil))
    (swap! (:state conn) assoc :status :closed)
    conn))
