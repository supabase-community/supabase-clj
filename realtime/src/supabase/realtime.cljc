(ns supabase.realtime
  "Public API for Supabase Realtime: WebSocket-based postgres_changes,
  broadcast, and presence subscriptions.

  ## Quick start

      (require '[supabase.core.client :as sc]
               '[supabase.realtime :as rt])

      (def client (sc/make-client \"https://abc.supabase.co\" \"anon-key\"))
      (def conn   (rt/connect client {:on-error println}))

      (def ch (rt/channel conn \"room:lobby\"
                          {:config {:broadcast {:self false}}}))

      (rt/on ch :postgres-changes
             {:event :insert :schema \"public\" :table \"users\"}
             (fn [payload] (println \"row\" payload)))

      (rt/on ch :broadcast {:event \"typing\"}
             (fn [payload] (println \"typing\" payload)))

      (rt/subscribe ch)
      (rt/broadcast ch \"typing\" {:user \"alice\"})
      (rt/track    ch {:online_at (System/currentTimeMillis)})

      (rt/unsubscribe ch)
      (rt/disconnect conn)

  ## v0.1.0 scope

  In:  postgres_changes, broadcast send/receive, basic presence,
       manual `set-auth`, heartbeat, multi-channel per connection.

  Out (deferred): broadcast ack/wait_for_ack, HTTP fallback,
       binary v2 protocol."
  (:refer-clojure :exclude [not])
  (:require [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.http :as http]
            [supabase.realtime.connection :as conn]
            [supabase.realtime.filters :as filters]
            [supabase.realtime.protocol :as proto]
            [supabase.realtime.specs :as specs]))

;; ---------------------------------------------------------------------------
;; Connection lifecycle
;; ---------------------------------------------------------------------------

(defn connect
  "Opens a Realtime connection for `client`. See
  `supabase.realtime.connection/connect` for options."
  ([client] (connect client {}))
  ([client opts]
   (or (client/ensure-client client)
       (specs/ensure-valid specs/ConnectOpts opts)
       (conn/connect client opts))))

(defn disconnect
  "Closes the connection. Idempotent."
  [c]
  (conn/disconnect c))

;; ---------------------------------------------------------------------------
;; Channel construction
;; ---------------------------------------------------------------------------

(defn- valid-conn? [c]
  (and (map? c) (:state c) (:reconnect-exec c)))

(defn channel
  "Returns a channel value bound to `conn` + `topic`. No network I/O.

  `opts` may include `:config` (broadcast/presence/private). Under
  `:broadcast`, `:replay` `{:since epoch-ms :limit int}` asks the server
  to replay broadcast messages (see `specs/ReplayOption`): it is only
  valid on a private channel (`:config {:private true}`) — on a public
  channel `channel` returns an anomaly instead, mirroring realtime-js.

  The channel is registered in connection state so subsequent `on` /
  `subscribe` calls can find it. Returns the channel map or an anomaly."
  ([conn topic] (channel conn topic {}))
  ([conn topic opts]
   (cond
     (clojure.core/not (valid-conn? conn))
     (error/anomaly :cognitect.anomalies/incorrect
                    {:cognitect.anomalies/message "Invalid connection"
                     :supabase/service :realtime})

     :else
     (or (specs/ensure-valid specs/ChannelOpts opts)
         (let [topic' (proto/realtime-topic topic)
               config (merge {:broadcast {:self false}
                              :presence  {:key ""}
                              :private   false}
                             (:config opts))]
           (cond
             ;; realtime-js throws on replay + public channel at channel
             ;; construction; this client returns the same failure as an
             ;; anomaly.
             (and (get-in config [:broadcast :replay])
                  (clojure.core/not (:private config)))
             (error/anomaly :cognitect.anomalies/incorrect
                            {:cognitect.anomalies/message
                             (str "tried to use replay on public channel '"
                                  topic' "'. It must be a private channel.")
                             :supabase/service :realtime
                             :supabase/code :replay-on-public-channel
                             :realtime/topic topic'})

             :else
             (do (conn/upsert-channel! conn topic' config)
                 {:conn conn :topic topic'})))))))

;; ---------------------------------------------------------------------------
;; Bindings
;; ---------------------------------------------------------------------------

(defn- normalize-postgres-filter [filter]
  (update filter :event #(if (= "*" %) :all (keyword %))))

(defn- serialize-builder
  "Converts a `supabase.realtime.filters` builder (a vector of condition
  strings) in a postgres_changes filter map into its wire string. Raw
  string filters pass through untouched."
  [filter]
  (if (vector? (:filter filter))
    (update filter :filter filters/build)
    filter))

(defn- select-key [filter]
  (some-> (:select filter) vec))

(defn- same-postgres-filter?
  "True when two postgres_changes filters would be collapsed into a single
  server subscription: equal event, schema, table, filter (absent and nil
  treated alike), and select column list. Mirrors realtime-js
  `isSamePostgresFilter`."
  [a b]
  (and (= ((juxt :event :schema :table :filter) a)
          ((juxt :event :schema :table :filter) b))
       (= (select-key a) (select-key b))))

(defn- duplicate-postgres-binding?
  "True when channel `topic` already holds a postgres_changes binding with
  an equivalent filter."
  [conn topic filter]
  (boolean
   (some #(and (= :postgres-changes (:type %))
               (same-postgres-filter? (:filter %) filter))
         (:bindings (conn/channel-state conn topic)))))

(defn on
  "Registers a binding on `ch`. Returns the channel value (for threading)
  or an anomaly on validation failure.

  Binding types:
    :postgres-changes  — filter `{:event :insert/:update/:delete/:all
                                  :schema \"public\" :table \"users\"
                                  :filter \"id=eq.42\" (optional)
                                  :select [\"id\" \"email\"] (optional)}`
    :broadcast         — filter `{:event \"typing\"}` (use `\"*\"` for all)
    :presence          — filter `{:event :sync | :join | :leave}`

  Delivered broadcast callbacks receive the message payload; when the
  server replays a message (channel configured with
  `:config {:broadcast {:replay ...}}` and `:private true`), the payload
  carries the server's `:meta` map (`{:replayed true ...}`) alongside the
  user data, mirroring realtime-js `meta.replayed`.

  The postgres_changes `:filter` also accepts a builder from
  `supabase.realtime.filters` — it is serialized to its wire string at
  registration time:

      (rt/on ch :postgres-changes
             {:event :update :schema \"public\" :table \"orders\"
              :filter (-> (f/gt \"amount\" 100) (f/eq \"status\" \"open\"))}
             handle-order)

  `:select` narrows the payload to the listed columns (the primary key
  always comes through). Registering the same postgres_changes filter twice
  is a no-op (the duplicate is dropped and the connection's `:on-error` is
  notified with a `:duplicate-binding` anomaly): the server collapses
  identical filters into one subscription, so keeping the duplicate would
  desync client and server binding lists and fail `subscribe` with a
  mismatch.

  Must be called BEFORE `subscribe` for postgres_changes — server-side
  binding ids are correlated at join time."
  [ch binding-type filter callback]
  (let [filter (if (= :postgres-changes binding-type)
                 (serialize-builder filter)
                 filter)]
    (or (specs/ensure-filter binding-type filter)
        (let [filter' (if (= :postgres-changes binding-type)
                        (normalize-postgres-filter filter)
                        filter)
              binding {:type binding-type
                       :filter filter'
                       :callback callback}
              c (:conn ch)
              topic (:topic ch)]
          (if (and (= :postgres-changes binding-type)
                   (duplicate-postgres-binding? c topic filter'))
            (do (when-let [f (:on-error c)]
                  (f (error/anomaly :cognitect.anomalies/incorrect
                                    {:cognitect.anomalies/message
                                     (str "duplicate postgres-changes binding for "
                                          topic " ignored")
                                     :supabase/service :realtime
                                     :supabase/code :duplicate-binding
                                     :realtime/topic topic
                                     :realtime/filter filter'})))
                ch)
            (do (conn/add-binding! c topic binding)
                ch))))))

;; ---------------------------------------------------------------------------
;; Lifecycle ops on a channel
;; ---------------------------------------------------------------------------

(defn- channel-conn [ch] (:conn ch))

(defn- new-ref [ch]
  (let [s (:state (channel-conn ch))]
    (-> (swap! s update :ref-seq inc) :ref-seq str)))

(defn subscribe
  "Sends `phx_join` for `ch` and transitions to `:joining`. The channel
  receives `:joined` asynchronously when the server replies. Returns `ch`,
  or an anomaly when `opts` is invalid.

  ## Options

    * `:postgres-changes-options`: `{:wait bool :timeout ms}`.

  By default the server acks the join as soon as the channel is up, which
  can precede the postgres_changes subscription actually streaming. With
  `{:wait true}` the server holds its reply until the subscription is
  confirmed active, and rejects the join when it cannot be established
  (surfaced via the connection's `:on-error`, with the channel left in
  `:errored`). `:timeout` (ms) bounds the server-side wait; it defaults to
  15000 server-side and is clamped to the server's configured maximum, so
  asking for more waits less. No effect on a channel without
  postgres_changes bindings.

  The options are stored on the channel and reused on reconnect rejoins.

  Note: joins in this client are fire-and-forget with the reply awaited
  asynchronously, so there is no client-side join timeout to extend (in
  realtime-js `wait` also extends the join timeout past the server's held
  reply)."
  ([ch] (subscribe ch {}))
  ([ch opts]
   (or (specs/ensure-valid specs/SubscribeOpts opts)
       (let [c (channel-conn ch)
             topic (:topic ch)
             cs (if-let [pg-opts (:postgres-changes-options opts)]
                  (conn/update-channel! c topic assoc
                                        :postgres-changes-options pg-opts)
                  (conn/channel-state c topic))
             ref (new-ref ch)
             token (conn/resolve-token c)
             frame (proto/join-frame ref topic (:config cs) (:bindings cs)
                                     token (:postgres-changes-options cs))]
         (conn/update-channel! c topic assoc :state :joining :join-ref ref)
         (conn/enqueue! c frame)
         ch))))

(defn unsubscribe
  "Sends `phx_leave` and transitions to `:leaving`. Channel state is removed
  when the server acks."
  [ch]
  (let [c (channel-conn ch)
        topic (:topic ch)
        cs (conn/channel-state c topic)
        ref (new-ref ch)
        frame (proto/leave-frame ref (:join-ref cs) topic)]
    (conn/update-channel! c topic assoc :state :leaving)
    (conn/enqueue! c frame)
    ch))

(defn- push-or-buffer!
  "Sends `frame` immediately if the channel is `:joined`, otherwise buffers
  it on the per-channel push-buf to be flushed when the join ack arrives."
  [ch frame]
  (let [c (channel-conn ch)
        topic (:topic ch)
        cs (conn/channel-state c topic)]
    (if (= :joined (:state cs))
      (conn/enqueue! c frame)
      (conn/update-channel! c topic update :push-buf
                            (fnil conj []) (proto/encode frame)))
    ch))

(defn- http-broadcast!
  "POSTs a broadcast to the Realtime REST endpoint. Returns nil on success
  or the anomaly from the request. ClojureScript: returns a `js/Promise`
  of that value."
  [client fallback-opts topic event payload]
  (let [req (-> (http/request client)
                (http/with-service-url :realtime-url "/api/broadcast")
                (http/with-method :post)
                (http/with-body {:messages [{:topic topic
                                             :event event
                                             :payload payload}]}))
        req (if (contains? fallback-opts :timeout)
              (http/with-timeout req (:timeout fallback-opts))
              req)
        req (if (contains? fallback-opts :retries)
              (http/with-retries req (:retries fallback-opts))
              req)
        has-on-event? (contains? fallback-opts :on-event)
        on-event (if has-on-event?
                   (:on-event fallback-opts)
                   (:on-event client))
        req (if (or has-on-event? on-event)
              (http/with-on-event
                req
                (when on-event
                  (fn [event]
                    (on-event (assoc event :client-info (:client-info client))))))
              req)
        req (if (contains? fallback-opts :transport)
              (http/with-transport req (:transport fallback-opts))
              req)
        req (if (contains? fallback-opts :log?)
              (http/with-logging req (:log? fallback-opts))
              req)
        ok-or-anomaly (fn [resp] (when (error/anomaly? resp) resp))]
    #?(:clj  (ok-or-anomaly (http/execute req))
       :cljs (.then (http/execute-async req) ok-or-anomaly))))

(defn broadcast
  "Sends a broadcast message on `ch`. Buffered until the channel joins.
  Returns `ch`.

   When the connection was opened with `:http-fallback? true` or non-empty
   `:http-fallback-opts` and the socket is not `:open`, the broadcast is sent
   over HTTP POST to `/api/broadcast` instead of buffering — mirrors
   realtime-ex. Explicit `:http-fallback?` takes precedence over the options
   map. In that case returns `ch` on HTTP success, or the anomaly from the
   failed request (ClojureScript: a `js/Promise` of that value). Broadcasts
   sent via `broadcast-with-ack` never fall back; they buffer like today."
  [ch event payload]
  (let [c (channel-conn ch)
        topic (:topic ch)
        {:keys [enabled? opts]} (:http-fallback c)]
    (if (and enabled?
             (not= :open (:status @(:state c))))
      #?(:clj  (or (http-broadcast! (:client c) opts topic event payload) ch)
         :cljs (.then (http-broadcast! (:client c) opts topic event payload)
                      (fn [anomaly] (or anomaly ch))))
      (let [cs (conn/channel-state c topic)
            ref (new-ref ch)
            frame (proto/broadcast-frame ref (:join-ref cs) topic event payload)]
        (push-or-buffer! ch frame)))))

;; ---------------------------------------------------------------------------
;; Broadcast acks
;; ---------------------------------------------------------------------------

(defn- new-ack-ref []
  (str "ack:" (random-uuid)))

(defn- new-ack-slot
  "Creates the pending-ack slot stored per ack-ref: a `promise` on the JVM,
  a `{:promise js/Promise :resolve fn}` map on ClojureScript. The Promise
  executor runs synchronously, so `:resolve` is set before the map is
  returned."
  []
  #?(:clj  (promise)
     :cljs (let [holder (atom nil)
                 p (js/Promise. (fn [resolve _] (reset! holder resolve)))]
             {:promise p :resolve @holder})))

(defn broadcast-with-ack
  "Sends a broadcast and returns the ack-ref (string) identifying it. The
  server replies with a `phx_reply` carrying that ref once the broadcast is
  accepted — requires `:config {:broadcast {:ack true}}` on the channel.

      (let [ack (rt/broadcast-with-ack ch \"typing\" {:user \"a\"})]
        (rt/wait-for-ack ch ack {:timeout-ms 3000}))

  Buffered like `broadcast` until the channel joins."
  [ch event payload]
  (let [c (channel-conn ch)
        topic (:topic ch)
        cs (conn/channel-state c topic)
        ack-ref (new-ack-ref)
        slot (new-ack-slot)
        frame (proto/broadcast-frame ack-ref (:join-ref cs) topic event payload)]
    (conn/update-channel! c topic assoc-in [:pending-acks ack-ref] slot)
    (push-or-buffer! ch frame)
    ack-ref))

(defn- ack-timeout-anomaly [ack-ref]
  (error/anomaly :cognitect.anomalies/busy
                 {:cognitect.anomalies/message "Broadcast ack timed out"
                  :supabase/service :realtime
                  :supabase/code :ack-timeout
                  :realtime/ack-ref ack-ref}))

(defn- ack-not-found-anomaly [ack-ref]
  (error/anomaly :cognitect.anomalies/not-found
                 {:cognitect.anomalies/message "Unknown ack-ref"
                  :supabase/service :realtime
                  :supabase/code :ack-not-found
                  :realtime/ack-ref ack-ref}))

(defn wait-for-ack
  "Waits for the server ack of `ack-ref` from `broadcast-with-ack`, up to
  `timeout-ms` (default 5000). Returns `:acknowledged`, or an anomaly:
  `:ack-timeout` when the wait expires, `:ack-not-found` for an unknown ref.

  Blocks the calling thread on the JVM. On ClojureScript returns a
  `js/Promise` resolving to the same values."
  ([ch ack-ref] (wait-for-ack ch ack-ref {}))
  ([ch ack-ref {:keys [timeout-ms] :or {timeout-ms 5000}}]
   (let [c (channel-conn ch)
         topic (:topic ch)
         slot (get-in @(:state c) [:channels topic :pending-acks ack-ref])]
     (if-not slot
       #?(:clj (ack-not-found-anomaly ack-ref)
          :cljs (js/Promise.resolve (ack-not-found-anomaly ack-ref)))
       #?(:clj  (let [v (deref slot timeout-ms ::timeout)]
                  (conn/update-channel! c topic update :pending-acks dissoc ack-ref)
                  (if (= ::timeout v)
                    (ack-timeout-anomaly ack-ref)
                    :acknowledged))
          :cljs (let [timeout-p (js/Promise.
                                 (fn [resolve _]
                                   (js/setTimeout (fn [] (resolve ::timeout)) timeout-ms)))]
                  (-> (js/Promise.race #js [(:promise slot) timeout-p])
                      (.then (fn [v]
                               (conn/update-channel! c topic update :pending-acks
                                                     dissoc ack-ref)
                               (if (= ::timeout v)
                                 (ack-timeout-anomaly ack-ref)
                                 :acknowledged))))))))))

(defn track
  "Sends a presence `track` message with `state`. Returns `ch`."
  [ch state]
  (let [topic (:topic ch)
        cs (conn/channel-state (channel-conn ch) topic)
        ref (new-ref ch)
        frame (proto/presence-track-frame ref (:join-ref cs) topic state)]
    (push-or-buffer! ch frame)))

(defn untrack
  "Sends a presence `untrack` message. Returns `ch`."
  [ch]
  (let [topic (:topic ch)
        cs (conn/channel-state (channel-conn ch) topic)
        ref (new-ref ch)
        frame (proto/presence-untrack-frame ref (:join-ref cs) topic)]
    (push-or-buffer! ch frame)))

(defn presence-state
  "Returns the latest presence map captured for `ch`. Empty if no
  `presence_state` received yet."
  [ch]
  (or (:presence (conn/channel-state (channel-conn ch) (:topic ch))) {}))

;; ---------------------------------------------------------------------------
;; Auth refresh
;; ---------------------------------------------------------------------------

(defn- send-access-token! [c topic token]
  (let [cs (conn/channel-state c topic)
        ref (-> (swap! (:state c) update :ref-seq inc) :ref-seq str)
        frame (proto/access-token-frame ref (:join-ref cs) topic token)]
    (conn/enqueue! c frame)))

(defn set-auth
  "Refreshes the auth token for a channel or every joined channel on a
  connection. Sends an `access_token` event per joined channel.

  The token is recorded on the connection and resolved into subsequent
  join/rejoin payloads (unless an `:access-token-fn` is set — its result
  always wins). Pass nil to clear it on sign-out, so a stale token no
  longer leaks into later join payloads."
  [ch-or-conn token]
  (cond
    ;; conn map
    (and (map? ch-or-conn) (:state ch-or-conn) (:reconnect-exec ch-or-conn))
    (let [c ch-or-conn
          channels (-> @(:state c) :channels)]
      (conn/set-auth-token! c token)
      (doseq [[topic cs] channels
              :when (= :joined (:state cs))]
        (send-access-token! c topic token))
      c)

    ;; channel map
    (and (map? ch-or-conn) (:conn ch-or-conn))
    (let [c (:conn ch-or-conn)
          topic (:topic ch-or-conn)
          cs (conn/channel-state c topic)]
      (conn/set-auth-token! c token)
      (when (= :joined (:state cs))
        (send-access-token! c topic token))
      ch-or-conn)

    :else
    (error/anomaly :cognitect.anomalies/incorrect
                   {:cognitect.anomalies/message "set-auth requires a channel or connection"
                    :supabase/service :realtime})))

;; ---------------------------------------------------------------------------
;; Re-exports — postgres_changes filter builder (supabase.realtime.filters)
;; ---------------------------------------------------------------------------

(def eq         filters/eq)
(def neq        filters/neq)
(def lt         filters/lt)
(def lte        filters/lte)
(def gt         filters/gt)
(def gte        filters/gte)
(def in         filters/in)
(def like       filters/like)
(def ilike      filters/ilike)
(def match      filters/match)
(def imatch     filters/imatch)
(def is         filters/is)
(def isdistinct filters/isdistinct)
(def not        filters/not)
(def build      filters/build)
