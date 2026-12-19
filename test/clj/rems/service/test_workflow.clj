(ns ^:integration rems.service.test-workflow
  (:require [clj-time.core :as time]
            [clojure.test :refer :all]
            [rems.api.applications :as applications-api]
            [rems.db.applications]
            [rems.db.test-data-helpers :as test-helpers]
            [rems.db.testing :refer [rollback-db-fixture test-db-fixture]]
            [rems.db.workflow]
            [rems.service.command :as command]
            [rems.service.fix-userid :as fix-userid]
            [rems.service.workflow]
            [rems.testing-util :refer [with-user]]))

(use-fixtures :once test-db-fixture)
(use-fixtures :each rollback-db-fixture)

(defn- create-users []
  (test-helpers/create-user! {:userid "alice" :name "Alice Applicant" :email "alice@example.com"})
  (test-helpers/create-user! {:userid "user1" :name "User 1" :email "user1@example.com"})
  (test-helpers/create-user! {:userid "user2" :name "User 2" :email "user2@example.com"})
  (test-helpers/create-user! {:userid "user3" :name "User 3" :email "user3@example.com"})
  (test-helpers/create-user! {:userid "owner" :name "owner" :email "owner@example.com"} :owner))

(deftest test-create-workflow
  (create-users)

  (with-user "owner"
    (test-helpers/create-organization! {:organization/id "abc" :organization/name {:en "ABC"} :organization/short-name {:en "ABC"}})
    (testing "default workflow with forms"
      (let [form-id (test-helpers/create-form! {:form/internal-name "workflow form"
                                                :form/external-title {:en "Workflow Form EN"
                                                                      :fi "Workflow Form FI"
                                                                      :sv "Workflow Form SV"}
                                                :form/fields [{:field/type :text
                                                               :field/title {:fi "fi" :sv "sv" :en "en"}
                                                               :field/optional true}]})
            wf-id (test-helpers/create-workflow! {:organization {:organization/id "abc"}
                                                  :type :workflow/default
                                                  :title "the title"
                                                  :handlers ["user1" "user2"]
                                                  :forms [{:form/id form-id}]})]
        (is (= {:id wf-id
                :organization {:organization/id "abc" :organization/name {:en "ABC"} :organization/short-name {:en "ABC"}}
                :title "the title"
                :workflow {:type :workflow/default
                           :handlers [{:userid "user1" :name "User 1" :email "user1@example.com"}
                                      {:userid "user2" :name "User 2" :email "user2@example.com"}]
                           :forms [{:form/id form-id
                                    :form/internal-name "workflow form"
                                    :form/external-title {:en "Workflow Form EN"
                                                          :fi "Workflow Form FI"
                                                          :sv "Workflow Form SV"}}]
                           :licenses []}
                :enabled true
                :archived false}
               (rems.service.workflow/get-workflow wf-id)))))

    (testing "decider workflow"
      (let [wf-id (test-helpers/create-workflow! {:organization {:organization/id "abc"}
                                                  :type :workflow/decider
                                                  :title "the title"
                                                  :handlers ["user1" "user2"]})]
        (is (= {:id wf-id
                :organization {:organization/id "abc" :organization/name {:en "ABC"} :organization/short-name {:en "ABC"}}
                :title "the title"
                :workflow {:type :workflow/decider
                           :handlers [{:userid "user1" :name "User 1" :email "user1@example.com"}
                                      {:userid "user2" :name "User 2" :email "user2@example.com"}]
                           :forms []
                           :licenses []}
                :enabled true
                :archived false}
               (rems.service.workflow/get-workflow wf-id)))))

    (testing "master workflow"
      (let [wf-id (test-helpers/create-workflow! {:organization {:organization/id "abc"}
                                                  :type :workflow/master
                                                  :title "the title"
                                                  :handlers ["user1" "user2"]})]
        (is (= {:id wf-id
                :organization {:organization/id "abc" :organization/name {:en "ABC"} :organization/short-name {:en "ABC"}}
                :title "the title"
                :workflow {:type :workflow/master
                           :handlers [{:userid "user1" :name "User 1" :email "user1@example.com"}
                                      {:userid "user2" :name "User 2" :email "user2@example.com"}]
                           :forms []
                           :licenses []}
                :enabled true
                :archived false}
               (rems.service.workflow/get-workflow wf-id)))))))

