(ns rems.event-notification.test-credentials
  (:require [clojure.test :refer [deftest is testing]]
            [rems.event-notification.credentials :as credentials])
  (:import [java.util Base64]))

(def ^:private test-key
  (.encodeToString (Base64/getEncoder) (byte-array 32)))

(deftest test-encrypt-decrypt
  (let [value {:access-token "test-token"
               :access-token-type "DPoP"
               :private-jwk {:d "private-material"}}
        envelope (credentials/encrypt test-key value)]
    (is (= 1 (:version envelope)))
    (is (not (re-find #"test-token|private-material" (pr-str envelope))))
    (is (= value (credentials/decrypt test-key envelope)))
    (testing "ciphertext tampering is rejected"
      (let [tampered (update envelope :ciphertext
                             #(str (if (= \A (first %)) "B" "A") (subs % 1)))]
        (is (thrown? Exception (credentials/decrypt test-key tampered)))))))

(deftest test-key-validation
  (is (credentials/validate-key! test-key))
  (is (thrown? clojure.lang.ExceptionInfo
               (credentials/validate-key! "not-base64")))
  (is (thrown? clojure.lang.ExceptionInfo
               (credentials/validate-key! (.encodeToString (Base64/getEncoder) (byte-array 16))))))