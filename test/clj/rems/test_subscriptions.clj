(ns ^:integration rems.test-subscriptions
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [rems.config]
            [rems.db.applications]
            [rems.db.form]
            [rems.db.test-data-helpers :as test-helpers]
            [rems.db.test-data-users :as test-users]
            [rems.db.testing :refer [rollback-db-fixture test-db-fixture]]
            [rems.db.users]
            [rems.service.test-data :as test-data]
            [rems.subscriptions :refer [long-poll]])
  (:import [java.util.concurrent ArrayBlockingQueue]
           [org.joda.time DateTime]))

(def application-id-a (atom nil))

(defn reset-subscriptions-fixture [f]
  (reset! rems.subscriptions/subscribers-a {})
  (f))

(defn create-application-fixture [f]
  (test-helpers/create-user! (get test-users/+fake-user-data+ "frank"))
  (test-helpers/create-user! (get test-users/+fake-user-data+ "alice"))
  (let [form-id (test-helpers/create-form! {:form/fields test-data/all-field-types-example})
        catalogue-item (test-helpers/create-catalogue-item! {:form-id form-id})
        application-id (test-helpers/create-application! {:actor "alice" :catalogue-item-ids [catalogue-item]})]
    (test-helpers/invite-and-accept-member! {:actor "alice"
                                             :application-id application-id
                                             :member (get test-users/+fake-user-data+ "frank")})
    (reset! application-id-a application-id))
  (f))

(use-fixtures :once test-db-fixture)

(use-fixtures :each
  rollback-db-fixture
  reset-subscriptions-fixture
  create-application-fixture)

(defn peek-queues []
  (reduce-kv (fn [acc client-id {:keys [^ArrayBlockingQueue queue]}]
               (assoc acc client-id (.peek queue)))
             {}
             (:clients @rems.subscriptions/subscribers-a)))

