(ns ^:integration rems.auth.test-oidc
  (:require [clj-http.client]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [rems.api.testing :refer [api-fixture]]
            [rems.auth.dpop :as dpop]
            [rems.auth.oidc :as oidc]
            [rems.config]
            [rems.ga4gh]
            [rems.jwt]
            [rems.json :as json]
            [rems.testing-util :refer [with-fake-login-users]]))

(defn- with-special-setup [params f]
  (let [id-data (:id-data params)
        config (:config params)
        user-info {:unrelated 42}
        oidc-csrf-token (:oidc-csrf-token params)
        token-response (or (:token-response params)
                           {:access_token "special.access-token"
                            :id_token "special.id-token"})
        dpop-enabled? (= :oidc+dpop (:authentication config))
        token-post-count (atom 0)]

    (with-redefs [rems.config/env (merge (assoc rems.config/env
                                                :oidc-userid-attributes [{:attribute "sub" :rename "elixirId"}
                                                                         {:attribute "old_sub"}]
                                                :log-authentication-details false
                                                :public-url "http://special:3000/"
                                                :oidc-client-id "special.client-id"
                                                :oidc-client-secret "special.client-secret")
                                         (when oidc-csrf-token {:oidc-use-state :csrf-token})
                                         config)
                  rems.auth.oidc/maybe-create-oidc-csrf-token (constantly oidc-csrf-token)
                  rems.config/oidc-configuration {:token_endpoint "https://special.case/token"
                                                  :issuer "https://special.case/issuer"
                                                  :userinfo_endpoint "https://special.case/user-info"
                                                  :revocation_endpoint "https://special.case/revoke"}
                  clj-http.client/post (fn [url request]
                                         (is (= "https://special.case/token" url))
                                         (is (= {:basic-auth ["special.client-id" "special.client-secret"]
                                                 :form-params {:grant_type "authorization_code"
                                                               :code "special-case-code"
                                                               :redirect_uri "http://special:3000/oidc-callback"}
                                                 :save-request? false
                                                 :debug-body false}
                                                (dissoc request :headers :throw-exceptions :follow-redirects)))
                                         (let [attempt (swap! token-post-count inc)
                                               proof (get-in request [:headers "DPoP"])
                                               claims (when proof (second (rems.jwt/show proof)))]
                                           (when dpop-enabled?
                                             (is (string? proof))
                                             (is (= "POST" (:htm claims)))
                                             (is (= "https://special.case/token" (:htu claims)))
                                             (when (= 2 attempt)
                                               (is (= "special-token-nonce" (:nonce claims)))))
                                           (when-not dpop-enabled?
                                             (is (nil? proof)))
                                           (if (and (:nonce-challenge? params) (= 1 attempt))
                                             {:status 400
                                              :headers {"DPoP-Nonce" "special-token-nonce"}
                                              :body (json/generate-string {:error "use_dpop_nonce"})}
                                             {:body (json/generate-string token-response)})))
                  rems.jwt/validate (fn [id-token issuer audience _now] ; id token validation
                                      (is (= "special.id-token" id-token))
                                      (is (= "https://special.case/issuer" issuer))
                                      (is (= "special.client-id" audience))
                                      id-data)
                  clj-http.client/get (fn [url request] ; user-info
                                        (is (= "https://special.case/user-info" url))
                                        (if (= "DPoP" (:token_type token-response))
                                          (let [proof (get-in request [:headers "DPoP"])
                                                claims (second (rems.jwt/show proof))]
                                            (is (= "DPoP special.access-token"
                                                   (get-in request [:headers "Authorization"])))
                                            (is (= "GET" (:htm claims)))
                                            (is (= "https://special.case/user-info" (:htu claims))))
                                          (is (= {:headers {"Authorization" "Bearer special.access-token"}}
                                                 request)))
                                        {:body (json/generate-string user-info)})
                  rems.ga4gh/passport->researcher-status-by (fn [id-token]
                                                              (is (= user-info id-token))
                                                              id-token)]
      (with-fake-login-users {} (f)))))

(defn- dpop-config []
  (let [{:keys [private-jwk public-jwk]} (dpop/generate-keypair)]
    {:authentication :oidc+dpop
     :oidc-dpop-private-jwk private-jwk
     :oidc-dpop-public-jwk public-jwk}))

(use-fixtures
  :each
  api-fixture)

