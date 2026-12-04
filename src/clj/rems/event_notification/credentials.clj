(ns rems.event-notification.credentials
  (:require [buddy.core.nonce :as nonce]
            [buddy.sign.jwe :as jwe]
            [rems.json :as json]))

(defonce ^:private encryption-key (nonce/random-bytes 32))
(def ^:private jwe-options {:alg :dir :enc :a256gcm})

(defn encrypt [credentials]
  (jwe/encrypt (json/generate-string credentials)
               encryption-key
               jwe-options))

(defn decrypt [encrypted-credentials]
  (json/parse-string (jwe/decrypt encrypted-credentials
                                  encryption-key
                                  jwe-options)))
