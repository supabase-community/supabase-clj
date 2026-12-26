# Changelog

## [0.8.3](https://github.com/supabase-community/supabase-clj/compare/auth-v0.8.2...auth-v0.8.3) (2026-12-26)


### Bug Fixes

* **auth:** return stable anomaly for malformed JWT JSON ([4705a8d](https://github.com/supabase-community/supabase-clj/commit/4705a8d3b9dd0420a1827ba2c0bf1d4457347056))

## [0.8.2](https://github.com/supabase-community/supabase-clj/compare/auth-v0.8.1...auth-v0.8.2) (2026-12-04)


### Bug Fixes

* **auth:** silence clojurescript infer warnings ([df6137e](https://github.com/supabase-community/supabase-clj/commit/df6137e4ba61910c48972e4af7bfcb4905a5e8bb))


### Documentation

* refresh module guides and cookbook ([c0c93bc](https://github.com/supabase-community/supabase-clj/commit/c0c93bc3a573d90db2f5b82eb917c5c78ff26aa8))

## [0.8.1](https://github.com/supabase-community/supabase-clj/compare/auth-v0.8.0...auth-v0.8.1) (2026-11-05)


### Bug Fixes

* **auth:** register module client info ([61fbe9a](https://github.com/supabase-community/supabase-clj/commit/61fbe9abf6af8e1539d64e594611d0e1f82cd2ce))

## [0.8.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.7.0...auth-v0.8.0) (2026-10-22)


### Features

* **auth:** passkey api, oauth 2.1 server consent, recovery code regeneration ([#59](https://github.com/supabase-community/supabase-clj/issues/59)) ([a5e1f7f](https://github.com/supabase-community/supabase-clj/commit/a5e1f7f98b4bc977fbcf5b7987485c1324de6d09))

## [0.7.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.6.0...auth-v0.7.0) (2026-09-30)


### Features

* **auth:** ClojureScript support via CLJC split + session-store ([#55](https://github.com/supabase-community/supabase-clj/issues/55)) ([d77cfa0](https://github.com/supabase-community/supabase-clj/commit/d77cfa090ed931fd8437d01bd2f85fda20c07502))

## [0.6.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.5.0...auth-v0.6.0) (2026-09-22)


### Features

* **auth:** MFA recovery codes, enroll rollback for failed webauthn registration ([2ef43d1](https://github.com/supabase-community/supabase-clj/commit/2ef43d13a5611707c1805c1e4def865c5703dca6))

## [0.5.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.4.0...auth-v0.5.0) (2026-08-27)


### Features

* **auth:** custom-claims allowlist, OAuth grants, current-password, error polish ([fd51395](https://github.com/supabase-community/supabase-clj/commit/fd513956f19bfd4b5d15138385874f6e8d62d088))

## [0.4.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.3.0...auth-v0.4.0) (2026-07-20)


### Features

* **auth:** admin custom provider management ([#22](https://github.com/supabase-community/supabase-clj/issues/22)) ([d8ab025](https://github.com/supabase-community/supabase-clj/commit/d8ab025958eeb1b367080725b75b1f96f06e44e3))
* **auth:** admin identity management ([#20](https://github.com/supabase-community/supabase-clj/issues/20)) ([a7e778e](https://github.com/supabase-community/supabase-clj/commit/a7e778e2296c789a8c9eb7ef126c95a3700a451c))
* **auth:** admin OAuth client management ([#21](https://github.com/supabase-community/supabase-clj/issues/21)) ([fd63754](https://github.com/supabase-community/supabase-clj/commit/fd6375496e58610138991b088a972c956e363114))
* **auth:** ring authentication middleware ([#24](https://github.com/supabase-community/supabase-clj/issues/24)) ([43524dc](https://github.com/supabase-community/supabase-clj/commit/43524dcd7802412b84f88befa85bcb01f3730c8f))
* **auth:** session refresh helpers ([#23](https://github.com/supabase-community/supabase-clj/issues/23)) ([26c2ab1](https://github.com/supabase-community/supabase-clj/commit/26c2ab185e73b75b7d9b4045a009d115c9f9656f))

## [0.3.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.2.0...auth-v0.3.0) (2026-07-16)


### Features

* **auth:** admin MFA factor management ([#19](https://github.com/supabase-community/supabase-clj/issues/19)) ([93b5e7d](https://github.com/supabase-community/supabase-clj/commit/93b5e7d3805e375f7220abbad2c19d54c9749b6a))
* **auth:** MFA enroll/challenge/verify lifecycle ([#17](https://github.com/supabase-community/supabase-clj/issues/17)) ([81b7166](https://github.com/supabase-community/supabase-clj/commit/81b716672d5ab9ce4f8792c43965642e7f1bab89))

## [0.2.0](https://github.com/supabase-community/supabase-clj/compare/auth-v0.1.0...auth-v0.2.0) (2026-06-24)


### Features

* **auth:** session/identity lifecycle, get-claims, admin API ([36beaaf](https://github.com/supabase-community/supabase-clj/commit/36beaaf694cef9f2364698867d8671537d1446d5))