(deftest test-edit-workflow
  (create-users)

  (with-user "owner"
    (test-helpers/create-organization! {:organization/id "abc" :organization/name {:en "ABC"} :organization/short-name {:en "ABC"}})
    (testing "change title and remove voting"
      (let [licid (test-helpers/create-license! {:organization {:organization/id "abc"}})
            wf-id (test-helpers/create-workflow! {:organization {:organization/id "abc"}
                                                  :type :workflow/master
                                                  :title "original title"
                                                  :handlers ["user1"]
                                                  :licenses [licid]
                                                  :voting {:type :handlers-vote}})]
        (is (= {:id wf-id
                :title "original title"
                :workflow {:type :workflow/master
                           :handlers [{:userid "user1" :name "User 1" :email "user1@example.com"}]
                           :forms []
                           :licenses [{:license/id licid}]
                           :voting {:type :handlers-vote}}}
               (-> (rems.service.workflow/get-workflow wf-id)
                   (select-keys [:id :title :workflow])
                   (update-in [:workflow :licenses]
                              (partial map #(select-keys % [:license/id]))))))

        (rems.service.workflow/edit-workflow! {:id wf-id
                                               :title "changed title"
                                               :voting nil})
        (is (= {:id wf-id
                :title "changed title"
                :workflow {:type :workflow/master
                           :handlers [{:userid "user1" :name "User 1" :email "user1@example.com"}]
                           :forms []
                           :licenses [{:license/id licid}]}}
               (-> (rems.service.workflow/get-workflow wf-id)
                   (select-keys [:id :title :workflow])
                   (update-in [:workflow :licenses]
                              (partial map #(select-keys % [:license/id]))))))))

    (testing "change handlers"
      (let [wf-id (test-helpers/create-workflow! {:organization {:organization/id "abc"}
                                                  :type :workflow/master
                                                  :title "original title"
                                                  :handlers ["user1"]})
            cat-id (test-helpers/create-catalogue-item! {:actor "owner" :workflow-id wf-id})
            app-id (test-helpers/create-application! {:catalogue-item-ids [cat-id] :actor "alice"})]

        (let [app (rems.db.applications/get-application app-id)]
          (is (= {"alice" #{:applicant} "user1" #{:handler}} (:application/user-roles app)))
          (is (= [{:userid "user1" :name "User 1" :email "user1@example.com"}] (get-in app [:application/workflow :workflow.dynamic/handlers]))))

        (testing "before changing handlers"
          (is (= [] (mapv :application/id (rems.db.applications/get-all-applications-full "user1"))) "handler can't see draft")
          (is (= [] (rems.db.applications/get-all-applications-full "user2")))

          (test-helpers/submit-application {:application-id app-id :actor "alice"})

          (is (= [app-id] (mapv :application/id (rems.db.applications/get-all-applications-full "user1"))))
          (is (= [] (rems.db.applications/get-all-applications-full "user2"))))

        (rems.service.workflow/edit-workflow! {:id wf-id
                                               :handlers ["user2"]})

        (testing "handlers should have changed"
          (let [app (rems.db.applications/get-application app-id)]
            (is (= {"alice" #{:applicant} "user2" #{:handler}} (:application/user-roles app)))
            (is (= [{:userid "user2" :name "User 2" :email "user2@example.com"}] (get-in app [:application/workflow :workflow.dynamic/handlers]))))

          (is (= [] (rems.db.applications/get-all-applications-full "user1")))
          (is (= [app-id] (mapv :application/id (rems.db.applications/get-all-applications-full "user2")))))

        (is (= {:id wf-id
                :title "original title"
                :workflow {:type :workflow/master
                           :handlers [{:userid "user2" :name "User 2" :email "user2@example.com"}]
                           :forms []
                           :licenses []}}
               (-> (rems.service.workflow/get-workflow wf-id)
                   (select-keys [:id :title :workflow]))))))))


(deftest test-get-workflow
  (create-users)
  (with-user "owner"
    (testing "not found"
      (is (nil? (rems.service.workflow/get-workflow 123))))))

(deftest test-workflow-list-edits-apply-to-new-requests
  (create-users)
  (let [wf-id (test-helpers/create-workflow! {:handlers ["user3"]
                                              :reviewers ["user1" "user2"]
                                              :deciders ["user1" "user2"]})
        cat-id (test-helpers/create-catalogue-item! {:actor "owner" :workflow-id wf-id})
        app-id (test-helpers/create-application! {:catalogue-item-ids [cat-id] :actor "alice"})
        request-types [[:application.command/request-review :reviewers]
                       [:application.command/request-decision :deciders]]]
    (test-helpers/submit-application {:application-id app-id :actor "alice"})
    (doseq [[type recipients] request-types]
      (test-helpers/command! {:type type :application-id app-id :actor "user3" recipients ["user1"]}))

    (with-user "owner"
      (is (:success (rems.service.workflow/edit-workflow! {:id wf-id :reviewers ["user2"] :deciders ["user2"]}))))
    (with-user "user3"
      (is (= ["user2"] (mapv :userid (applications-api/get-reviewers app-id))))
      (is (= ["user2"] (mapv :userid (applications-api/get-deciders app-id)))))
    (doseq [[type recipients] request-types]
      (is (= :t.actions.errors/not-in-workflow-roster
             (-> (command/command! {:time (time/now) :type type :application-id app-id
                                    :actor "user3" recipients ["user1"]})
                 :errors first :type))))
    (test-helpers/command! {:type :application.command/review :application-id app-id :actor "user1"})
    (test-helpers/command! {:type :application.command/decide :application-id app-id
                            :actor "user1" :decision :approved})

    (with-user "owner"
      (is (:success (rems.service.workflow/edit-workflow! {:id wf-id :reviewers [] :deciders []}))))
    (with-user "user3"
      (is (some #{"owner"} (map :userid (applications-api/get-reviewers app-id))))
      (is (some #{"owner"} (map :userid (applications-api/get-deciders app-id)))))
    (doseq [[type recipients] request-types]
      (test-helpers/command! {:type type :application-id app-id :actor "user3" recipients ["owner"]}))))

(deftest test-fix-userid-updates-workflow-lists
  (create-users)
  (let [wf-id (test-helpers/create-workflow! {:handlers ["user3"] :reviewers ["user1"] :deciders ["user1" "user2"]})]
    (fix-userid/fix-workflow "user1" "renamed" false)
    (let [workflow (:workflow (rems.db.workflow/get-workflow wf-id))]
      (is (= ["renamed"] (mapv :userid (:reviewers workflow))))
      (is (= ["renamed" "user2"] (mapv :userid (:deciders workflow)))))))

(deftest test-get-handlers
  (create-users)
  (with-user "owner"
    (let [wf1 (test-helpers/create-workflow! {:type :workflow/default
                                              :title "workflow2"
                                              :handlers ["user1"
                                                         "user2"]})
          wf2 (test-helpers/create-workflow! {:type :workflow/default
                                              :title "workflow2"
                                              :handlers ["user2"
                                                         "user3"]})]

      (testing "returns distinct handlers from all workflows"
        (is (= #{"user1" "user2" "user3"}
               (rems.db.workflow/get-handlers))))

      (testing "ignores disabled workflows"
        (rems.service.workflow/set-workflow-enabled! {:id wf1 :enabled false})
        (is (= #{"user2" "user3"}
               (rems.db.workflow/get-handlers))))

      (testing "ignores archived workflows"
        (rems.service.workflow/set-workflow-archived! {:id wf2 :archived true})
        (is (= #{}
               (rems.db.workflow/get-handlers)))))))
