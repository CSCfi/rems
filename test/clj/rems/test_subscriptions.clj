(ns ^:integration rems.test-subscriptions
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [clojure.tools.logging]
            [clojure.tools.logging.test :as log-test]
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

(deftest test-long-poll
  (let [{application-id :application/id
         [{form-id :form/id}] :application/forms} (rems.db.applications/get-application @application-id-a)]
    (with-redefs [rems.config/env (assoc rems.config/env :multi-user-editing-poll-timeout-s 1)]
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
            (is (= {:alice-client-id []} (test-helpers/snapshot-subscription-queues))
                "queue is initially empty")
            (is (nil? (rems.subscriptions/notify-update {:application-update {:application {:application/id application-id}}}))
                "puts notifications in the queue as a side effect and returns nil")
            (is (match? {:alice-client-id [{:application-update {:application {:application/id application-id}}}]}
                        (test-helpers/snapshot-subscription-queues))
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
            (is (= {:alice-client-id []} (test-helpers/snapshot-subscription-queues))
                "queue becomes empty as long-poll removes the message")
            (is (match? {:status :all-quiet
                         :user-id "alice"
                         :client-id :alice-client-id
                         :application-update m/absent}
                        (rems.subscriptions/long-poll :alice-client-id "alice" application-id))
                "returns :all-quiet once asked again")
            (is (= {:alice-client-id []} (test-helpers/snapshot-subscription-queues))
                "queue remains empty"))))

      (testing "with frank watching"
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
        (is (= {:alice-client-id []
                :frank-client-id []}
               (test-helpers/snapshot-subscription-queues))
            "gets recorded into client state")
        (is (match? {:status :all-quiet
                     :user-id "frank"
                     :client-id :frank-client-id
                     :application-update m/absent}
                    (long-poll :frank-client-id "frank" application-id))
            "gets :all-quiet when asking again, as nothing is happening")

        (testing "when alice directs focus off the field"
          (is (match? {:clients {:alice-client-id {:application-id application-id
                                                   :user {:userid "alice"}
                                                   :last-seen (m/via type DateTime)
                                                   :queue (m/via type ArrayBlockingQueue)
                                                   :form-id m/absent
                                                   :field-id m/absent}
                                 :frank-client-id {:application-id application-id
                                                   :user {:userid "frank"}
                                                   :last-seen (m/via type DateTime)
                                                   :queue (m/via type ArrayBlockingQueue)}}}
                      (rems.subscriptions/update-subscriber! {:client-id :alice-client-id
                                                              :user (get test-users/+fake-user-data+ "alice")
                                                              :form-id nil
                                                              :field-id nil}))
              ":form-id and :field-id are erased from the client state")
          (rems.subscriptions/notify-update {:application-update {:application {:application/id application-id}}})
          (is (match? {:alice-client-id [{:application-update {:application {:application/id application-id}}}]
                       :frank-client-id [{:application-update {:application {:application/id application-id}}}]}
                      (test-helpers/snapshot-subscription-queues))
              "queues contain messages")
          (are [result] (match? {:status :updated
                                 :user-id (m/any-of "frank" "alice")
                                 :client-id (m/any-of :frank-client-id :alice-client-id)
                                 :application-update {:application-id application-id
                                                      :clients [{:client-id :alice-client-id
                                                                 :field-id m/absent ; long-poll returns an application update without :form-id and :field-id
                                                                 :form-id m/absent}
                                                                {:client-id :frank-client-id}]}}
                                result)
            (long-poll :frank-client-id "frank" application-id)
            (long-poll :alice-client-id "alice" application-id))
          (is (= {:alice-client-id []
                  :frank-client-id []}
                 (test-helpers/snapshot-subscription-queues))
              "queues are consumed")))

      (testing "when alice saves draft"
        (is (match? {:clients {:alice-client-id {:application-id application-id
                                                 :form-id form-id
                                                 :field-id "fld2"}}}
                    (rems.subscriptions/update-subscriber! {:client-id :alice-client-id
                                                            :user (get test-users/+fake-user-data+ "alice")
                                                            :form-id form-id
                                                            :field-id "fld2"}))
            "alice takes focus again")
        (is (nil? (rems.subscriptions/notify-update {:application-update {:application {:application/id application-id}}}))
            "nofify-update is ran for it's side-effects")
        (is (match? {:events [{:event/type :application.event/draft-saved
                               :application/field-values (m/via second {:field "fld2"
                                                                        :value "this is alice."})}]}
                    (test-helpers/command! {:actor "alice"
                                            :type :application.command/save-draft
                                            :application-id application-id
                                            :field-values [{:form form-id
                                                            :field "fld2"
                                                            :value "this is alice."}]})))
        (doseq [[userid client-id] [["frank" :frank-client-id]
                                    ["alice" :alice-client-id]]]
          (is (match? {client-id  [{:application-update {:application {:application/id application-id}}}
                                   {:application-update {:application {:application/id application-id}
                                                         :command {:type :application.command/save-draft
                                                                   :field-values [{:field "fld2" :form form-id :value "this is alice."}]}
                                                         :result {:events [{:event/type :application.event/draft-saved
                                                                            :event/actor "alice"
                                                                            :application/id application-id
                                                                            :application/field-values (m/via second {:field "fld2" :form form-id :value "this is alice."})}]}}}]}
                      (test-helpers/snapshot-subscription-queues))
              (str userid "has two updates in the queue"))
          (is (match? {:status :updated
                       :user-id userid
                       :client-id client-id
                       :application-update {:application-id application-id
                                            :clients (m/in-any-order [{:client-id :alice-client-id
                                                                       :user {:userid "alice"}
                                                                       :field-id "fld2" ; alice is focused on fld2
                                                                       :form-id form-id}
                                                                      {:client-id :frank-client-id
                                                                       :user {:userid "frank"}
                                                                       :field-id m/absent ; frank is just watching so these are absent
                                                                       :form-id m/absent}])
                                            :field-values m/absent}}
                      (long-poll client-id userid application-id))
              (str userid "first gets an update about alice focused on fld2"))
          (is (match? {client-id [{:application-update {:application {:application/id application-id}
                                                        :command {:type :application.command/save-draft
                                                                  :field-values [{:field "fld2" :form form-id :value "this is alice."}]}
                                                        :result {:events [{:event/type :application.event/draft-saved
                                                                           :event/actor "alice"
                                                                           :application/id application-id
                                                                           :application/field-values (m/via second {:field "fld2" :form form-id :value "this is alice."})}]}}}]}
                      (test-helpers/snapshot-subscription-queues))
              (str userid "'s queue now contains this message"))
          (is (match? {:status :updated
                       :user-id userid
                       :client-id client-id
                       :application-update {:application-id application-id
                                            :clients (m/in-any-order [{:client-id :alice-client-id
                                                                       :user {:userid "alice"}
                                                                       :field-id "fld2"
                                                                       :form-id form-id}
                                                                      {:client-id :frank-client-id
                                                                       :user {:userid "frank"}
                                                                       :field-id m/absent
                                                                       :form-id m/absent}])
                                            :field-values [{:field "fld2" :form form-id :value "this is alice."}]}}
                      (long-poll client-id userid application-id))
              (str userid " then gets an update containing the field values alice changed"))
          (is (match? {client-id []}
                      (test-helpers/snapshot-subscription-queues))
              "queues are consumed")
          (is (match? {:status :all-quiet
                       :user-id userid
                       :client-id client-id
                       :application-update m/absent}
                      (long-poll client-id userid application-id))
              "all is quiet again")))

      (testing "when alice accepts licenses" ; submits another command than save-draft
        (test-helpers/accept-licenses! {:actor "alice" :application-id application-id})
        (doseq [[userid client-id] [["frank" :frank-client-id]
                                    ["alice" :alice-client-id]]]
          (is (match? {:status :updated
                       :user-id userid
                       :client-id client-id
                       :application-update {:application-id application-id
                                            :clients (m/in-any-order [{:client-id :alice-client-id}
                                                                      {:client-id :frank-client-id}])
                                            :full-reload false
                                            :command m/absent
                                            :result m/absent
                                            :field-values m/absent}}
                      (long-poll client-id userid application-id)))
          (is (match? {:status :all-quiet
                       :user-id userid
                       :client-id client-id
                       :application-update m/absent}
                      (long-poll client-id userid application-id))))))))

