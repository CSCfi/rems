(ns rems.event-notification.test-credentials
  (:require [buddy.core.nonce :as nonce]
            [buddy.sign.jwe :as jwe]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [rems.event-notification.credentials :as credentials]))

(deftest test-encrypt-decrypt
  (let [value {:access-token "test-token"
               :access-token-type "DPoP"
               :private-jwk {:d "private-material"}}
        envelope (credentials/encrypt value)]
    (is (= :dir (:alg (jwe/decode-header envelope))))
    (is (= :a256gcm (:enc (jwe/decode-header envelope))))
    (is (not (re-find #"test-token|private-material" envelope)))
    (is (= value (credentials/decrypt envelope)))
    (testing "ciphertext tampering is rejected"
      (let [parts (str/split envelope #"\." -1)
            ciphertext (nth parts 3)
            tampered (str/join "." (assoc (vec parts) 3
                                          (str (if (= \A (first ciphertext)) "B" "A")
                                               (subs ciphertext 1))))]
        (is (thrown? Exception (credentials/decrypt tampered)))))))

(deftest test-ciphertext-from-another-process-cannot-be-decrypted
  (let [other-process-envelope (jwe/encrypt "{\"access-token\":\"test-token\"}"
                                            (nonce/random-bytes 32)
                                            {:alg :dir :enc :a256gcm})]
    (is (thrown? Exception (credentials/decrypt other-process-envelope)))))
