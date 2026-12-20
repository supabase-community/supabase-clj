# Supabase Clojure SDK — Next Versions Plan

> **Historical snapshot (2026-05-22), not current scope.** This document is
> retained for history. The active plan is
> [docs/PLAN_2026-12.md](PLAN_2026-12.md); the missing-feature lists and
> version targets below no longer describe the current roadmap.

Status snapshot (2026-05-22):

| Module     | Current  | Next     | Reference (Elixir) |
| ---------- | -------- | -------- | ------------------ |
| core       | 0.4.0    | 0.5.0    | `supabase-ex` ~0.7.2 |
| auth       | 0.1.0    | 0.2.0    | `auth-ex`          |
| postgrest  | 0.1.0    | 0.2.0    | `postgrest-ex` ~1.2.2 |
| storage    | 0.1.0    | 0.2.0    | `storage-ex`       |
| realtime   | 0.0.0    | 0.1.0    | `realtime-ex` 0.5.0 |
| functions  | —        | 0.1.0    | `functions-ex`     |

Each section: gap summary, then the scoped release plan. Inspired by Elixir `*-ex` repos but adapted to Clojure idioms (immutable maps, anomalies, core.async, Ring) — not a literal port.

---

## core → v0.5.0

### Gap summary

Public API mostly at parity for client construction, config validation (Malli), HTTP request building, and error model (anomalies vs `Supabase.Error` struct). The bottleneck is the HTTP layer: it is not production-hardened and blocks downstream modules (Storage downloads, large uploads, streaming responses).

- **Missing**: streaming responses, multipart/file upload, HTTP adapter abstraction (Hato hardcoded), body decoder abstraction, error parser customization hook, connection-pool configuration, structured logging.
- **OK**: client map, Malli validation, request threading API (`with-service-url`, `with-method`, …), anomaly mapping, async via `CompletableFuture`, storage URL hostname transform.
- **Different by design**: Elixir's `Supabase.Fetcher.Adapter` behaviour + `Finch` pool vs Clojure's plain `hato.client/request`. We need an analogous protocol so service modules and tests can swap transport.

### Scope for v0.5.0

1. **Streaming responses** — `with-response-as` variants: `:stream` (returns `InputStream`), `:byte-array`, `:reader`. Required for Storage downloads of large objects.
2. **Multipart / file upload** — first-class support for `java.io.File`, `InputStream`, `byte[]` as body. Honor `Content-Length`, content-type, chunked transfer.
3. **HTTP adapter protocol** — `supabase.core.http/Transport` protocol with `execute`, `execute-async`, `stream`, `upload` methods. Default impl wraps Hato; tests inject fakes.
4. **Connection-pool configuration** — expose `:pool` opts on the client map (max connections, idle timeout, connect timeout). Build a per-client `HttpClient` instead of relying on the JDK default.
5. **Error parser hook** — `:error-parser` fn on request map; service modules (auth, storage, postgrest) plug in their own response-body → anomaly mapping. Default to existing `from-http-response`.
6. **Structured request/response logging** — optional, debug level, `clojure.tools.logging` (or a no-op fn) keyed off `:log?` request flag. Fields: method, url, status, elapsed-ms, request-id.
7. **Body decoder protocol** — pluggable decoder for non-JSON responses (CSV, GeoJSON). Lower priority but unblocks PostgREST CSV and geojson selects without ad-hoc handling.
8. **Telemetry seam** (stretch) — emit lightweight events via a user-supplied fn for callers that want metrics. No hard dependency on a metrics lib.

Out of scope: bang variants (`make-client!`) — anomaly culture preferred.

---

## auth → v0.2.0

### Gap summary

v0.1.0 covers most sign-up / sign-in entry points (email+password, OTP send, OAuth URL build, anonymous, SSO initiate, Web3, ID token). Big holes: token lifecycle, user mutations, identity linking, MFA, admin API, framework glue.

