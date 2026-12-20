(ns supabase.postgrest.prefer
  "Helpers for composing the PostgREST `Prefer` request header.

  PostgREST reads the first value of a repeated preference, so a new
  value for an existing key must replace that key rather than be appended
  behind it."
  (:require [clojure.string :as str]
            [supabase.core.http :as http]))

(defn- preference-key
  "The case-folded key of a single preference, or nil for a token without
  `=`. Preference keys are compared case-insensitively."
  [preference]
  (when-let [separator (str/index-of preference "=")]
    (str/lower-case (subs preference 0 separator))))

(defn- split-preferences [value]
  (->> (str/split (or value "") #",")
       (map str/trim)
       (remove str/blank?)))

(defn- prefer-header-key
  "The request header key holding `Prefer`, regardless of its case."
  [req]
  (or (some (fn [[k _]]
              (when (= "prefer" (str/lower-case (str k))) k))
            (:headers req))
      "prefer"))

(defn apply-preferences
  "Applies `preferences` to the request's `Prefer` header.

  Existing preferences whose key is not being applied are kept. Every
  existing value for an applied key is removed, including values that came
  from the client headers, so each key ends up with a single value. Keys
  are compared case-insensitively; kept preferences are emitted verbatim."
  [req preferences]
  (if (empty? preferences)
    req
    (let [header-key (prefer-header-key req)
          keys (into #{} (map preference-key) preferences)
          kept (remove (fn [preference]
                         (contains? keys (preference-key preference)))
                       (split-preferences (get-in req [:headers header-key])))
          value (str/join ", " (concat kept preferences))]
      (http/with-headers req {header-key value}))))
