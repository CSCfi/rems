(ns rems.event-notification
  (:require [clj-http.client :as http]
            [clj-time.core :as time]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [mount.core :as mount]
            [rems.api.schema :as schema]
            [rems.common.util :refer [getx]]
            [rems.config]
            [rems.auth.dpop :as dpop]
            [rems.context :as context]
            [rems.db.applications]
            [rems.db.outbox]
            [rems.event-notification.credentials :as credentials]
            [rems.json :as json]
            [rems.scheduler :as scheduler]))

(def ^:private default-timeout 60)

(defn- header-value [headers key]
  (some (fn [[header-key value]]
          (when (= (str/lower-case key)
                   (str/lower-case (if (keyword? header-key)
                                     (name header-key)
                                     header-key)))
            value))
        headers))

(defn- nonce-challenge [response]
  (let [nonce (header-value (:headers response) "dpop-nonce")
        www-authenticate (header-value (:headers response) "www-authenticate")
        body (try (json/parse-string (:body response)) (catch Exception _ nil))]
    (when (and (#{400 401} (:status response))
               nonce
               (or (= "use_dpop_nonce" (:error body))
                   (and www-authenticate
                        (str/includes? www-authenticate "use_dpop_nonce"))))
      nonce)))

(defn- remove-authorization-header [headers]
  (into {}
        (remove (fn [[header-key _]]
                  (= "authorization"
                     (str/lower-case (if (keyword? header-key)
                                       (name header-key)
                                       header-key))))
                headers)))

(defn- put-with-dpop [url options token private-jwk]
  (loop [nonce nil
         retried? false]
    (let [request-options (-> options
                              (assoc :throw-exceptions false
                                     :follow-redirects false)
                              (update :headers (fnil assoc {})
                                      "Authorization" (str "DPoP " token)
                                      "DPoP" (dpop/proof {:private-jwk private-jwk
                                                          :url url
                                                          :method "PUT"
                                                          :access-token token
                                                          :nonce nonce})))
          response (http/put url request-options)
          challenge-nonce (nonce-challenge response)]
      (if (and challenge-nonce (not retried?))
        (recur challenge-nonce true)
        response))))

(defn- oidc-credentials-from-request []
  (let [request (when (bound? #'context/*request*) context/*request*)
        session (:session request)
        token (:access-token session)
        token-type (:access-token-type session)
        private-jwk (:access-token-dpop-private-jwk session)]
    (when (and token (#{"Bearer" "DPoP"} token-type)
               (or (= "Bearer" token-type) private-jwk))
      (cond-> {:access-token token
               :access-token-type token-type}
        private-jwk (assoc :access-token-dpop-private-jwk private-jwk)))))

(defn- notify! [target body & [encrypted-credentials]]
  (log/info "Sending event notification for event" (select-keys body [:event/id :application/id :event/type :event/time])
            "to" (:url target))
  (try
    (let [url (getx target :url)
          timeout-ms (* 1000 (get target :timeout default-timeout))
          notification-credentials (when encrypted-credentials
                                     (credentials/decrypt (:event-notification-credentials-encryption-key rems.config/env)
                                                          encrypted-credentials))
          token (:access-token notification-credentials)
          token-type (:access-token-type notification-credentials)
          private-jwk (:access-token-dpop-private-jwk notification-credentials)
          headers (if (:send-access-token? target)
                    (remove-authorization-header (:headers target))
                    (:headers target))
          options {:body (json/generate-string body)
                   :throw-exceptions false
                   :content-type :json
                   :headers headers
                   :socket-timeout timeout-ms
                   :conn-timeout timeout-ms}
          response (cond
                     (and token (= "DPoP" token-type) private-jwk)
                     (put-with-dpop url options token private-jwk)

                     (and token (= "DPoP" token-type))
                     (throw (ex-info "Missing DPoP key for event notification" {}))

                     (and token (= "Bearer" token-type))
                     (http/put url (-> options
                                       (assoc :follow-redirects false)
                                       (update :headers (fnil assoc {})
                                               "Authorization" (str "Bearer " token))))

                     :else
                     (http/put url options))
          status (:status response)]

      (if (= 200 status)
        (log/infof "Sent event notification for event %s -> %s" (select-keys body [:event/id :application/id :event/type :event/time]) status)
        (do
          (log/error "Event notification response status" status)
          (str "failed: " status))))

    (catch Exception e
      (log/error "Event notification failed" e)
      "failed: exception")))

(defn process-outbox! []
  ;; TODO if we want to guarantee event ordering, we need fetch all
  ;; outbox entries here, and pick the one with the lowest outbox id
  ;; or event id, and do nothing if it isn't due yet.
  ;;
  ;; This can be done per target url or globally.
  (log/debug "Trying to send notifications")
  (let [due-notifications (rems.db.outbox/get-due-entries :event-notification)]
    (log/debug (str "Notifications due: " (count due-notifications)))
    (doseq [entry due-notifications]
      (if-let [error (notify! (get-in entry [:outbox/event-notification :target])
                              (get-in entry [:outbox/event-notification :body])
                              (get-in entry [:outbox/event-notification :credentials]))]
        (let [entry (rems.db.outbox/attempt-failed! entry error)]
          (when-not (:outbox/next-attempt entry)
            (log/warn "all attempts to send event notification id " (:outbox/id entry) "failed")))
        (rems.db.outbox/attempt-succeeded! (:outbox/id entry))))))

(mount/defstate event-notification-poller
  :start (scheduler/start! "event-notification-poller" process-outbox! (.toStandardDuration (time/seconds 10)))
  :stop (scheduler/stop! event-notification-poller))

(defn- add-to-outbox! [target body event-credentials]
  (rems.db.outbox/put! {:outbox/type :event-notification
                        :outbox/deadline (time/plus (time/now) (time/days 1)) ;; hardcoded for now
                        :outbox/event-notification {:target target
                                                    :body body
                                                    :credentials (when event-credentials
                                                                   (credentials/encrypt
                                                                    (:event-notification-credentials-encryption-key rems.config/env)
                                                                    event-credentials))}}))

(defn wants? [target event]
  (let [whitelist (:event-types target)]
    (or (empty? whitelist)
        (some? (some #{(:event/type event)} whitelist)))))

(deftest test-wants?
  (let [target {:url "whatever" :event-types [:application.event/submitted :application.event/approved]}]
    (is (false? (wants? target {:event/type :application.event/created})))
    (is (true? (wants? target {:event/type :application.event/submitted})))
    (is (true? (wants? target {:event/type :application.event/approved}))))
  (let [target {:url "whatever" :event-types []}]
    (is (true? (wants? target {:event/type :application.event/created})))
    (is (true? (wants? target {:event/type :application.event/submitted})))
    (is (true? (wants? target {:event/type :application.event/approved})))))

(defn queue-notifications! [events]
  (when-let [targets (seq (get rems.config/env :event-notification-targets))]
    (doseq [event events
            :let [application-part (delay {:event/application (rems.db.applications/get-application (:application/id event))})]
            target targets
            :when (wants? target event)
            :let [body (merge event
                              (when (:send-application? target true)
                                @application-part))
                  event-credentials (when (:send-access-token? target)
                                      (oidc-credentials-from-request))]]
      (add-to-outbox! target body event-credentials))))
