(ns rems.test-application
  (:require [clojure.test :refer [deftest is testing]]
            [rems.application :refer [update-unless-dirty]]))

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
