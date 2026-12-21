(ns rems.auth.test-dpop
  (:require [buddy.core.keys :as keys]
            [buddy.sign.jwt :as jwt]
            [clojure.test :refer [deftest is]]
            [rems.auth.dpop :as dpop]
            [rems.jwt :as rems-jwt])
  (:import [java.security MessageDigest]
           [java.util Base64]))

(defn- access-token-hash [access-token]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String access-token "US-ASCII"))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(deftest test-generate-keypair
  (let [{:keys [private-jwk public-jwk thumbprint]} (dpop/generate-keypair)]
    (is (= "EC" (:kty public-jwk)))
    (is (= "P-256" (:crv public-jwk)))
    (is (not (contains? public-jwk :d)))
    (is (contains? private-jwk :d))
    (is (string? thumbprint))))

(deftest test-generate-many-keypairs
  (dotimes [_ 200]
    (let [{:keys [private-jwk public-jwk thumbprint]} (dpop/generate-keypair)]
      (is (string? thumbprint))
      (is (= private-jwk (:private-jwk (dpop/keypair private-jwk public-jwk)))))))

(deftest test-configured-keypair
  (let [{:keys [private-jwk public-jwk thumbprint]} (dpop/generate-keypair)
        other-private-jwk (:private-jwk (dpop/generate-keypair))
        configured-keypair (dpop/keypair (rems.json/generate-string private-jwk)
                                         (into {} (map (fn [[k v]] [(name k) v]) public-jwk)))]
    (is (= private-jwk (:private-jwk configured-keypair)))
    (is (= public-jwk (:public-jwk configured-keypair)))
    (is (= thumbprint (:thumbprint configured-keypair)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"matching P-256"
                          (dpop/keypair private-jwk (dissoc public-jwk :x))))
    (is (thrown? Exception
                 (dpop/keypair (assoc private-jwk :d (:d other-private-jwk))
                               public-jwk)))))

(deftest test-proof
  (let [{:keys [private-jwk]} (dpop/generate-keypair)
        access-token "access-token"
        proof-jwt (dpop/proof {:private-jwk private-jwk
                               :url "https://example.test/resource?query=ignored#fragment"
                               :method "put"
                               :access-token access-token
                               :nonce "server-nonce"
                               :now 1234})
        header (jwt/decode-header proof-jwt)
        claims (second (rems-jwt/show proof-jwt))]
    (is (= :es256 (:alg header)))
    (is (= "dpop+jwt" (:typ header)))
    (is (= "P-256" (get-in header [:jwk :crv])))
    (is (not (contains? (:jwk header) :d)))
    (is (= {:htm "PUT"
            :htu "https://example.test/resource"
            :iat 1234
            :nonce "server-nonce"
            :ath (access-token-hash access-token)}
           (select-keys claims [:htm :htu :iat :nonce :ath])))
    (is (string? (:jti claims)))
    (is (= claims
           (jwt/unsign proof-jwt
                       (keys/jwk->public-key (:jwk header))
                       {:alg :es256})))))