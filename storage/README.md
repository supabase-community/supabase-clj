# io.github.supabase-community/storage

Object storage integration for Supabase. Bucket CRUD, file upload/download,
public + signed URLs, list/move/copy/remove operations.

## Installation

```clojure
;; deps.edn
{:deps
 {io.github.supabase-community/core {:mvn/version "0.8.1"}
  io.github.supabase-community/storage {:mvn/version "0.7.1"}}} ;; x-release-please-version
```

## Quick Start

```clojure
(require '[supabase.core.client :as client]
         '[supabase.storage :as storage])

(def c (client/make-client "https://abc.supabase.co" "anon-key"))

;; Bucket CRUD
(storage/list-buckets c)
(storage/create-bucket c "avatars" {:public true})
(storage/get-bucket c "avatars")
(storage/update-bucket c "avatars" {:public false})
(storage/empty-bucket c "avatars")
(storage/delete-bucket c "avatars")

;; Per-bucket file operations via a storage instance
(def s (storage/from c "avatars"))

(storage/upload s "profile.png" my-bytes
                {:content-type "image/png" :upsert true})
(storage/download s "profile.png")  ;; JVM: byte[]; CLJS: js/Uint8Array
(storage/list-files s "folder/" {:limit 50})
(storage/exists? s "profile.png")
(storage/info s "profile.png")
(storage/move s {:from "a.png" :to "b.png"})
(storage/copy s {:from "a.png" :to "b.png"})
(storage/remove s ["a.png" "b.png"])

;; URLs
(storage/get-public-url s "profile.png")
(storage/create-signed-url s "profile.png" {:expires-in 60})
(storage/create-signed-urls s ["a.png" "b.png"] {:expires-in 60})
```

## ClojureScript

Storage supports ClojureScript. HTTP operations return `js/Promise` values
resolving to the same values as on the JVM, usually response or anomaly maps;
`exists?` resolves to a boolean. The pure constructors `from` and
`get-public-url` remain synchronous.

Uploads accept strings or `js/Uint8Array` on ClojureScript. On the JVM they
also accept `byte[]`, `InputStream`, and `File`. Downloads use
`:response-as :byte-array` by default on the JVM and can use
`:response-as :stream` for a `java.io.InputStream`; `:stream` is JVM-only.
On ClojureScript, `:response-as :byte-array` returns a `js/Uint8Array`.

Configure retries, event callbacks, transport, and logging on the client with
`:retries`, `:on-event`, `:transport`, and `:log?` passed to
`client/make-client`. Storage adds
`supabase-clj-storage/0.7.1` to the structured `x-client-info` header.

The storage module's `:cljs` alias uses shadow-cljs for its Node test build:

```clojure
;; deps.edn
{:deps {io.github.supabase-community/core
        {:mvn/version "0.8.1"}
        io.github.supabase-community/storage
        {:mvn/version "0.7.1"}}}

;; storage/deps.edn alias
{:cljs {:extra-paths ["test-cljs"]
        :extra-deps {thheller/shadow-cljs {:mvn/version "3.5.3"}}
        :main-opts ["-m" "shadow.cljs.devtools.cli"]}}

;; storage/shadow-cljs.edn test build
{:deps {:aliases [:cljs]}
 :builds {:node-test {:target :node-test
                      :output-to "target/node-tests.js"
                      :ns-regexp "-test$"}}}
```

From the `storage` directory, compile and run the test build with:

```bash
clojure -M:cljs compile node-test
node target/node-tests.js
```

## License

MIT