(deftest test-long-poll
  (let [{application-id :application/id
         [{form-id :form/id}] :application/forms} (rems.db.applications/get-application @application-id-a)]
    (with-redefs [rems.subscriptions/queue-poll-timeout-seconds 1]
      (testing "with alice"
        (testing "can instantiate client state"
          (let [status (long-poll :alice-client-id "alice" application-id)]
            (is (match? {:status :updated
                         :user-id "alice"
                         :client-id :alice-client-id
                         :application-update {:application-id application-id
                                              :clients [{:client-id :alice-client-id
                                                         :user {:userid "alice"}}]}}
                        status))
            (is (not (uuid? (:client-id status)))
                "API schema requires UUID, but in the actual implementation, anything goes")))

        (testing "with nothing happening since previous request"
          (is (match? {:status :all-quiet
                       :user-id "alice"
                       :client-id :alice-client-id
                       :application-update m/absent}
                      (long-poll :alice-client-id "alice" application-id))
              "gets :all-quiet status, and no :application-update"))

        (testing "when focusing on form field"
          (is (match? {:clients {:alice-client-id {:application-id application-id
                                                   :client-id :alice-client-id
                                                   :field-id "fld2"
                                                   :form-id form-id
                                                   :last-seen (m/via type DateTime)
                                                   :user {:userid "alice"}
                                                   :queue (m/via type ArrayBlockingQueue)}}}
                      (rems.subscriptions/update-subscriber! {:client-id :alice-client-id
                                                              :user (get test-users/+fake-user-data+ "alice")
                                                              :form-id form-id
                                                              :field-id "fld2"})))
          (testing "sends notifications"
            (is (= {:alice-client-id nil} (peek-queues))
                "queue is initially empty")
            (is (nil? (rems.subscriptions/notify-update {:application-update {:application {:application/id application-id}}}))
                "puts notifications in the queue as a side effect and returns nil")
            (is (= {:alice-client-id {:application-update {:application {:application/id application-id}}}}
                   (peek-queues))
                "queue contains the message")
            (is (match? {:status :updated
                         :user-id "alice"
                         :client-id :alice-client-id
                         :application-update {:application-id application-id
                                              :clients [{:client-id :alice-client-id
                                                         :field-id "fld2"
                                                         :form-id form-id
                                                         :user {:userid "alice"}}]}}
                        (rems.subscriptions/long-poll :alice-client-id "alice" application-id))
                "returns :updated status")
            (is (match? {:status :all-quiet
                         :user-id "alice"
                         :client-id :alice-client-id
                         :application-update m/absent}
                        (rems.subscriptions/long-poll :alice-client-id "alice" application-id))
                "returns :all-quiet once asked again")
            (is (= {:alice-client-id nil} (peek-queues))
                "queue is empty again"))))

      (testing "with frank"
        (is (match? {:status :updated
                     :user-id "frank"
                     :client-id :frank-client-id
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id :alice-client-id
                                                                     :field-id "fld2"
                                                                     :form-id form-id
                                                                     :user {:userid "alice"}}
                                                                    {:client-id :frank-client-id
                                                                     :user {:userid "frank"}}])}}
                    (long-poll :frank-client-id "frank" application-id))
            "gets update about alice focused on fld2")
        (is (= {:alice-client-id nil
                :frank-client-id nil}
               (peek-queues))
            "gets recorded into client state")
        (is (match? {:status :all-quiet
                     :user-id "frank"
                     :client-id :frank-client-id
                     :application-update m/absent}
                    (long-poll :frank-client-id "frank" application-id))
            "gets :all-quiet when asking again, as nothing is happening"))

      (testing "when alice saves draft"
        (is (match? {:events [{:event/type :application.event/draft-saved
                               :application/field-values (m/via second {:field "fld2"
                                                                        :value "this is alice."})}]}
                    (test-helpers/command! {:actor "alice"
                                            :type :application.command/save-draft
                                            :application-id application-id
                                            :field-values [{:form form-id
                                                            :field "fld2"
                                                            :value "this is alice."}]})))
        (is (match? {:status :updated
                     :user-id "frank"
                     :client-id :frank-client-id
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id :alice-client-id
                                                                     :user {:userid "alice"}
                                                                     :field-id "fld2"
                                                                     :form-id form-id}
                                                                    {:client-id :frank-client-id
                                                                     :user {:userid "frank"}
                                                                     :field-id m/absent ; frank is just watching so these are absent
                                                                     :form-id m/absent}])
                                          :field-values [{:field "fld2" :form form-id :value "this is alice."}]}}
                    (long-poll :frank-client-id "frank" application-id))
            "frank gets an update from alice containing the field values she changed")
        (is (match? {:status :updated
                     :user-id "alice"
                     :client-id :alice-client-id
                     :application-update {:application-id application-id
                                          :clients (m/in-any-order [{:client-id :alice-client-id
                                                                     :user {:userid "alice"}
                                                                     :field-id "fld2"
                                                                     :form-id form-id}
                                                                    {:client-id :frank-client-id
                                                                     :user {:userid "frank"}
                                                                     :field-id m/absent ; frank is just watching so these are absent
                                                                     :form-id m/absent}])
                                          :field-values [{:field "fld2" :form form-id :value "this is alice."}]}}
                    (long-poll :alice-client-id "alice" application-id))
            "alice gets a similar update")
        (are [result] (match? {:status :all-quiet
                               :user-id (m/any-of "alice" "frank")
                               :client-id (m/any-of :alice-client-id :frank-client-id)
                               :application-update m/absent}
                              result)
          (long-poll :alice-client-id "alice" application-id)
          (long-poll :frank-client-id "frank" application-id))))))

(deftest test-timeout
  (testing "timeout"
    (let [{application-id :application/id} (rems.db.applications/get-application @application-id-a)]
      (with-redefs [rems.subscriptions/queue-poll-timeout-seconds 1
                    rems.subscriptions/timeout "PT2s"]
        (testing "when alice and frank poll the application"
          (long-poll :frank-client-id "frank" application-id)
          (long-poll :alice-client-id "alice" application-id)
          (is (match? {:clients {:alice-client-id {:user {:userid "alice"}}
                                 :frank-client-id {:user {:userid "frank"}}}}
                      @rems.subscriptions/subscribers-a)))
        (testing "when alice is active and frank is not"
          (Thread/sleep 500)
          (long-poll :alice-client-id "alice" application-id)
          (is (match? {:clients {:alice-client-id {:user {:userid "alice"}}
                                 :frank-client-id {:user {:userid "frank"}}}}
                      @rems.subscriptions/subscribers-a)
              "0.5 seconds have elapsed and both users are considered active")
          (Thread/sleep 1500)
          (long-poll :alice-client-id "alice" application-id)
          (is (match? {:clients {:alice-client-id {:user {:userid "alice"}}
                                 :frank-client-id m/absent}}
                      @rems.subscriptions/subscribers-a)
              "2 seconds have elapsed and frank has timed out, while alice has been active"))
        (testing "when alice also becomes inactive"
          (Thread/sleep 2000)
          (is (match? {:clients {:alice-client-id {:user {:userid "alice"}}
                                 :frank-client-id m/absent}}
                      @rems.subscriptions/subscribers-a)
              "another 2 sec have elapsed and alice has timed out too"))))))
