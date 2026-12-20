(ns supabase.storage.platform
  "Portable URL and UTF-8 Base64 helpers for Storage."
  (:require [clojure.string :as str])
  #?(:clj (:import (java.io ByteArrayOutputStream)
                   (java.net IDN URLEncoder)
                   (java.nio.charset StandardCharsets)
                   (java.util Base64))))

(defn encode-uri-component
  "Percent-encodes `s` with encodeURIComponent semantics."
  [s]
  #?(:clj
     (-> (URLEncoder/encode (str s) StandardCharsets/UTF_8)
         (str/replace "+" "%20")
         (str/replace "%21" "!")
         (str/replace "%27" "'")
         (str/replace "%28" "(")
         (str/replace "%29" ")")
         (str/replace "%7E" "~"))
     :cljs
     (js/encodeURIComponent (str s))))

(defn encode-form-component
  "Encodes `s` as a UTF-8 application/x-www-form-urlencoded component."
  [s]
  #?(:clj
     (URLEncoder/encode (str s) StandardCharsets/UTF_8)
     :cljs
     (-> (js/encodeURIComponent (str s))
         (str/replace #"[!'()~]"
                      (fn [c]
                        (case c
                          "!" "%21"
                          "'" "%27"
                          "(" "%28"
                          ")" "%29"
                          "~" "%7E")))
         (str/replace "%20" "+"))))

(defn utf8-base64
  "Encodes a string as Base64 after converting it to UTF-8 bytes."
  [s]
  #?(:clj
     (.encodeToString (Base64/getEncoder)
                      (.getBytes (str s) StandardCharsets/UTF_8))
     :cljs
     (js/btoa (js/unescape (js/encodeURIComponent (str s))))))

;; ---------------------------------------------------------------------------
;; WHATWG-style URL parsing
;; ---------------------------------------------------------------------------

#?(:clj
   (defn- trim-c0-space
     "Trims leading and trailing C0 controls and spaces, as URL parsing does."
     [s]
     (let [n (count s)
           start (loop [i 0]
                   (if (and (< i n) (<= (int (.charAt s i)) 0x20))
                     (recur (inc i))
                     i))
           end (loop [i n]
                 (if (and (> i start) (<= (int (.charAt s (dec i))) 0x20))
                   (recur (dec i))
                   i))]
       (subs s start end))))

#?(:clj
   (defn- sanitize-url-input
     "Removes tab/newline characters and trims URL whitespace."
     [s]
     (-> s
         (str/replace #"[\t\n\r]" "")
         trim-c0-space)))

#?(:clj
   (def ^:private hex-digits
     (vec "0123456789ABCDEF")))

#?(:clj
   (defn- append-percent-byte
     [^StringBuilder out b]
     (.append out "%")
     (.append out (nth hex-digits (bit-and (bit-shift-right b 4) 0x0F)))
     (.append out (nth hex-digits (bit-and b 0x0F)))))

#?(:clj
   (defn- utf8-bytes
     [s]
     (.getBytes (str s) StandardCharsets/UTF_8)))

#?(:clj
   (defn- codepoint-utf8-bytes
     [cp]
     (utf8-bytes (String. (Character/toChars cp)))))

#?(:clj
   (defn- percent-decode-utf8
     "Decodes valid `%XX` byte escapes and interprets the result as UTF-8."
     [s]
     (let [bytes (utf8-bytes s)
           n (alength bytes)
           out (ByteArrayOutputStream.)]
       (loop [i 0]
         (when (< i n)
           (let [b (bit-and (aget bytes i) 0xFF)
                 hex? (and (= b 0x25)
                           (< (+ i 2) n)
                           (Character/digit (char (aget bytes (inc i))) 16)
                           (Character/digit (char (aget bytes (+ i 2))) 16))]
             (if hex?
               (let [hi (Character/digit (char (aget bytes (inc i))) 16)
                     lo (Character/digit (char (aget bytes (+ i 2))) 16)]
                 (.write out (bit-or (bit-shift-left hi 4) lo))
                 (recur (+ i 3)))
               (do
                 (.write out b)
                 (recur (inc i)))))))
       (String. (.toByteArray out) StandardCharsets/UTF_8))))

#?(:clj
   (defn- encode-codepoints
     "Percent-encodes every codepoint selected by `encode?`."
     [s encode?]
     (let [out (StringBuilder.)
           cps (.toArray (.codePoints (str s)))]
       (doseq [cp cps]
         (if (and (<= cp 0x7F) (not (encode? cp)))
           (.append out (char cp))
           (doseq [b (codepoint-utf8-bytes cp)]
             (append-percent-byte out (bit-and b 0xFF)))))
       (str out))))