- **OK**: email/phone sign-in, magic-link send, OTP send, OAuth URL, anonymous, SSO initiate, ID token, Web3, get-user.
- **Missing**: `verify-otp`, `refresh-session`, `update-user`, `resend`, `reset-password-for-email`, `link-identity` / `unlink-identity` / `get-user-identities`, `exchange-code-for-session` (PKCE), `reauthenticate`, `get-claims` (JWT verification), `get-server-health` / `get-server-settings`.
- **Entirely absent submodules**: `supabase.auth.admin` (invite, generate-link, create-user, list-users, delete-user, get-user-by-id, update-user-by-id, sign-out scopes), `supabase.auth.mfa` (enroll, challenge, verify, list-factors, unenroll, AAL), `supabase.auth.ring` (Ring middleware analogous to `Supabase.Auth.Plug`).

### Scope for v0.2.0

Completion of the user-facing session/identity surface, plus the admin API. MFA + Ring middleware split into two later phases if v0.2.0 grows too large.

1. **`verify-otp`** — completes OTP/magic-link round-trip. Modes: `email`, `sms`, `phone_change`, `email_change`, `recovery`, `invite`, `signup`.
2. **`refresh-session`** — POST `/token?grant_type=refresh_token`. Returns new access + refresh tokens; caller stores them.
3. **`update-user`** — PUT `/user` (email, phone, password, data, nonce for reauthentication).
4. **`resend`** — POST `/resend` for signup confirmation and OTP resend.
5. **`reset-password-for-email`** — POST `/recover`.
6. **`exchange-code-for-session`** (PKCE) — POST `/token?grant_type=pkce` with `auth_code` + `code_verifier`.
7. **`reauthenticate`** + **`get-claims`** — nonce-based reauth and local JWT verification (with JWKS fetch + cache).
8. **`get-server-health`** / **`get-server-settings`** — observability + capability discovery endpoints.
9. **Identity linking trio** — `link-identity`, `unlink-identity`, `get-user-identities`.
10. **`supabase.auth.admin` namespace** — invite-user-by-email, generate-link, create-user, list-users (with pagination), get-user-by-id, update-user-by-id, delete-user, sign-out (scopes: `global` / `local` / `others`).

Deferred to v0.3.0+: `supabase.auth.mfa` (enroll/challenge/verify/list-factors/unenroll/AAL), `supabase.auth.ring` middleware (session cookies, PKCE flow helpers, `wrap-supabase-session`), weak-password error parsing.

---

## postgrest → v0.2.0

### Gap summary

v0.1.0 already at near-parity with `postgrest-ex` for the query builder, filter set, modifiers, RPC, headers, and aggregations. Remaining work is mostly hardening and a few less-common operators.

- **OK**: full CRUD (`select`/`insert`/`update`/`upsert`/`delete`), full filter family (eq…contains, fts/plfts/phfts/wfts, like_all_of, range_*), modifiers (order/limit/range/single/maybe-single/csv/geojson/explain), schema switching, accept/content profiles, `tx=rollback`, count (exact/planned/estimated), returning, RPC with GET/HEAD/POST, aggregations (sum/avg/min/max/count with `:as`).
- **Partial / unclear**: `!inner` / `!left` join hints on embeds, hint syntax for ambiguous relationships, explicit type coercion helpers for arrays / ranges / timestamptz, stacked `Prefer` header composition test coverage.
- **Missing**: integration test rig against a live PostgREST, ergonomic helpers for RLS-related headers (`x-jwt-…`), request cancellation seam, schema-codegen story.

### Scope for v0.2.0

