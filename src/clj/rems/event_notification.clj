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

(defn- oidc-credentials-from-request [event]
  (let [request (when (bound? #'context/*request*) context/*request*)
        session (:session request)
        token (:access-token session)
        token-type (:access-token-type session)
        private-jwk (:access-token-dpop-private-jwk session)
        expires-at (:access-token-expires-at session)]
    (when (and (not (:uses-valid-api-key? request))
               (= (:event/actor event) (get-in session [:identity :userid]))
               token
               (number? expires-at)
               (#{"Bearer" "DPoP"} token-type)
               (or (= "Bearer" token-type) private-jwk))
      (cond-> {:access-token token
               :access-token-type token-type
               :access-token-expires-at expires-at}
        private-jwk (assoc :access-token-dpop-private-jwk private-jwk)))))

(defn- notify! [target body & [encrypted-credentials]]
  (log/info "Sending event notification for event" (select-keys body [:event/id :application/id :event/type :event/time])
            "to" (:url target))
  (try
    (let [url (getx target :url)
          timeout-ms (* 1000 (get target :timeout default-timeout))
          credential-result (when encrypted-credentials
                              (try
                                {:credentials (credentials/decrypt encrypted-credentials)}
                                (catch Exception e
                                  (log/error "Unable to decrypt event notification credentials" e)
                                  {:decryption-error e})))
          notification-credentials (:credentials credential-result)
          token (:access-token notification-credentials)
          token-type (:access-token-type notification-credentials)
          private-jwk (:access-token-dpop-private-jwk notification-credentials)
          expires-at (:access-token-expires-at notification-credentials)
          options {:body (json/generate-string body)
                   :throw-exceptions false
                   :content-type :json
                   :headers (:headers target)
                   :socket-timeout timeout-ms
                   :conn-timeout timeout-ms}
          now (time/now)]
      (cond
        (:decryption-error credential-result)
        {:fatal? true :error "event notification credentials could not be decrypted"}

        (and encrypted-credentials (not (number? expires-at)))
        {:fatal? true :error "event notification credentials have no token expiry"}

        (and encrypted-credentials (<= (long expires-at) (.getMillis now)))
        {:fatal? true :error "event notification access token has expired"}

        (and token (= "DPoP" token-type) (nil? private-jwk))
        {:fatal? true :error "event notification DPoP credentials have no private key"}

        :else
        (let [response (cond
                         (and token (= "DPoP" token-type) private-jwk)
                         (put-with-dpop url options token private-jwk)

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
              (str "failed: " status))))))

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
      (let [result (notify! (get-in entry [:outbox/event-notification :target])
                            (get-in entry [:outbox/event-notification :body])
                            (get-in entry [:outbox/event-notification :credentials]))]
        (cond
          (:fatal? result)
          (let [entry (update-in entry [:outbox/event-notification] dissoc :credentials)]
            (rems.db.outbox/attempt-failed-fatally! entry (:error result))
            (log/warn "Giving up on event notification id" (:outbox/id entry) (:error result)))

          result
          (let [entry (rems.db.outbox/attempt-failed! entry result)]
            (when-not (:outbox/next-attempt entry)
              (log/warn "all attempts to send event notification id " (:outbox/id entry) "failed")))

          :else
          (rems.db.outbox/attempt-succeeded! (:outbox/id entry)))))))

(mount/defstate event-notification-poller
  :start (scheduler/start! "event-notification-poller" process-outbox! (.toStandardDuration (time/seconds 10)))
  :stop (scheduler/stop! event-notification-poller))

(defn- add-to-outbox! [target body event-credentials]
  (let [deadline (time/plus (time/now) (time/days 1))
        token-expiration (when-let [expires-at (:access-token-expires-at event-credentials)]
                           (org.joda.time.DateTime. (long expires-at)))
        deadline (if (and token-expiration (.isBefore token-expiration deadline))
                   token-expiration
                   deadline)]
    (rems.db.outbox/put! {:outbox/type :event-notification
                          :outbox/deadline deadline
                          :outbox/event-notification {:target target
                                                      :body body
                                                      :credentials (when event-credentials
                                                                     (credentials/encrypt event-credentials))}})))

(defn wants? [target event]
  (let [whitelist (:event-types target)]
    (or (empty? whitelist)
        (some? (some #{(:event/type event)} whitelist)))))

(defn- wants-access-token? [target event]
  (if (contains? target :access-token-event-types)
    (some? (some #{(:event/type event)} (:access-token-event-types target)))
    (and (:send-access-token? target)
         (wants? target event))))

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
                  event-credentials (when (wants-access-token? target event)
                                      (oidc-credentials-from-request event))]]
      (add-to-outbox! target body event-credentials))))