#?(:clj
   (defn- path-encode?
     [cp]
     (or (<= cp 0x20)
         (>= cp 0x7F)
         (contains? #{0x22 0x23 0x3C 0x3E 0x3F 0x5E 0x60 0x7B 0x7D} cp))))

#?(:clj
   (defn- query-encode?
     [cp]
     (or (<= cp 0x20)
         (>= cp 0x7F)
         (contains? #{0x22 0x23 0x27 0x3C 0x3E} cp))))

#?(:clj
   (defn- fragment-encode?
     [cp]
     (or (<= cp 0x20)
         (>= cp 0x7F)
         (contains? #{0x22 0x3C 0x3E 0x60} cp))))

#?(:clj
   (defn- single-dot-segment?
     [segment]
     (boolean (re-matches #"(?i)^(?:\.|%2e)$" segment))))

#?(:clj
   (defn- double-dot-segment?
     [segment]
     (boolean (re-matches #"(?i)^(?:\.\.|\.%2e|%2e\.|%2e%2e)$" segment))))

#?(:clj
   (defn- normalize-path-segments
     "Resolves dot segments while preserving ordinary and empty path segments."
     [path special?]
     (let [path (if special? (str/replace path "\\" "/") path)
           path (if (str/blank? path) "/" path)
           path (if (str/starts-with? path "/") path (str "/" path))
           body (subs path 1)
           segments (vec (.split body "/" -1))
           last-index (dec (count segments))]
       (loop [remaining segments
              index 0
              result []]
         (if-let [segment (first remaining)]
           (let [trailing? (= index last-index)
                 result (cond
                          (double-dot-segment? segment)
                          (cond-> (if (seq result) (pop result) result)
                            trailing? (conj ""))

                          (single-dot-segment? segment)
                          (cond-> result
                            trailing? (conj ""))

                          :else
                          (conj result segment))]
             (recur (rest remaining) (inc index) result))
           result)))))

#?(:clj
   (defn- encode-path-segments
     [segments]
     (->> segments
          (map #(encode-codepoints % path-encode?))
          (str/join "/")
          (str "/"))))

#?(:clj
   (def ^:private special-schemes
     #{"ftp" "file" "http" "https" "ws" "wss"}))

#?(:clj
   (defn- normalize-host
     [host]
     (when (seq host)
       (let [host (percent-decode-utf8 host)]
         (when (seq host)
           (if (str/starts-with? host "[")
             (str/lower-case host)
             (try
               (str/lower-case (IDN/toASCII host IDN/ALLOW_UNASSIGNED))
               (catch Exception _
                 (str/lower-case host)))))))))

#?(:clj
   (defn- split-host-port
     [hostport]
     (if (str/starts-with? hostport "[")
       (let [close (str/index-of hostport "]")]
         (when close
           [(subs hostport 0 (inc close))
            (let [rest (subs hostport (inc close))]
              (when (and (seq rest) (str/starts-with? rest ":"))
                (subs rest 1)))]))
       (let [colon (str/last-index-of hostport ":")]
         (if (and colon (not (str/includes? (subs hostport 0 colon) ":")))
           [(subs hostport 0 colon) (subs hostport (inc colon))]
           [hostport nil])))))

#?(:clj
   (def ^:private default-ports
     {"ftp" "21" "http" "80" "https" "443" "ws" "80" "wss" "443"}))

#?(:clj
   (defn- authority->origin
     [scheme authority]
     (let [hostport (last (str/split authority #"@" -1))
           [host port] (split-host-port hostport)
           host (normalize-host host)
           port (when (and port
                           (seq port)
                           (not= port (get default-ports scheme)))
                  port)]
       (when (and (seq host)
                  (or (nil? port) (boolean (re-matches #"\d+" port))))
         (str scheme "://" host (when port (str ":" port)))))))

#?(:clj
   (def ^:private absolute-url-re
     #"^([A-Za-z][A-Za-z0-9+.-]*):(?://([^/\\?#]*))?([^?#]*)(?:\?([^#]*))?(?:#(.*))?$"))

#?(:clj
   (defn- jvm-url-parts
     [input]
     (when-let [[_ raw-scheme authority path query fragment]
                (re-matches absolute-url-re (sanitize-url-input input))]
       (let [scheme (str/lower-case raw-scheme)
             special? (contains? special-schemes scheme)]
         (when authority
           (when-let [origin (authority->origin scheme authority)]
             (let [segments (normalize-path-segments path special?)
                   pathname (encode-path-segments segments)
                   query (when query (encode-codepoints query query-encode?))
                   fragment (when fragment
                              (encode-codepoints fragment fragment-encode?))]
               {:origin origin
                :pathname pathname
                :href (str origin pathname
                           (when query (str "?" query))
                           (when fragment (str "#" fragment)))})))))))

(defn url-parts
  "Parses an absolute URL into normalized `{:origin :pathname :href}` parts
  following WHATWG URL semantics, or returns nil when the input is invalid."
  [input]
  #?(:clj
     (when (string? input)
       (jvm-url-parts input))
     :cljs
     (when (string? input)
       (try
         (let [url (js/URL. input)]
           {:origin (.-origin url)
            :pathname (.-pathname url)
            :href (.-href url)})
         (catch :default _
           nil)))))