1. **Embed join hints** — `!inner`, `!left` modifiers inside `select` vectors; resource hint syntax for ambiguous FKs (`author:users!fk_name(...)`).
2. **Type coercion helpers** — `supabase.postgrest.encode` ns: array → `{a,b}`, range → `[lo,hi)`, timestamptz → ISO8601, booleans for `is`. Exposed so callers can pre-encode complex column types.
3. **Stacked `Prefer` composition** — guarantee multiple `Prefer` clauses merge correctly (count + return + tx + missing=default). Add regression tests.
4. **PostgREST error enrichment** — finalize anomaly shape: `:supabase/code`, `:postgrest/code`, `:postgrest/hint`, `:postgrest/details`, `:postgrest/message`. Map common codes (`PGRST116`, `PGRST301`, `42501`, …) to anomaly categories.
5. **Request cancellation** — accept a `:cancel-ch` (core.async) or `CompletableFuture` cancel signal on `execute-async`; needs core support too.
6. **CSV / GeoJSON decode paths** — depend on core body-decoder protocol (see core v0.5.0 item 7); wire here once available.
7. **Spec/Malli validation on DSL inputs** — guard against typos in filter operators, sort directions, prefer values. Dev-time only (toggleable).
8. **Integration test suite** — testcontainers-based PostgREST + Postgres harness; replays the Elixir suite where applicable.
9. **Aggregation polish** — confirm `:as` aliasing renders into `select=col.aggregate():alias` consistently; cover the few edge cases (`avg.cast(...)`, `count()` on `*`).
10. **README / cookbook** — recipes for the top 10 query patterns (embed, RLS-aware select, RPC with array param, batch upsert with `on_conflict`).

---

## storage → v0.2.0

### Gap summary

Bucket CRUD and the headline object operations (upload, download, list, move, copy, remove, signed URLs, public URL, info, exists?) are in place. Production-grade extras and image transforms missing.

- **OK**: list/get/create/update/empty/delete bucket, upload (file / bytes / InputStream), download (bytes), list-files with prefix/limit/offset/search/sort-by, move, copy, remove (batch), create-signed-url, create-signed-urls, get-public-url, info, exists?.
- **Missing**: custom object metadata on upload, `update` (replace existing object without re-creating), `create-signed-upload-url` + `upload-to-signed-url`, image transformation options (width/height/resize/quality/format) on both signed URLs and public URLs, streaming download with callback / `InputStream` return, HTTP Range requests, cursor-based `list-v2`, custom headers on download.
- **Deferred**: TUS resumable upload, S3-compatible endpoints.

### Scope for v0.2.0

1. **Object metadata on upload** — `:metadata` map in `FileOptions`; wire to `x-upsert-metadata` / multipart field as Storage v3 expects.
2. **`update` (replace) operation** — PUT to `/object/{bucket}/{path}` so callers can replace content without `:upsert true` semantics churn.
3. **Signed upload URLs** — `create-signed-upload-url` + `upload-to-signed-url`; enables browser/mobile uploads without exposing service-role key.
4. **Image transformations** — `:transform {:width :height :resize :quality :format}` accepted by `create-signed-url`, `get-public-url`, and `download`. Adds the `?width=…&height=…&…&format=webp` query params.
5. **Streaming download** — depends on core v0.5.0 item 1. Return `InputStream` (or accept on-chunk callback) so large objects don't load into memory.
6. **HTTP Range request support** — `:range [start end]` option on `download` for partial / resumable client downloads.
7. **`list-v2` cursor pagination** — mirror Elixir's cursor-based variant; O(1) at scale vs offset.
8. **Custom headers on download** — `:headers` option, parity with upload, for forwarding access-control or cache hints.
9. **Error mapping refinement** — standardize anomaly shape (`:supabase/code`, `:storage/code`, `:storage/message`) and map the common Storage error codes (`Duplicate`, `NotFound`, `AccessDenied`, `PayloadTooLarge`, …).
10. **Streaming upload polish** — once core supports it, ensure `InputStream` uploads don't buffer fully.

Deferred to v0.3.0+: TUS resumable uploads, S3 protocol (Storage v3 native S3 endpoint).

---

## realtime → v0.1.0

### Gap summary

Module at v0.0.0 today is a working skeleton with the core protocol already implemented: WebSocket transport (Hato), heartbeat, channel join/leave, postgres-changes subscribe with binding ids assigned at join, broadcast send/receive, presence track/untrack/state diff, multi-channel per connection, `Transport` protocol for testing. State machine uses `:idle → :joining → :joined → :errored | :leaving`.