(deftest test-timeout
  (testing "timeout"
    (let [{application-id :application/id} (rems.db.applications/get-application @application-id-a)]
      (with-redefs [rems.config/env (merge rems.config/env {:multi-user-editing-poll-timeout-s 1
                                                            :multi-user-editing-client-timeout "PT2s"})]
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


(deftest test-queue-overflow
  (let [{application-id :application/id
         [{form-id :form/id}] :application/forms} (rems.db.applications/get-application @application-id-a)]
    (with-redefs [rems.config/env (assoc rems.config/env
                                         :multi-user-editing-queue-capacity 3
                                         :multi-user-editing-poll-timeout-s 1)]
      (testing "frank subscribes, and the first poll creates a queue with capacity 3"
        (long-poll :frank-client-id "frank" application-id)
        (is (match? {:frank-client-id []}
                    (test-helpers/snapshot-subscription-queues))))

      (testing "for context, this is how an ArrayBlockingQueue works"
        (let [q (java.util.concurrent.ArrayBlockingQueue. (:multi-user-editing-queue-capacity rems.config/env))]
          (doseq [[msg gets-published?]
                  [["draft 1" true]
                   ["draft 2" true]
                   ["draft 3" true]
                   ["draft 4" false]
                   ["draft 5" false]]]
            (is (= gets-published? (not (zero? (.remainingCapacity q)))))
            (is (= gets-published? (.offer q msg))
                "`.offer` simply returns a boolean representing whether the element could be inserted"))
          (is (match? ["draft 1"
                       "draft 2"
                       "draft 3"
                       (m/mismatch "draft 4")
                       (m/mismatch "draft 5")]
                      (seq q))
              "the last two messages were dropped")))

      (let [frank-remaining-capacity (fn [] (.remainingCapacity ^ArrayBlockingQueue (get-in @rems.subscriptions/subscribers-a [:clients :frank-client-id :queue])))
            alice-fill-form-fld2! (fn [value] (test-helpers/fill-form-field-values! {:application-id application-id
                                                                                     :actor "alice"
                                                                                     :field-values [{:form form-id
                                                                                                     :field "fld2"
                                                                                                     :value value}]}))]
        (testing "when alice saves five drafts and frank isn't polling"
          (testing "with one draft in the queue"
            (alice-fill-form-fld2! "draft 1")
            (is (= 2 (frank-remaining-capacity)))
            (is (match? {:frank-client-id [{:application-update {:command {:type :application.command/save-draft
                                                                           :field-values (m/via second {:form form-id :field "fld2" :value "draft 1"})}}}]}
                        (test-helpers/snapshot-subscription-queues))))

          (testing "with two drafts"
            (alice-fill-form-fld2! "draft 2")
            (is (= 1 (frank-remaining-capacity)) "queue capacity is decreasing")
            (is (match? {:frank-client-id [{:application-update {:command {:field-values (m/via second {:form form-id :field "fld2" :value "draft 1"})}}}
                                           {:application-update {:command {:field-values (m/via second {:form form-id :field "fld2" :value "draft 2"})}}}]}
                        (test-helpers/snapshot-subscription-queues))))

          (testing "with a third draft that still fits in the queue"
            (alice-fill-form-fld2! "draft 3")
            (is (= 0 (frank-remaining-capacity)) "queue is now full")
            (is (match? {:frank-client-id [{:application-update {:command {:field-values (m/via second {:form form-id :field "fld2" :value "draft 1"})}}}
                                           {:application-update {:command {:field-values (m/via second {:form form-id :field "fld2" :value "draft 2"})}}}
                                           {:application-update {:command {:field-values (m/via second {:form form-id :field "fld2" :value "draft 3"})}}}]}
                        (test-helpers/snapshot-subscription-queues))))

          (testing "with fourth draft that exceeds capacity"
            (log-test/with-log
              (alice-fill-form-fld2! "draft 4")
              (is (log-test/logged? "rems.subscriptions" :info #"Queue capacity exceeded.")
                  (log-test/the-log)))
            (is (= 2 (frank-remaining-capacity)) "queue was emptied and now there's one message")
            (is (match? {:frank-client-id [{:application-update {:full-reload true}}]}
                        (test-helpers/snapshot-subscription-queues))
                "tell frank to reload"))

          (testing "with a reload message already in the queue"
            (alice-fill-form-fld2! "draft 5")
            (is (= 2 (frank-remaining-capacity)) "capacity remains 2 - there's still just one message enqueued")
            (is (match? {:frank-client-id [{:application-update {:full-reload true}}
                                           (m/mismatch {:application-update {:command {:type :application.command/save-draft}}})]}
                        (test-helpers/snapshot-subscription-queues))
                "frank is still told to reload, and no other message gets published until frank reads this")))

        (testing "when frank eventually polls"
          (is (match? {:application-update {:full-reload true}}
                      (long-poll :frank-client-id "frank" application-id))
              "he learns that he needs to reload the application")
          (is (match? {:status :all-quiet} ; not "draft 5"
                      (long-poll :frank-client-id "frank" application-id))
              "there are no more updates for frank")
          (is (= "draft 5"
                 (->> (rems.db.applications/get-application application-id)
                      :application/forms
                      (filter (comp #{form-id} :form/id))
                      (mapcat :form/fields)
                      (filter (comp #{"fld2"} :field/id))
                      (some :field/value)))
              "the application has the latest value")) ; for context

        (testing "when frank has consumed the reload message from the queue"
          (alice-fill-form-fld2! "draft 6")
          (alice-fill-form-fld2! "draft 7")
          (is (= 1 (frank-remaining-capacity)) "updates get enqueued again")
          (are [msg] (match? msg (long-poll :frank-client-id "frank" application-id))
            {:application-update {:field-values (m/via second {:form form-id :field "fld2" :value "draft 6"})}}
            {:application-update {:field-values (m/via second {:form form-id :field "fld2" :value "draft 7"})}}
            {:status :all-quiet}))))))
