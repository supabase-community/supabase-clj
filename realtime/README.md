# io.github.supabase-community/realtime

WebSocket-based Realtime integration for Supabase. Subscribe to Postgres
changes, exchange broadcast messages, and track presence over a
single multiplexed connection.

## Installation

```clojure
;; deps.edn
{:deps
 {io.github.supabase-community/core {:mvn/version "0.8.1"}
  io.github.supabase-community/realtime {:mvn/version "1.7.0"}}} ;; x-release-please-version
```

## Quick Start

```clojure
(require '[supabase.core.client :as client]
         '[supabase.realtime :as rt])

(def c    (client/make-client "https://abc.supabase.co" "anon-key"))
(def conn (rt/connect c {:on-error println}))

(def ch (rt/channel conn "room:lobby"
                    {:config {:broadcast {:self true}
                              :presence  {:key "user:42"}}}))

;; Listen for INSERTs on public.messages
(rt/on ch :postgres-changes
       {:event :insert :schema "public" :table "messages"}
       (fn [payload] (println "row" payload)))

;; Listen for "typing" broadcasts
(rt/on ch :broadcast {:event "typing"}
       (fn [payload] (println "typing" payload)))

;; React to presence sync
(rt/on ch :presence {:event :sync}
       (fn [_] (println "presence" (rt/presence-state ch))))

;; Open the channel
(rt/subscribe ch)

;; Domain ops (buffered until :joined arrives async)
(rt/broadcast ch "typing" {:user "alice"})
(rt/track     ch {:online_at (System/currentTimeMillis)})
(rt/untrack   ch)

;; Refresh JWT on this conn (fans out to all joined channels)
(rt/set-auth conn new-token)

(rt/unsubscribe ch)
(rt/disconnect conn)
```

## API

| Function                     | Purpose                                                       |
| ---------------------------- | ------------------------------------------------------------- |
| `connect`/`disconnect`       | Open/close a WebSocket connection.                            |
| `channel`                    | Build a channel value (no I/O).                               |
| `on`                         | Register a binding (`:postgres-changes`, `:broadcast`, `:presence`). |
| `subscribe`/`unsubscribe`    | Send `phx_join` / `phx_leave`.                                |
| `broadcast`                  | Send a broadcast message.                                     |
| `track`/`untrack`            | Send a presence track/untrack.                                |
| `presence-state`             | Read the latest presence snapshot.                            |
| `set-auth`                   | Swap the JWT on a channel or every joined channel.            |

All functions either return the input value (channel or connection) or a
cognitect-anomaly map. Async transport / server errors are delivered to
the `:on-error` callback passed to `connect`.

## Waiting for postgres_changes confirmation

By default the server acks `subscribe` as soon as the channel joins, which
can precede the postgres_changes subscription actually streaming. Pass
`:postgres-changes-options {:wait true}` to hold the join reply until the
subscription is confirmed:

```clojure
(rt/on ch :postgres-changes {:event :insert :schema "public" :table "messages"}
       (fn [payload] (println "row" payload)))

(rt/subscribe ch {:postgres-changes-options {:wait true
                                             :timeout 15000}})
```

If the subscription cannot be established, the server rejects the join and
the channel lands in `:errored` with the reason delivered to `:on-error`.
`:timeout` (ms) bounds the server-side wait and defaults to 15000
server-side. The options are stored on the channel and reused on reconnect
rejoins. No effect on channels without postgres_changes bindings.

## Connection and broadcast behavior

Connections automatically reconnect after an unexpected close by default.
Set `:auto-reconnect? false` in `rt/connect` to disable this behavior.

Plain `broadcast` can use an HTTP fallback when the WebSocket is not open.
`:http-fallback?` is the legacy boolean connection option and defaults to
`false`. `:http-fallback-opts` is a connection-scoped request-options map
that accepts `:timeout`, `:retries`, `:on-event`, `:transport`, and
`:log?`. A non-empty options map enables fallback unless
`:http-fallback?` is explicitly set. An explicit `:http-fallback?` takes
precedence over the options map, so `:http-fallback? false` disables
fallback even when options are present. The `:transport` key inside
`:http-fallback-opts` only overrides HTTP fallback requests; the WebSocket
transport comes independently from `:transport-factory` passed to
`rt/connect`. Only plain `broadcast` uses this fallback;
`broadcast-with-ack` remains WebSocket-only.

For acknowledged broadcasts, set
`:config {:broadcast {:ack true}}` on the channel, call
`broadcast-with-ack` to get an acknowledgement reference, then call
`wait-for-ack`. The wait defaults to 5000 ms.

Browser WebSocket APIs do not let callers set custom upgrade headers. On
ClojureScript, the WebSocket transport ignores supplied upgrade headers.

## License

MIT