Missing for a credible v0.1.0:
- Automatic reconnect with exponential backoff (currently no reconnect at all — drops stay dropped).
- `list-channels` helper.
- Documented lifecycle story (Integrant / Component / Mount example).

Deferred (v0.2.0+):
- Broadcast acknowledgment (`broadcast-with-ack`, `wait-for-ack`).
- Broadcast replay on private channels (`{:broadcast {:replay {:since …, :limit …}}}`).
- HTTP fallback for broadcast when WS is down.
- core.async / manifold streaming surface alongside callbacks.
- Token-refresh hook tied to auth module (`:access-token-fn` analog).
- Binary protocol v2 once server-side stable.

### Scope for v0.1.0 (initial release)

1. **Automatic reconnect** — exponential backoff (`2^n`, cap 10s), max attempts configurable, rejoins all previously-joined channels with stored bindings. Reference: `realtime-ex/lib/supabase/realtime/connection.ex:542-551`.
2. **`list-channels`** helper — returns currently-joined channels for a connection. Reference: `realtime-ex` v0.5.0 addition.
3. **Lifecycle docs** — README section showing Integrant component example and a plain `with-open`-style usage.
4. **`set-auth` flow polish** — explicit `(rt/set-auth conn new-token)` broadcasts `access_token` to all channels; document the manual refresh story until auth module integration.
5. **Test fixtures** — record-and-replay transport implementation in `test/` so downstream apps have a copy-paste mock.

### Scope for v0.2.0

6. **Broadcast acknowledgment** — `broadcast-with-ack`, `wait-for-ack` with timeout. Reference: `realtime-ex/lib/supabase/realtime.ex`.
7. **Broadcast replay** on private channels.
8. **HTTP fallback** for broadcast when socket is down. Reference: `realtime-ex/lib/supabase/realtime/http.ex`.
9. **`:access-token-fn`** — callback called before reconnect / periodically so app can hand back a fresh JWT (hooks into `supabase.auth/refresh-session`).
10. **core.async surface** — optional `(rt/sub-chan ch event-spec)` returning a core.async chan, alongside the callback API.

---

## functions → v0.1.0 (net-new module)

`functions-ex` exists in the Elixir org but no Clojure module yet. Scope a minimal v0.1.0:

1. **`invoke`** — POST `/functions/v1/{name}` with body (json or raw), headers, region selection (`x-region`), method override.
2. **Response decoding** — JSON, text, stream, byte-array based on `:response-as` (depends on core v0.5.0 streaming).
3. **Anomaly mapping** — function timeout, function not found, runtime error, relay error.
4. **Module scaffolding** — `deps.edn`, `build.clj`, `version.txt`, `README.md`, `CHANGELOG.md` matching the other modules.

Defer auth-aware invocations and queue/cron triggers (Supabase server-side feature, not SDK).

---

## Cross-cutting work

- **CI**: matrix per module (clj-kondo + tests), release-please for changelog/version automation.
- **Integration harness**: shared `test/` docker-compose for postgrest + auth + storage + realtime; reused by per-module integration suites.
- **Docs site**: cljdoc-friendly docstrings; one cookbook page per module.
- **Versioning convention**: each module ships independently; `core` floor pinned in each module's `deps.edn` (already started in 008119e).

## Ordering recommendation

1. **core 0.5.0 first** — unblocks Storage streaming/upload and PostgREST decode protocol.
2. **auth 0.2.0** in parallel — independent of core changes; biggest user-visible gap.
3. **postgrest 0.2.0** — small surface, can land alongside auth.
4. **storage 0.2.0** — waits on core 0.5.0 streaming/upload.
5. **realtime 0.1.0** — independent; can ship anytime once reconnect logic lands.
6. **functions 0.1.0** — last; benefits from core 0.5.0 streaming for response handling.
