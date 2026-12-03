(ns ^:integration rems.api.test-subscriptions
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [rems.api.testing :refer [api-call api-and-users-fixture api-response authenticate read-body read-ok-body]]
            [rems.config]
            [rems.db.test-data-users :as test-users]

            [rems.db.test-data-helpers :as test-helpers]
            [rems.subscriptions]
            [rems.handler :refer [handler]]
            [rems.service.test-data :as test-data]
            [rems.testing-util :refer [with-user]]
            [ring.mock.request :refer [request]]
            [rems.db.applications]
            [rems.db.form]))


(use-fixtures
  :each
  api-and-users-fixture)

(defn post-focus [application-id userid client-id form-id field-id]
  (api-response :post
                (str "/api/applications/" application-id "/focus")
                {:client-id client-id
                 :application-id application-id
                 :form-id form-id
                 :field-id field-id}
                test-data/+test-api-key+
                userid
                nil))

(defn get-long-poll [application-id userid client-id]
  (api-response :get
                "/api/subscriptions/long-poll"
                nil
                test-data/+test-api-key+
                userid
                {:application-id application-id
                 :client-id client-id}))

(deftest test-long-poll
  (with-redefs [rems.subscriptions/queue-poll-timeout-seconds 2]
    (let [form-id (test-data/create-all-field-types-example-form!
                   "owner"
                   {:organization/id "nbn"}
                   "Example form with all field types" {:en "Example form with all field types"
                                                        :fi "Esimerkkilomake kaikin kenttätyypein"
                                                        :sv "Exempelblankett med alla fälttyper"})
          catalogue-item (test-helpers/create-catalogue-item! {:form-id form-id :organization {:organization/id "nbn"}})
          application-id (test-helpers/create-application! {:actor "alice" :catalogue-item-ids [catalogue-item]})
          form (rems.db.form/get-form-template form-id)
          _ (test-helpers/invite-and-accept-member! {:actor "alice"
                                                     :application-id application-id
                                                     :member (get test-users/+fake-user-data+ "frank")})
          alice-client (random-uuid)
          frank-client (random-uuid)]
      (testing "form field exists"
        (is (match? [{:form/fields (m/via second {:field/id "fld2"
                                                  :field/title {:en "Application title field"}})}]
                    (:application/forms (rems.db.applications/get-application application-id)))
            "fld2 exists")) ; for the sake of context and sanity

      (testing "with alice"
        (is (match? {:status "updated"
                     :user-id "alice"
                     :client-id (str alice-client)
                     :application-update {:application-id application-id
                                          :clients [{:client-id (str alice-client)
                                                     :user {:userid "alice"}}]}}
                    (read-ok-body (get-long-poll application-id "alice" alice-client)))
            "can instantiate client state")
        (is (= {:success true}
               (read-ok-body (post-focus application-id "alice" alice-client form-id "fld2")))
            "can focus on fld2")
        (is (match? {:status "updated"
                     :user-id "alice"
                     :client-id (str alice-client)
                     :application-update {:application-id application-id
                                          :clients [{:client-id (str alice-client)
                                                     :user {:userid "alice"}
                                                     :form-id form-id
                                                     :field-id "fld2"}]}}
                    (read-ok-body (get-long-poll application-id "alice" alice-client)))
            "can see herself focused on fld2"))

      (testing "with frank watching alice type"
        (is (match? {:status "updated"
                     :user-id "frank"
                     :client-id (str frank-client)
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id (str alice-client)
                                                                     :user {:userid "alice"}
                                                                     :form-id form-id
                                                                     :field-id "fld2"}
                                                                    {:client-id (str frank-client)
                                                                     :user {:userid "frank"}}])}}
                    (read-ok-body (get-long-poll application-id "frank" frank-client)))
            "can see alice focused on fld2, and his own client state")
        (is (match? {:events [{:event/type :application.event/draft-saved
                               :application/field-values (m/via second {:field "fld2"
                                                                        :value "this is alice."})}]}
                    (test-helpers/command! {:actor "alice"
                                            :type :application.command/save-draft
                                            :application-id application-id
                                            :field-values [{:form form-id
                                                            :field "fld2"
                                                            :value "this is alice."}]}))
            "alice saves draft")
        (is (match? {:status "updated"
                     :user-id "frank"
                     :client-id (str frank-client)
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id (str alice-client)
                                                                     :user {:userid "alice"}
                                                                     :form-id form-id
                                                                     :field-id "fld2"}
                                                                    {:client-id (str frank-client)
                                                                     :user {:userid "frank"}}])
                                          :field-values [{:form form-id
                                                          :field "fld2"
                                                          :value "this is alice."}]}}
                    (read-ok-body (get-long-poll application-id "frank" frank-client)))
            "can see alice's update"))

      (testing "with invalid client id"
        (is (match? {:type "unknown-exception"
                     :class "java.lang.AssertionError"}
                    (read-body (get-long-poll application-id "frank" alice-client)))
            "frank can't use alice's client id")
        (is (match? {:type "unknown-exception"
                     :class "java.lang.AssertionError"}
                    (read-body (get-long-poll application-id "alice" frank-client)))
            "alice can't use frank's client id"))

      (comment
        (testing "with uninvited user"
          #_(is (= {} (long-poll (random-uuid) "malice" application-id))))
        (testing "with non-existent user")


        #_(is (= {:success true}
                 (read-ok-body (post-focus application-id "frank" alice-client form-id "fld2"))))

        #_(is (= {:success true}
                 (read-ok-body (post-focus application-id "alice" frank-client form-id "fld2"))))

        #_(is (match? {:status "updated"
                       :user-id "frank"
                       :client-id (str frank-client)
                       :application-update {:application-id application-id
                                            :clients [{:client-id (str alice-client)
                                                       :user {:userid "alice"}
                                                       :form-id form-id
                                                       :field-id "fld2"}
                                                      {:client-id (str frank-client)
                                                       :user {:userid "frank"}}]}}
                      (read-ok-body (get-long-poll application-id "frank" alice-client))))))))
