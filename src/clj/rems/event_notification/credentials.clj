(ns rems.event-notification.credentials
  (:require [buddy.core.nonce :as nonce]
            [rems.json :as json])
  (:import [java.nio.charset StandardCharsets]
           [java.util Base64]
           [javax.crypto Cipher]
           [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(def ^:private aad (.getBytes "rems-event-notification-credentials-v1" StandardCharsets/UTF_8))

(defn- decode-key [encoded-key]
  (when-not (string? encoded-key)
    (throw (ex-info "Expected :event-notification-credentials-encryption-key to be a base64-encoded string" {})))
  (let [key (try
              (.decode (Base64/getDecoder) ^String encoded-key)
              (catch IllegalArgumentException _
                (throw (ex-info "Event notification credential encryption key must be base64" {}))))]
    (when-not (= 32 (alength key))
      (throw (ex-info "Event notification credential encryption key must decode to 32 bytes" {})))
    key))

(defn validate-key! [encoded-key]
  (decode-key encoded-key)
  true)

(defn encrypt [encoded-key credentials]
  (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
        iv (nonce/random-bytes 12)]
    (.init cipher Cipher/ENCRYPT_MODE
           (SecretKeySpec. (decode-key encoded-key) "AES")
           (GCMParameterSpec. 128 iv))
    (.updateAAD cipher aad)
    {:version 1
     :iv (.encodeToString (Base64/getEncoder) iv)
     :ciphertext (.encodeToString (Base64/getEncoder)
                                  (.doFinal cipher (.getBytes (json/generate-string credentials)
                                                              StandardCharsets/UTF_8)))}))

(defn decrypt [encoded-key envelope]
  (when-not (= 1 (:version envelope))
    (throw (ex-info "Unsupported event notification credential envelope" {})))
  (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
        iv (.decode (Base64/getDecoder) ^String (:iv envelope))
        ciphertext (.decode (Base64/getDecoder) ^String (:ciphertext envelope))]
    (.init cipher Cipher/DECRYPT_MODE
           (SecretKeySpec. (decode-key encoded-key) "AES")
           (GCMParameterSpec. 128 iv))
    (.updateAAD cipher aad)
    (json/parse-string (String. (.doFinal cipher ciphertext) StandardCharsets/UTF_8))))