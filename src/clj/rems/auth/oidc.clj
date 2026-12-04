(ns rems.auth.oidc
  (:require [clj-http.client :as http]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [compojure.core :refer [GET defroutes]]
            [medley.core :refer [find-first]]
            [rems.common.util :refer [andstr getx]]
            [rems.config :refer [env oidc-configuration]]
            [rems.auth.dpop :as dpop]
            [rems.db.user-mappings]
            [rems.ga4gh :as ga4gh]
            [rems.json :as json]
            [rems.jwt :as jwt]
            [rems.plugins :as plugins]
            [rems.service.users]
            [ring.util.response :refer [redirect]])
  (:import [java.util UUID]
           [java.time Instant]))

(defn maybe-create-oidc-csrf-token []
  (case (get env :oidc-use-state)
    :csrf-token (str (UUID/randomUUID))

    nil))

(defn- oidc-dpop-enabled? []
  (= :oidc+dpop (:authentication env)))

(defn login-url [{:keys [oidc-csrf-token dpop-jkt]}]
  (str (:authorization_endpoint oidc-configuration)
       "?response_type=code"
       "&client_id=" (getx env :oidc-client-id)
       "&redirect_uri=" (getx env :public-url) "oidc-callback"
       "&scope=" (getx env :oidc-scopes)
       (getx env :oidc-additional-authorization-parameters)
       (andstr "&dpop_jkt=" dpop-jkt)
       (andstr "&state=" oidc-csrf-token)))

(defn- response-header [response header-name]
  (some (fn [[header-key value]]
          (when (= (str/lower-case header-name)
                   (str/lower-case (if (keyword? header-key)
                                     (name header-key)
                                     header-key)))
            value))
        (:headers response)))

(defn- response-body-map [response]
  (try
    (json/parse-string (:body response))
    (catch Exception _ nil)))

