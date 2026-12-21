(ns rems.test-application
  (:require [clojure.test :refer [deftest is testing]]
            [rems.application :as application :refer [update-unless-dirty]]))

(deftest test-update-unless-dirty
  (let [current-form-values {1 {"fld1" "local 1"
                                "fld2" "local 2"
                                "conditional" "hidden answer"}
                             2 {"fld1" "form 2 local"}}]
    (testing "nothing to merge"
      (is (= current-form-values (update-unless-dirty current-form-values #{} [])))
      (is (= current-form-values (update-unless-dirty current-form-values nil nil))))

    (testing "clean fields take the incoming value"
      (is (= {1 {"fld1" "remote 1"
                 "fld2" "local 2"
                 "conditional" "hidden answer"}
              2 {"fld1" "form 2 local"}}
             (update-unless-dirty current-form-values #{} [{:form 1 :field "fld1" :value "remote 1"}]))))

    (testing "fields missing from the incoming values are kept"
      (is (= "hidden answer"
             (get-in (update-unless-dirty current-form-values #{} [{:form 1 :field "fld1" :value "remote 1"}
                                                                   {:form 1 :field "fld2" :value "remote 2"}])
                     [1 "conditional"]))
          "a conditional field missing from the update keeps its value"))

    (testing "dirty fields keep the local value"
      (is (= {1 {"fld1" "local 1"
                 "fld2" "remote 2"
                 "conditional" "hidden answer"}
              2 {"fld1" "form 2 local"}}
             (update-unless-dirty current-form-values
                                  #{[1 "fld1"]}
                                  [{:form 1 :field "fld1" :value "remote 1"}
                                   {:form 1 :field "fld2" :value "remote 2"}])))
      (is (= "" (get-in (update-unless-dirty (assoc-in current-form-values [1 "fld1"] "")
                                             #{[1 "fld1"]}
                                             [{:form 1 :field "fld1" :value "remote 1"}])
                        [1 "fld1"]))
          "a field that was cleared locally stays cleared"))

    (testing "incoming values for fields without a local value are added"
      (is (= {1 {"new" "remote"}}
             (update-unless-dirty nil #{} [{:form 1 :field "new" :value "remote"}])))
      (is (= "remote"
             (get-in (update-unless-dirty current-form-values #{} [{:form 3 :field "fld1" :value "remote"}])
                     [3 "fld1"]))))))

(deftest test-fetch-application-result
  (let [db {::application/application {:initialized? true
                                       :data {:application/forms [{:form/id 1
                                                                   :form/fields [{:field/id "fld1" :field/value "old 1" :field/visible true}
                                                                                 {:field/id "fld2" :field/value "old 2" :field/visible true}
                                                                                 {:field/id "conditional" :field/value "" :field/visible false}]}]}}
            ::application/edit-application {:field-values {1 {"fld1" "local 1"
                                                              "fld2" "old 2"
                                                              "conditional" "hidden answer"}}
                                            :dirty-fields #{[1 "fld1"]}}}
        field-values #(get-in % [::application/edit-application :field-values])
        fetched-application {:application/forms [{:form/id 1
                                                  :form/fields [{:field/id "fld1" :field/value "remote 1" :field/visible true}
                                                                {:field/id "fld2" :field/value "remote 2" :field/visible true}
                                                                {:field/id "conditional" :field/value "" :field/visible false}]}]}]
    (testing "with a reload pushed by the server (:merge)"
      (let [result (application/fetch-application-result db fetched-application :merge)]
        (is (= fetched-application (get-in result [::application/application :data]))
            "the application data is updated")
        (is (= {1 {"fld1" "local 1"
                   "fld2" "remote 2"
                   "conditional" "hidden answer"}}
               (field-values result))
            "clean fields take the server value, the dirty field and the hidden conditional answer are kept")
        (is (= #{[1 "fld1"]} (get-in result [::application/edit-application :dirty-fields]))
            "dirty fields are still tracked")))

    (testing "with a reload without considering field values (false)"
      (is (= (field-values db)
             (field-values (application/fetch-application-result db fetched-application false)))
          "the edit state is left alone"))

    (testing "with a full reload (true) reinitializes the edit state from the server"
      (is (= {1 {"fld1" "remote 1"
                 "fld2" "remote 2"
                 "conditional" ""}}
             (field-values (application/fetch-application-result db fetched-application true)))))

    (testing "the first fetch initializes the edit state whatever the mode"
      (is (= {1 {"fld1" "remote 1"
                 "fld2" "remote 2"
                 "conditional" ""}}
             (field-values (application/fetch-application-result {} fetched-application :merge)))))))
