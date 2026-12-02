(ns supabase.realtime.specs
  "Malli schemas for Supabase Realtime API inputs.

  Validates caller arguments only. Server payloads pass through unchecked —
  postgres column data is user-defined and shouldn't be gated."
  (:require [malli.core :as m]
            [supabase.core.client :as client]
            [supabase.core.error :as error]
            [supabase.core.transport :as transport]))

(def ReplayOption
  "Schema for the broadcast `:replay` option (realtime-js `ReplayOption`).
  `:since` is a Unix epoch in milliseconds; `:limit` optionally caps the
  number of replayed messages. Only valid on private channels — enforced
  by `supabase.realtime/channel`."
  (m/schema [:map
             {:closed true}
             [:since :int]
             [:limit {:optional true} :int]]))

(def BroadcastConfig
  (m/schema [:map
             {:closed true}
             [:self {:optional true} :boolean]
             [:ack {:optional true} :boolean]
             [:replay {:optional true} #'ReplayOption]]))

(def PresenceConfig
  (m/schema [:map
             {:closed true}
             [:key {:optional true} :string]]))

(def ChannelConfig
  "Schema for the `:config` key passed to `channel`."
  (m/schema [:map
             {:closed true}
             [:broadcast {:optional true} #'BroadcastConfig]
             [:presence  {:optional true} #'PresenceConfig]
             [:private   {:optional true} :boolean]]))

(def ChannelOpts
  (m/schema [:map
             {:closed true}
             [:config {:optional true} #'ChannelConfig]]))

(def PostgresChangesOptions
  "Schema for the `:postgres-changes-options` passed to `subscribe`."
  (m/schema [:map
             {:closed true}
             [:wait {:optional true} :boolean]
             [:timeout {:optional true} :int]]))

(def SubscribeOpts
  "Schema for the options map passed to `subscribe`."
  (m/schema [:map
             {:closed true}
             [:postgres-changes-options {:optional true} #'PostgresChangesOptions]]))

(def HttpFallbackOpts
  "Schema for request-scoped HTTP options used only by broadcast fallback."
  (m/schema [:map
             {:closed true}
             [:timeout {:optional true} :int]
             [:retries {:optional true} #'client/Retries]
             [:on-event {:optional true} [:maybe [:fn fn?]]]
             [:transport {:optional true} [:fn #(satisfies? transport/Transport %)]]
             [:log? {:optional true} :boolean]]))

(def ConnectOpts
  "Schema for the options map passed to `connect`."
  (m/schema [:map
             {:closed true}
             [:on-error {:optional true} [:fn fn?]]
             [:heartbeat-ms {:optional true} :int]
             [:params {:optional true} :map]
             [:transport-factory {:optional true} [:fn fn?]]
             [:auto-reconnect? {:optional true} :boolean]
             [:reconnect-after-ms {:optional true} [:fn fn?]]
             [:max-reconnect-attempts {:optional true} :int]
             [:access-token-fn {:optional true} [:fn fn?]]
             [:http-fallback? {:optional true} :boolean]
             [:http-fallback-opts {:optional true} [:maybe #'HttpFallbackOpts]]]))

(def PostgresEvent
  (m/schema [:enum :insert :update :delete :all "*"]))

(def PostgresFilter
  "Schema for a postgres_changes binding filter. `:filter` is a wire string
  (builders are serialized by `supabase.realtime/on` before validation);
  `:select` narrows the payload columns."
  (m/schema [:map
             {:closed true}
             [:event :keyword]
             [:schema :string]
             [:table  :string]
             [:filter {:optional true} :string]
             [:select {:optional true} [:vector :string]]]))

(def BroadcastFilter
  (m/schema [:map
             {:closed true}
             [:event :string]]))

(def PresenceEvent
  (m/schema [:enum :sync :join :leave]))

(def PresenceFilter
  (m/schema [:map
             {:closed true}
             [:event #'PresenceEvent]]))

(def BindingType
  (m/schema [:enum :postgres-changes :broadcast :presence]))

(defn ensure-valid
  "Returns nil if `value` matches `schema`, else an anomaly with the malli
  explanation attached."
  [schema value]
  (when-not (m/validate schema value)
    (error/anomaly :cognitect.anomalies/incorrect
                   {:cognitect.anomalies/message "Invalid input"
                    :malli/explanation (m/explain schema value)
                    :supabase/service :realtime})))

(defn ensure-filter
  "Picks the correct schema for `binding-type` and validates `filter`."
  [binding-type filter]
  (case binding-type
    :postgres-changes (ensure-valid PostgresFilter filter)
    :broadcast        (ensure-valid BroadcastFilter filter)
    :presence         (ensure-valid PresenceFilter filter)
    (error/anomaly :cognitect.anomalies/incorrect
                   {:cognitect.anomalies/message
                    (str "Unknown binding type: " binding-type)
                    :supabase/service :realtime})))