(deftest test-user-does-not-exist
  (with-special-setup {:id-data {:sub "does-not-exist" :name "Does Not Exist" :email "does-not-exist@example.com"}}
    (fn []
      (let [request {:params {:code "special-case-code"}}
            response (oidc/oidc-callback request)]
        (is (= {:status 302
                :headers {"Location" "/redirect"}
                :body ""
                :session
                {:access-token "special.access-token"
                 :access-token-type "Bearer"
                 :identity {:userid "does-not-exist" :name "Does Not Exist" :email "does-not-exist@example.com"}}}
               response)
            "created and allowed in")))))

(deftest test-user-has-no-details
  (testing "default is to check the name only"
    (with-special-setup {:id-data {:sub "has-no-details"}}
      (fn []
        (try
          (oidc/oidc-callback {:params {:code "special-case-code"}})
          (catch clojure.lang.ExceptionInfo e
            (is (= {:key :t.login.errors/invalid-user
                    :args [:t.login.errors/name]
                    :user {:userid "has-no-details"
                           :name nil
                           :email nil}}
                   (ex-data e))))))))
  (testing "validation can be configured"
    (with-special-setup {:id-data {:sub "has-no-details"}
                         :config {:oidc-require-email true}}
      (fn []
        (try
          (oidc/oidc-callback {:params {:code "special-case-code"}})
          (catch clojure.lang.ExceptionInfo e
            (is (= {:key :t.login.errors/invalid-user
                    :args [:t.login.errors/name :t.login.errors/email]
                    :user {:userid "has-no-details"
                           :name nil
                           :email nil}}
                   (ex-data e)))))))))

(deftest test-no-code
  (with-special-setup {:id-data {:sub "user" :name "User" :email "user@example.com"}}
    (fn []
      (let [request {}
            response (oidc/oidc-callback request)]
        (is (= {:status 302
                :headers {"Location" "/error?key=:t.login.errors/unknown"}
                :body ""}
               response)
            "can't log in with missing code parameter in callback"))

      (let [request {:params {:code ""}}
            response (oidc/oidc-callback request)]
        (is (= {:status 302
                :headers {"Location" "/error?key=:t.login.errors/unknown"}
                :body ""}
               response)
            "can't log in with blank code parameter in callback")))))

(deftest test-error
  (with-special-setup {:id-data {:sub "user" :name "User" :email "user@example.com"}}
    (fn []
      (let [request {:params {:error "failed"}}
            response (oidc/oidc-callback request)]
        (is (= {:status 302
                :headers {"Location" "/error?key=:t.login.errors/unknown"}
                :body ""}
               response)
            "can't log in when an error happens")))))

(deftest test-state
  (let [token "oidc-csrf-token-for-test"]
    (with-special-setup {:id-data {:sub "user" :name "User" :email "user@example.com"}
                         :config {:oidc-use-state :csrf-token}
                         :oidc-csrf-token token}
      (fn []

        (testing "state is sent to provider"
          (let [request {}
                response (oidc/oidc-login request)]

            (is (= {:status 302
                    :headers {"Location" (str "?response_type=code&client_id=special.client-id&redirect_uri=http://special:3000/oidc-callback&scope=openid profile email&state=" token)}
                    :body ""
                    :session {:oidc-csrf-token token}}
                   response))))

        (testing "state is checked in callback"

          (testing "state is configured but not in session"
            (let [request {:params {:code "special-case-code"
                                    :state token}
                           :session {}}]
              (is (thrown-with-msg? IllegalArgumentException
                                    #"\{:original-csrf-token nil\}"
                                    (oidc/oidc-callback request)))))

          (testing "state is not passed to callback"
            (let [request {:params {:code "special-case-code"}
                           :session {:oidc-csrf-token token}}]
              (is (thrown-with-msg? IllegalArgumentException
                                    #"\{:received-csrf-token nil\}"
                                    (oidc/oidc-callback request)))))

          (testing "state does not match"
            (let [request {:params {:code "special-case-code"
                                    :state "wrong-token"}
                           :session {:oidc-csrf-token token}}]
              (is (thrown-with-msg? IllegalArgumentException
                                    #"\{:original-csrf-token \"oidc-csrf-token-for-test\", :received-csrf-token \"wrong-token\"\}"
                                    (oidc/oidc-callback request)))))

          (testing "success"
            (let [request {:params {:code "special-case-code"
                                    :state token}
                           :session {:oidc-csrf-token token}}
                  response (oidc/oidc-callback request)]
              (is (= {:status 302
                      :headers {"Location" "/redirect"}
                      :body ""
                      :session {:access-token "special.access-token"
                                :access-token-type "Bearer"
                                :identity {:userid "user" :name "User" :email "user@example.com"}}}
                     response)))))))))

