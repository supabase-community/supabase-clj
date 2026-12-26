# Changelog

## [0.8.1](https://github.com/supabase-community/supabase-clj/compare/storage-v0.8.0...storage-v0.8.1) (2026-12-26)


### Bug Fixes

* **storage:** enforce object URL boundaries ([bf9f49e](https://github.com/supabase-community/supabase-clj/commit/bf9f49e3eb2d920b3347f5310331430fb30e34db))

## [0.8.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.7.1...storage-v0.8.0) (2026-12-04)


### Features

* **storage:** add CLJC foundation ([09de173](https://github.com/supabase-community/supabase-clj/commit/09de1731ad9e5d9fb1bec3e7ed29dce663640532))
* **storage:** complete clojurescript support ([73913da](https://github.com/supabase-community/supabase-clj/commit/73913dae2a8df50b7def004bbc47f2087e79da2d))


### Documentation

* refresh module guides and cookbook ([c0c93bc](https://github.com/supabase-community/supabase-clj/commit/c0c93bc3a573d90db2f5b82eb917c5c78ff26aa8))

## [0.7.1](https://github.com/supabase-community/supabase-clj/compare/storage-v0.7.0...storage-v0.7.1) (2026-11-16)


### Bug Fixes

* **storage:** preserve retry headers and register client info ([5ba0bdc](https://github.com/supabase-community/supabase-clj/commit/5ba0bdc8a01b3cfb8245be0a52504af4e514127b))

## [0.7.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.6.0...storage-v0.7.0) (2026-10-22)


### Features

* **storage:** support content-encoding on uploads ([#60](https://github.com/supabase-community/supabase-clj/issues/60)) ([3b184af](https://github.com/supabase-community/supabase-clj/commit/3b184afbd36938092de9c71f963d677ff7d77f72))

## [0.6.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.5.0...storage-v0.6.0) (2026-09-22)


### Features

* **storage:** bucket lifecycle rules, object versioning, topK 10k ([7c17740](https://github.com/supabase-community/supabase-clj/commit/7c17740ecc7ae4bce0147531e350a5e45584f90d))

## [0.5.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.4.0...storage-v0.5.0) (2026-08-31)


### Features

* **storage:** purge-cache, list-buckets options, cache-nonce ([d1ca5c5](https://github.com/supabase-community/supabase-clj/commit/d1ca5c53ead3caf447f2e83952fbdfac7ebe1f04))

## [0.4.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.3.0...storage-v0.4.0) (2026-07-28)


### Features

* **storage:** analytics buckets ([#36](https://github.com/supabase-community/supabase-clj/issues/36)) ([81c0d98](https://github.com/supabase-community/supabase-clj/commit/81c0d9884ccef57779f4e28bb07d8adafb0768a6))

## [0.3.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.2.0...storage-v0.3.0) (2026-07-28)


### Features

* **storage:** vector buckets ([#32](https://github.com/supabase-community/supabase-clj/issues/32)) ([bf348dc](https://github.com/supabase-community/supabase-clj/commit/bf348dcc695994f7327b43d9015d2ce661658ff0))

## [0.2.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.1.0...storage-v0.2.0) (2026-06-20)


### Features

* **storage:** metadata, update, signed uploads, transforms, streaming, list-v2 ([#11](https://github.com/supabase-community/supabase-clj/issues/11)) ([c2639ed](https://github.com/supabase-community/supabase-clj/commit/c2639ed9701c28549530a0be77c9d2547680b72e))

## [0.1.0](https://github.com/supabase-community/supabase-clj/compare/storage-v0.0.0...storage-v0.1.0) (2026-05-05)

### Features

- bucket CRUD: `list-buckets`, `get-bucket`, `create-bucket`, `update-bucket`, `empty-bucket`, `delete-bucket`
- storage instance via `from` for per-bucket file operations
- file ops: `list-files`, `remove`, `move`, `copy`, `info`, `exists?`, `upload`, `download`
- URLs: `get-public-url`, `create-signed-url`, `create-signed-urls`