(defn- dpop-nonce-challenge [response]
  (let [status (:status response)
        nonce (response-header response "dpop-nonce")
        error (:error (response-body-map response))
        www-authenticate (response-header response "www-authenticate")]
    (when (and (#{400 401} status)
               nonce
               (or (= "use_dpop_nonce" error)
                   (and www-authenticate (str/includes? www-authenticate "use_dpop_nonce"))))
      nonce)))

(defn- request-with-dpop [request-fn url method access-token private-jwk options]
  (loop [nonce nil
         retried? false]
    (let [request-options (-> options
                              (assoc :throw-exceptions false
                                     :follow-redirects false)
                              (update :headers (fnil assoc {})
                                      "DPoP" (dpop/proof {:private-jwk private-jwk
                                                          :url url
                                                          :method method
                                                          :access-token access-token
                                                          :nonce nonce})))
          response (request-fn request-options)
          challenge-nonce (dpop-nonce-challenge response)]
      (if (and challenge-nonce (not retried?))
        (recur challenge-nonce true)
        response))))

(defn- ensure-success-response [response description]
  (when-let [status (:status response)]
    (when-not (<= 200 status 299)
      (throw (ex-info description {:status status
                                   :error (:error (response-body-map response))}))))
  response)

(defn- token-endpoint-response [code private-jwk]
  (let [endpoint (:token_endpoint oidc-configuration)
        options {:basic-auth [(str (getx env :oidc-client-id))
                              (getx env :oidc-client-secret)]
                 ;; Some IdPs require client credentials via HTTP Basic Auth rather than form params.
                 :form-params {:grant_type "authorization_code"
                               :code code
                               :redirect_uri (str (getx env :public-url) "oidc-callback")}
                 ;; When enabled, include request details in errors to help debug token endpoint failures.
                 :save-request? (getx env :log-authentication-details)
                 :debug-body (getx env :log-authentication-details)}
        response (if private-jwk
                   (request-with-dpop #(http/post endpoint %)
                                      endpoint "POST" nil private-jwk options)
                   (http/post endpoint options))]
    (-> (ensure-success-response response "OIDC token endpoint request failed")
        :body
        json/parse-string)))

(defn- response-token-type [response]
  (case (some-> (:token_type response) str/lower-case)
    "dpop" "DPoP"
    "bearer" "Bearer"
    nil "Bearer"
    (throw (ex-info "Unsupported OIDC access token type" {}))))

(defn- access-token-expires-at [response access-token now]
  (if-some [expires-in (:expires_in response)]
    (let [expires-in (if (number? expires-in)
                       (long expires-in)
                       (Long/parseLong (str expires-in)))]
      (.toEpochMilli (.plusSeconds ^Instant now expires-in)))
    (when (and (string? access-token)
               (= 3 (count (str/split access-token #"\."))))
      (try
        (when-let [expires-at (-> (jwt/show access-token) second :exp)]
          (* 1000 (long expires-at)))
        (catch Exception e
          (log/warn "Could not read expiration from OIDC access token" e)
          nil)))))

(defn logout-url []
  "/oidc-logout")

(defn- get-userid-attributes [user-data]
  (for [{:keys [attribute rename]} (getx env :oidc-userid-attributes)
        :let [value (get user-data (keyword attribute))]
        :when value]
    [(or rename attribute) value]))

(deftest test-get-userid-attributes
  (with-redefs [env {:oidc-userid-attributes [{:attribute "sub" :rename "elixirId"}
                                              {:attribute "old_sub"}]}]
    (is (= [] (get-userid-attributes nil)))
    (is (= [["elixirId" "elixir-alice"]
            ["old_sub" "alice"]]
           (get-userid-attributes {:old_sub "alice"
                                   :sub "elixir-alice"
                                   :name "Alice Applicant"})))))

(defn- get-new-userid
  "Returns a new userid for a user based on the given `user-data` identity data.

  The userid will actually be the first valid attribute value from the identity data."
  [user-data]
  (first (keep second (get-userid-attributes user-data))))

(deftest test-get-new-userid
  (with-redefs [env {:oidc-userid-attributes [{:attribute "atr"}]}]
    (is (nil? (get-new-userid {:sub "123"})))
    (is (= "456" (get-new-userid {:sub "123" :atr "456"}))))

  (with-redefs [env {:oidc-userid-attributes [{:attribute "atr"}
                                              {:attribute "sub"}
                                              {:attribute "fallback"}]}]
    (is (= "123" (get-new-userid {:sub "123"})))
    (is (= "456" (get-new-userid {:sub "123" :atr "456"})))
    (is (= "456" (get-new-userid {:sub "123" :atr "456" :fallback "78"})))
    (is (= "78" (get-new-userid {:fallback "78"}))))

  (with-redefs [env {:oidc-userid-attributes [{:attribute "atr" :rename "elixirId"}
                                              {:attribute "sub"}]}]
    (is (= "elixir-alice" (get-new-userid {:atr "elixir-alice" :sub "123"})))
    (is (= "123" (get-new-userid {:elixirId "elixir-alice" :sub "123"}))
        "user data should use names before rename")))

(defn save-user-mappings! [user-data userid]
  (let [attrs (get-userid-attributes user-data)]
    (doseq [[attr value] attrs
            :when (not= value userid)]
      (rems.db.user-mappings/create-user-mapping! {:userid userid
                                                   :ext-id-attribute attr
                                                   :ext-id-value value}))))

(defn- find-user [user-data]
  (let [userid-attrs (get-userid-attributes user-data)
        user-mapping-match (fn [[attribute value]]
                             (let [mappings (rems.db.user-mappings/get-user-mappings {:ext-id-attribute attribute :ext-id-value value})]
                               (:userid (first mappings))))] ; should be at most one by kv search
    (or (some user-mapping-match userid-attrs)
        (find-first rems.service.users/user-exists? (map second userid-attrs)))))

(defn- get-user-attributes [user-data]
  ;; XXX: consider using a plugin for the renaming
  ;; TODO all attributes could support :rename
  (let [userid (or (find-user user-data) (get-new-userid user-data))
        _ (assert userid (when (:log-authentication-details env) {:user-data user-data}))
        identity-base {:userid userid
                       :name (some (comp user-data keyword) (:oidc-name-attributes env))
                       :email (some (comp user-data keyword) (:oidc-email-attributes env))}
        extra-attributes (select-keys user-data (map (comp keyword :attribute) (:oidc-extra-attributes env)))
        user-info-attributes (select-keys user-data [:researcher-status-by])]
    (merge identity-base extra-attributes user-info-attributes)))

;; XXX: consider joining with rems.db.users/invalid-user?
(defn- validate-user! [user]
  ;; userid already checked
  ;; XXX: we can migrate this old way to the new plugin system
  (when-let [errors (seq (remove nil?
                                 [(when (and (:oidc-require-name env) (str/blank? (:name user))) :t.login.errors/name)
                                  (when (and (:oidc-require-email env) (str/blank? (:email user))) :t.login.errors/email)]))]
    (throw (ex-info "Invalid user"
                    {:key :t.login.errors/invalid-user
                     :args errors
                     :user user})))

  (when-let [errors (seq (remove nil? (plugins/validate :extension-point/validate-user-data user)))]
    (throw (ex-info "Invalid user"
                    {:key (or (:key (first errors)) :t.login.errors/invalid-user)
                     :args (:args (first errors))
                     :user user}))))

(defn find-or-create-user! [user-data]
  (let [user (get-user-attributes user-data)
        _ (validate-user! user)
        user (rems.service.users/add-user! user)] ; effectively upserts user
    (save-user-mappings! user-data (:userid user))
    user))

(defn maybe-check-csrf-token [request]
  (let [original-csrf-token (get-in request [:session :oidc-csrf-token])
        received-csrf-token (get-in request [:params :state])]
    (cond
      (not= :csrf-token (:oidc-use-state env))
      nil ; nothing to check

      (nil? original-csrf-token)
      (throw (IllegalArgumentException. (pr-str {:original-csrf-token original-csrf-token})))

      (nil? received-csrf-token)
      (throw (IllegalArgumentException. (pr-str {:received-csrf-token received-csrf-token})))

      (not= original-csrf-token received-csrf-token)
      (throw (IllegalArgumentException. (pr-str {:original-csrf-token original-csrf-token
                                                 :received-csrf-token received-csrf-token}))))))

(defn oidc-callback [request]
  (let [error (get-in request [:params :error])
        code (get-in request [:params :code])]
    (cond error
          (do (log/warn "Login error in oidc-callback" (pr-str error))
              (redirect "/error?key=:t.login.errors/unknown"))

          (str/blank? code)
          (do (log/warn "Missing code in oidc-callback" (pr-str code))
              (redirect "/error?key=:t.login.errors/unknown"))

          :else
          (let [_ (maybe-check-csrf-token request)
                dpop-keypair (when (oidc-dpop-enabled?)
                               (dpop/keypair (:oidc-dpop-private-jwk env)
                                             (:oidc-dpop-public-jwk env)))
                dpop-private-jwk (:private-jwk dpop-keypair)
                response (token-endpoint-response code (when (oidc-dpop-enabled?) dpop-private-jwk))
                access-token (:access_token response)
                access-token-type (response-token-type response)
                now (Instant/now)
                access-token-expires-at (access-token-expires-at response access-token now)
                _ (when (and (oidc-dpop-enabled?)
                             (not= "DPoP" access-token-type))
                    (throw (ex-info "OIDC provider did not return a DPoP-bound token" {})))
                _ (when (and (= "DPoP" access-token-type) (nil? dpop-private-jwk))
                    (throw (ex-info "Received a DPoP-bound token without its key" {})))
                id-token (:id_token response)
                issuer (:issuer oidc-configuration)
                audience (getx env :oidc-client-id)
                ;; id-data has keys:
                ;; sub – unique ID
                ;; name - non-unique name
                ;; locale – could be used to set preferred lang on first login
                ;; email – non-unique (!) email
                id-data (jwt/validate id-token issuer audience now)
                user-info (when-let [url (:userinfo_endpoint oidc-configuration)]
                            (let [options {:headers {"Authorization" (str access-token-type " " access-token)}}
                                  response (if (= "DPoP" access-token-type)
                                             (request-with-dpop #(http/get url %)
                                                                url "GET" access-token dpop-private-jwk options)
                                             (http/get url options))]
                              (-> (ensure-success-response response "OIDC userinfo request failed")
                                  :body
                                  json/parse-string)))
                researcher-status (ga4gh/passport->researcher-status-by user-info)
                user-data (merge id-data user-info researcher-status)
                user-data (plugins/transform :extension-point/transform-user-data user-data)
                user (find-or-create-user! user-data)
                session (-> (:session request)
                            (dissoc :oidc-csrf-token
                                    :oidc-dpop-login-private-jwk
                                    :access-token-dpop-private-jwk)
                            (assoc :access-token access-token
                                   :access-token-type access-token-type
                                   :identity user))
                session (cond-> session
                          (= "DPoP" access-token-type)
                          (assoc :access-token-dpop-private-jwk dpop-private-jwk)
                          access-token-expires-at
                          (assoc :access-token-expires-at access-token-expires-at)
                          (nil? access-token-expires-at)
                          (dissoc :access-token-expires-at))]

            (when (:log-authentication-details env)
              (log/info "logged in" user-data user))

            (assoc (redirect "/redirect") :session session)))))

(defn- oidc-revoke [token token-type private-jwk]
  (when token
    (let [endpoint (:revocation_endpoint oidc-configuration)]
      (when (:log-authentication-details env)
        (log/info "revoking token" endpoint))

      (when endpoint
        (let [options {:basic-auth [(getx env :oidc-client-id)
                                    (getx env :oidc-client-secret)]
                       :form-params {:token token}
                       :throw-exceptions false}
              response (if (and (= "DPoP" token-type) private-jwk)
                         (request-with-dpop #(http/post endpoint %)
                                            endpoint "POST" token private-jwk options)
                         (http/post endpoint options))]
          (when (:log-authentication-details env)
            (log/info "performed revocation" (:status response)))

          (when-not (= 200 (:status response))
            (log/error "received HTTP status" (:status response) "from" endpoint)))))))

(defn oidc-login [_request]
  (let [oidc-csrf-token (maybe-create-oidc-csrf-token)
        dpop-keypair (when (oidc-dpop-enabled?)
                       (dpop/keypair (:oidc-dpop-private-jwk env)
                                     (:oidc-dpop-public-jwk env)))]
    (-> (redirect (login-url {:oidc-csrf-token oidc-csrf-token
                              :dpop-jkt (:thumbprint dpop-keypair)}))
        (update :session assoc :oidc-csrf-token oidc-csrf-token))))

(defn oidc-logout [request]
  (let [session (get request :session)
        redirect-url (:oidc-logout-redirect-url env)]
    (when (:log-authentication-details env)
      (log/info "logging out" (:identity session)))

    (when (:oidc-perform-revoke-in-logout env)
      (oidc-revoke (:access-token session)
                   (:access-token-type session)
                   (:access-token-dpop-private-jwk session)))

    (when (:log-authentication-details env)
      (log/info "redirecting to" redirect-url))

    (assoc (redirect redirect-url)
           :session (dissoc session
                            :identity
                            :access-token
                            :access-token-type
                            :access-token-expires-at
                            :access-token-dpop-private-jwk
                            :oidc-dpop-login-private-jwk))))

(defroutes routes
  (GET "/oidc-login" req (oidc-login req))

  (GET "/oidc-logout" req (oidc-logout req))

  (GET "/oidc-callback" req (oidc-callback req)))