(deftest test-oidc-dpop
  (let [config (dpop-config)]
    (with-special-setup {:id-data {:sub "dpop-user" :name "DPoP User"}
                         :config config
                         :token-response {:access_token "special.access-token"
                                          :id_token "special.id-token"
                                          :expires_in 3600
                                          :token_type "DPoP"}}
      (fn []
        (let [login (oidc/oidc-login {})
              response (oidc/oidc-callback {:params {:code "special-case-code"}
                                            :session (:session login)})]
          (is (.contains (get-in login [:headers "Location"])
                         (str "&dpop_jkt="
                              (:thumbprint (dpop/keypair (:oidc-dpop-private-jwk config)
                                                         (:oidc-dpop-public-jwk config))))))
          (is (nil? (get-in login [:session :oidc-dpop-login-private-jwk])))
          (is (= "DPoP" (get-in response [:session :access-token-type])))
          (is (number? (get-in response [:session :access-token-expires-at])))
          (is (> (get-in response [:session :access-token-expires-at])
                 (System/currentTimeMillis)))
          (is (= (:oidc-dpop-private-jwk config)
                 (get-in response [:session :access-token-dpop-private-jwk]))))))))

(deftest test-oidc-dpop-rejects-bearer
  (with-special-setup {:id-data {:sub "dpop-user" :name "DPoP User"}
                       :config (dpop-config)
                       :token-response {:access_token "special.access-token"
                                        :id_token "special.id-token"
                                        :token_type "Bearer"}}
    (fn []
      (let [login (oidc/oidc-login {})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"did not return a DPoP-bound token"
                              (oidc/oidc-callback {:params {:code "special-case-code"}
                                                   :session (:session login)})))))))

(deftest test-dpop-token-endpoint-nonce
  (with-special-setup {:id-data {:sub "dpop-user" :name "DPoP User"}
                       :config (dpop-config)
                       :nonce-challenge? true
                       :token-response {:access_token "special.access-token"
                                        :id_token "special.id-token"
                                        :token_type "DPoP"}}
    (fn []
      (let [login (oidc/oidc-login {})
            response (oidc/oidc-callback {:params {:code "special-case-code"}
                                          :session (:session login)})]
        (is (= "DPoP" (get-in response [:session :access-token-type])))))))

(deftest test-oidc-does-not-use-dpop
  (with-special-setup {:id-data {:sub "optional-user" :name "Optional User"}
                       :config (assoc (dpop-config) :authentication :oidc)
                       :token-response {:access_token "special.access-token"
                                        :id_token "special.id-token"
                                        :token_type "Bearer"}}
    (fn []
      (let [login (oidc/oidc-login {})
            response (oidc/oidc-callback {:params {:code "special-case-code"}
                                          :session (:session login)})]
        (is (not (.contains (get-in login [:headers "Location"]) "dpop_jkt=")))
        (is (= "Bearer" (get-in response [:session :access-token-type])))
        (is (nil? (get-in response [:session :access-token-dpop-private-jwk])))))))

(deftest test-dpop-revocation
  (with-special-setup {:id-data {:sub "revoke-user" :name "Revoke User"}
                       :config (assoc (dpop-config)
                                      :oidc-perform-revoke-in-logout true)
                       :token-response {:access_token "special.access-token"
                                        :id_token "special.id-token"
                                        :token_type "DPoP"}}
    (fn []
      (let [login (oidc/oidc-login {})
            callback (oidc/oidc-callback {:params {:code "special-case-code"}
                                          :session (:session login)})
            logout (with-redefs [clj-http.client/post (fn [url request]
                                                        (is (= "https://special.case/revoke" url))
                                                        (is (= "special.access-token"
                                                               (get-in request [:form-params :token])))
                                                        (let [proof (get-in request [:headers "DPoP"])
                                                              claims (second (rems.jwt/show proof))]
                                                          (is (= "POST" (:htm claims)))
                                                          (is (= "https://special.case/revoke" (:htu claims)))
                                                          (is (string? (:ath claims))))
                                                        {:status 200})]
                     (oidc/oidc-logout {:session (:session callback)}))]
        (is (= {} (:session logout)))))))
