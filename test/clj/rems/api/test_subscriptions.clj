(ns ^:integration rems.api.test-subscriptions
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [rems.api.testing :refer [api-and-users-fixture authenticate
                                      read-body read-ok-body
                                      response-is-forbidden?
                                      response-is-bad-request?
                                      response-is-not-implemented? with-client-id]]
            [rems.config]
            [rems.db.applications]
            [rems.db.form]
            [rems.db.test-data-helpers :as test-helpers]
            [rems.db.test-data-users :as test-users]
            [rems.handler :refer [handler]]
            [rems.service.test-data :as test-data]
            [rems.subscriptions]
            [ring.mock.request :refer [json-body request]])
  (:import [rems NotImplementedException]))


(use-fixtures
  :each
  api-and-users-fixture)

(defn post-focus [application-id userid client-id form-id field-id]
  (-> (request :post (str "/api/applications/" application-id "/focus"))
      (authenticate test-data/+test-api-key+ userid)
      (with-client-id client-id)
      (json-body {:client-id client-id
                  :application-id application-id
                  :form-id form-id
                  :field-id field-id})
      handler))

(defn get-long-poll [application-id userid client-id]
  (-> (request :get
               "/api/subscriptions/long-poll"
               {:application-id application-id
                :client-id client-id})
      (authenticate test-data/+test-api-key+ userid)
      (with-client-id client-id)
      handler))

(deftest test-long-poll
  (with-redefs [rems.config/env (assoc rems.config/env :multi-user-editing-poll-timeout-s 2)]
    (let [form-id (test-data/create-all-field-types-example-form!
                   "owner"
                   {:organization/id "nbn"}
                   "Example form with all field types" {:en "Example form with all field types"
                                                        :fi "Esimerkkilomake kaikin kenttätyypein"
                                                        :sv "Exempelblankett med alla fälttyper"})
          catalogue-item (test-helpers/create-catalogue-item! {:form-id form-id :organization {:organization/id "nbn"}})
          application-id (test-helpers/create-application! {:actor "alice" :catalogue-item-ids [catalogue-item]})
          _ (test-helpers/invite-and-accept-member! {:actor "alice"
                                                     :application-id application-id
                                                     :member (get test-users/+fake-user-data+ "frank")})
          alice-client (str (random-uuid))
          frank-client (str (random-uuid))]
      (testing "form field exists"
        (is (match? [{:form/fields (m/via second {:field/id "fld2"
                                                  :field/title {:en "Application title field"}})}]
                    (:application/forms (rems.db.applications/get-application application-id)))
            "fld2 exists")) ; for the sake of context and sanity

      (testing "with alice"
        (is (match? {:status "updated"
                     :user-id "alice"
                     :client-id alice-client
                     :application-update {:application-id application-id
                                          :clients [{:client-id alice-client
                                                     :user {:userid "alice"}}]}}
                    (read-ok-body (get-long-poll application-id "alice" alice-client)))
            "can instantiate client state")
        (is (= {:success true}
               (read-ok-body (post-focus application-id "alice" alice-client form-id "fld2")))
            "can focus on fld2")
        (is (match? {:status "all-quiet"
                     :user-id "alice"
                     :client-id alice-client
                     :application-update m/absent}
                    (read-ok-body (get-long-poll application-id "alice" alice-client)))
            "nothing more to update to alice"))

      (testing "with frank watching alice type"
        (is (match? {:status "updated"
                     :user-id "frank"
                     :client-id frank-client
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id alice-client
                                                                     :user {:userid "alice"}
                                                                     :form-id form-id
                                                                     :field-id "fld2"}
                                                                    {:client-id frank-client
                                                                     :user {:userid "frank"}}])}}
                    (read-ok-body (get-long-poll application-id "frank" frank-client)))
            "can see alice focused on fld2, and his own client state")
        (is (match? {:success true}
                    (-> (request :post "/api/applications/save-draft")
                        (authenticate test-data/+test-api-key+ "alice")
                        (with-client-id alice-client)
                        (json-body
                         {:application-id application-id
                          :field-values [{:form form-id
                                          :field "fld2"
                                          :value "this is alice."}]})
                        handler
                        read-ok-body))
            "alice saves draft")
        (is (match? {:status "updated"
                     :user-id "frank"
                     :client-id frank-client
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id alice-client
                                                                     :user {:userid "alice"}
                                                                     :form-id form-id
                                                                     :field-id "fld2"}
                                                                    {:client-id frank-client
                                                                     :user {:userid "frank"}}])
                                          :field-values [{:form form-id
                                                          :field "fld2"
                                                          :value "this is alice."}]}}
                    (read-ok-body (get-long-poll application-id "frank" frank-client)))
            "can see alice's update")
        (is (= {:status "all-quiet"
                :user-id "alice"
                :client-id alice-client}
               (read-ok-body (get-long-poll application-id "alice" alice-client)))
            "nothing to update back to alice"))

      (testing "with two tabs open"
        (with-redefs [rems.config/env (assoc rems.config/env :member-created-permissions [:application.command/accept-licenses
                                                                                          :application.command/copy-as-new
                                                                                          :application.command/save-draft])]
          (let [frank-client-2 (str (random-uuid))]
            (is (match? {:application-update {:clients (m/in-any-order [{:client-id alice-client}
                                                                        {:client-id frank-client}
                                                                        {:client-id frank-client-2}])}}
                        (read-ok-body (get-long-poll application-id "frank" frank-client-2)))
                "can instantiate another client by polling with new id")
            (is (match? (m/in-any-order [{:client-id (parse-uuid alice-client)}
                                         {:client-id (parse-uuid frank-client)}
                                         {:client-id (parse-uuid frank-client-2)}])
                        (rems.subscriptions/get-application-subscribed-clients application-id)))
            (is (match? {:success true}
                        (-> (request :post "/api/applications/save-draft")
                            (authenticate test-data/+test-api-key+ "frank")
                            (with-client-id frank-client)
                            (json-body
                             {:application-id application-id
                              :field-values [{:form form-id
                                              :field "fld3"
                                              :value "this is frank."}]})
                            handler
                            read-ok-body)))
            (is (match? {:status "all-quiet"}
                        (read-ok-body (get-long-poll application-id "frank" frank-client)))
                "frank doesn't get an update to the tab he saved the draft on")
            (is (match? {:status "updated"
                         :application-update {:application-id application-id
                                              :clients (m/in-any-order [{:client-id alice-client}
                                                                        {:client-id frank-client}
                                                                        {:client-id frank-client-2}])
                                              :field-values [{:field "fld3"
                                                              :form form-id
                                                              :value "this is frank."}]}}
                        (read-ok-body (get-long-poll application-id "frank" frank-client-2)))
                "frank's other tab does get an update")
            (is (match? {:status "updated"
                         :application-update {:application-id application-id
                                              :clients (m/in-any-order [{:client-id alice-client}
                                                                        {:client-id frank-client}
                                                                        {:client-id frank-client-2}])
                                              :field-values [{:field "fld3"
                                                              :form form-id
                                                              :value "this is frank."}]}}
                        (read-ok-body (get-long-poll application-id "alice" alice-client)))
                "alice gets an update too"))))

      (testing "with invalid client id"
        (is (response-is-forbidden? (get-long-poll application-id "frank" alice-client))
            "frank can't use alice's client id")
        (is (response-is-forbidden? (get-long-poll application-id "alice" frank-client))
            "alice can't use frank's client id")
        (are [response] (response-is-bad-request? response)
          (get-long-poll application-id "alice" "garble")
          (get-long-poll application-id "alice" 1234)
          (get-long-poll application-id "alice" nil)
          (post-focus application-id "alice" "this is not a uuid..." form-id "fld1")
          (post-focus application-id "alice" 1234 form-id "fld1")
          (post-focus application-id "alice" nil form-id "fld1")))

      (testing "cannot post focus with another user's client id"
        (is (response-is-forbidden? (post-focus application-id "alice" frank-client form-id "fld4")))
        (is (response-is-forbidden? (post-focus application-id "frank" alice-client form-id "fld4"))))

      (testing "with uninvited user"
        (is (response-is-forbidden? (get-long-poll application-id "malice" (random-uuid)))))

      (testing "with non-existent user"
        (is (response-is-forbidden? (get-long-poll application-id "unknown" (random-uuid))))
        (is (response-is-forbidden? (get-long-poll application-id "unknown" alice-client)))))))

