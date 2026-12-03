(ns rems.auth.dpop
  (:require [buddy.core.keys :as keys]
            [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [rems.json :as json])
  (:import [java.net URI]
           [java.security KeyPairGenerator MessageDigest]
           [java.util Base64]
           [java.security.spec ECGenParameterSpec]
           [java.time Instant]))

(defn generate-keypair []
  (let [generator (KeyPairGenerator/getInstance "EC")]
    (.initialize generator (ECGenParameterSpec. "secp256r1"))
    (let [keypair (.generateKeyPair generator)
          private-jwk (keys/jwk (.getPrivate keypair) (.getPublic keypair))
          public-jwk (keys/public-key->jwk (.getPublic keypair))]
      {:private-jwk private-jwk
       :public-jwk public-jwk
       :thumbprint (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                    (keys/jwk-thumbprint public-jwk))})))

(defn normalize-jwk [jwk]
  (cond
    (nil? jwk) nil
    (string? jwk) (normalize-jwk (json/parse-string jwk))
    (map? jwk) (into {} (map (fn [[k v]]
                               [(if (keyword? k) k (keyword k)) v])
                             jwk))
    :else (throw (ex-info "OIDC DPoP JWK must be a JSON object" {}))))

(defn keypair [private-jwk public-jwk]
  (let [private-jwk (normalize-jwk private-jwk)
        public-jwk (normalize-jwk public-jwk)
        key-parameters [:kty :crv :x :y]]
    (when-not (and private-jwk public-jwk)
      (throw (ex-info "OIDC DPoP requires both private and public JWKs" {})))
    (when-not (and (= "EC" (:kty private-jwk) (:kty public-jwk))
                   (= "P-256" (:crv private-jwk) (:crv public-jwk))
                   (string? (:d private-jwk))
                   (every? string? (map private-jwk [:x :y]))
                   (every? string? (map public-jwk [:x :y]))
                   (not (contains? public-jwk :d))
                   (= (select-keys private-jwk key-parameters)
                      (select-keys public-jwk key-parameters)))
      (throw (ex-info "OIDC DPoP private and public JWKs must be a matching P-256 key pair" {})))
    (let [private-key (keys/jwk->private-key private-jwk)
          public-key (keys/jwk->public-key public-jwk)
          validation-token (jwt/sign {:dpop-keypair-valid true} private-key {:alg :es256})]
      (when-not (= {:dpop-keypair-valid true}
                   (jwt/unsign validation-token public-key {:alg :es256}))
        (throw (ex-info "OIDC DPoP private and public JWKs do not form a key pair" {})))
      {:private-jwk private-jwk
       :public-jwk public-jwk
       :thumbprint (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                    (keys/jwk-thumbprint public-jwk))})))

(defn- proof-uri [url]
  (let [uri (URI. url)
        path (.getRawPath uri)]
    (str (.getScheme uri) "://" (.getRawAuthority uri) (if (seq path) path "/"))))

(defn- access-token-hash [access-token]
  (-> (MessageDigest/getInstance "SHA-256")
      (.digest (.getBytes ^String access-token "US-ASCII"))
      (->> (.encodeToString (.withoutPadding (Base64/getUrlEncoder))))))

(defn proof
  "Create a DPoP proof JWT for an HTTP request."
  [{:keys [private-jwk url method access-token nonce now]}]
  (let [public-jwk (dissoc private-jwk :d)
        claims (cond-> {:jti (str (java.util.UUID/randomUUID))
                        :htm (str/upper-case method)
                        :htu (proof-uri url)
                        :iat (or now (.getEpochSecond (Instant/now)))}
                 access-token (assoc :ath (access-token-hash access-token))
                 nonce (assoc :nonce nonce))]
    (jwt/sign claims (keys/jwk->private-key private-jwk)
              {:alg :es256
               :header {:typ "dpop+jwt"
                        :jwk public-jwk}})))