(deftest test-multi-user-editing-disabled
  (reset! rems.subscriptions/subscribers-a {})
  (let [form-id (test-helpers/create-form! {:form/fields [{:field/id "fld1"
                                                           :field/title {:en "Field" :fi "Kenttä" :sv "Fält"}
                                                           :field/type :text
                                                           :field/optional false}]})
        catalogue-item (test-helpers/create-catalogue-item! {:form-id form-id})
        application-id (test-helpers/create-application! {:actor "alice" :catalogue-item-ids [catalogue-item]})
        client-id (str (random-uuid))]
    (with-redefs [rems.config/env (assoc rems.config/env :enable-multi-user-editing false)]
      (testing "with feature flag off"
        (log-test/with-log
          (is (response-is-not-implemented? (get-long-poll application-id "alice" client-id)))
          (is (log-test/logged? "rems.api" :error NotImplementedException #"Multi-user editing is not enabled.")
              (log-test/the-log)))
        (log-test/with-log
          (is (response-is-not-implemented? (post-focus application-id "alice" client-id form-id "fld1")))
          (is (log-test/matches "rems.api" :error NotImplementedException #"Multi-user editing is not enabled.")
              (log-test/the-log)))
        (is (empty? (:clients @rems.subscriptions/subscribers-a))
            "no client is registered")
        (testing "saving a draft still works"
          (is (match? {:success true}
                      (-> (request :post "/api/applications/save-draft")
                          (authenticate test-data/+test-api-key+ "alice")
                          (json-body {:application-id application-id
                                      :field-values [{:form form-id :field "fld1" :value "hello"}]})
                          handler
                          read-ok-body))))))))
