(ns ^:browser rems.test-browser
  "REMS Browser tests.

  For the test database, you need to run these tests in the :test profile to get the right :database-url and :port.

  For development development tests, you can run against a running instance with:

  (rems.browser-test-util/init-driver! :chrome \"http://localhost:3000/\" :development)

  NB: Don't use etaoin directly but use it from the `browser-test-util` library that removes the need to pass the driver."
  (:require [clj-http.client :as http]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [compose-fixtures deftest is testing
                                  use-fixtures]]
            [clojure.tools.logging :as log]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [medley.core :refer [find-first]]
            [mount.core :as mount]
            [rems.api.testing :refer [api-response read-ok-body
                                      standalone-fixture]]
            [rems.browser-test-util :as btu]
            [rems.common.util :refer [getx not-blank]]
            [rems.config]
            [rems.db.api-key]
            [rems.db.applications]
            [rems.db.catalogue]
            [rems.db.entitlements]
            [rems.db.test-data-helpers :as test-helpers]
            [rems.db.test-data-users :as test-users]
            [rems.db.testing :refer [save-cache-statistics!]]
            [rems.db.user-settings]
            [rems.db.workflow]
            [rems.handler]
            [rems.logging]
            [rems.main]
            [rems.service.application]
            [rems.service.catalogue]
            [rems.service.form]
            [rems.service.invitation]
            [rems.service.organizations]
            [rems.service.resource]
            [rems.service.test-data :as test-data]
            [rems.service.workflow]
            [rems.subscriptions]
            [rems.testing-util :refer [with-fake-login-users with-user]]
            [rems.text :refer [localize-time text with-language]]
            [rems.user-simulator]))

(comment ; convenience for development testing
  (btu/init-driver! :chrome "http://localhost:3000/" :development))

(defn- create-test-data [f]
  (test-helpers/assert-no-existing-data!)
  (rems.db.api-key/add-api-key! 42 {:comment "test data"})
  ;; Organizations
  (test-helpers/create-organization! {:actor "owner"})
  (test-helpers/create-organization! {:actor "owner"
                                      :organization/id "nbn"
                                      :organization/name {:fi "NBN" :en "NBN" :sv "NBN"}
                                      :organization/short-name {:fi "NBN" :en "NBN" :sv "NBN"}
                                      :organization/owners [{:userid "organization-owner2"}]
                                      :organization/review-emails []})
  ;; Users
  (test-helpers/create-user! (get test-users/+fake-user-data+ "owner"))
  (test-helpers/create-user! (get test-users/+fake-user-data+ "carl"))
  (test-helpers/create-user! (get test-users/+fake-user-data+ "handler"))
  (test-helpers/create-user! (get test-users/+fake-user-data+ "reporter") :reporter)
  (test-helpers/create-user! {:userid "applicant" :organizations [{:organization/id "default"}]})
  (test-helpers/create-user! (get test-users/+fake-user-data+ "alice"))
  (test-helpers/create-user! (get test-users/+fake-user-data+ "developer"))
  (test-helpers/create-workflow! nil) ;;master workflow
  ;; Forms, workflows etc.
  ;; These should match the rems.service.test-data closely enough
  ;; so that one can use also development mode and dev db
  ;; with the tests
  (let [link (test-helpers/create-license! {:actor "owner"
                                            :license/type :link
                                            :organization {:organization/id "nbn"}
                                            :license/title {:en "CC Attribution 4.0"
                                                            :fi "CC Nimeä 4.0"
                                                            :sv "CC Erkännande 4.0"}
                                            :license/link {:en "https://creativecommons.org/licenses/by/4.0/legalcode"
                                                           :fi "https://creativecommons.org/licenses/by/4.0/legalcode.fi"
                                                           :sv "https://creativecommons.org/licenses/by/4.0/legalcode.sv"}})
        text (test-helpers/create-license! {:actor "owner"
                                            :license/type :text
                                            :organization {:organization/id "nbn"}
                                            :license/title {:en "General Terms of Use"
                                                            :fi "Yleiset käyttöehdot"
                                                            :sv "Allmänna villkor"}
                                            :license/text {:en (apply str (repeat 10 "License text in English. "))
                                                           :fi (apply str (repeat 10 "Suomenkielinen lisenssiteksti. "))
                                                           :sv (apply str (repeat 10 "Licens på svenska. "))}})
        wfid (test-helpers/create-workflow! {:type :workflow/default
                                             :title "Default workflow"
                                             :handlers ["handler" "developer"]
                                             :licenses [link text]})
        decider-wf (test-helpers/create-workflow! {:actor "owner"
                                                   :organization {:organization/id "nbn"}
                                                   :title "Decider workflow"
                                                   :type :workflow/decider
                                                   :handlers ["carl" "handler"]
                                                   :licenses [link text]})
        form (test-data/create-all-field-types-example-form! "owner" {:organization/id "nbn"} "Example form with all field types" {:en "Example form with all field types"
                                                                                                                                   :fi "Esimerkkilomake kaikin kenttätyypein"
                                                                                                                                   :sv "Exempelblankett med alla fälttyper"})
        simple-form (test-helpers/create-form! {:actor "owner"
                                                :organization {:organization/id "nbn"}
                                                :form/internal-name "Simple form"
                                                :form/external-title {:en "Simple Form"
                                                                      :fi "Yksinkertainen lomake"
                                                                      :sv "Enkelt Blankett"}
                                                :form/fields [{:field/title {:en "Simple text field"
                                                                             :fi "Yksinkertainen tekstikenttä"
                                                                             :sv "Textfält"}
                                                               :field/optional false
                                                               :field/type :text
                                                               :field/max-length 100
                                                               :field/privacy :private}]})
        res-id1 (test-helpers/create-resource! nil)
        res-id2 (test-helpers/create-resource! nil)
        ;; duo-resource (test-helpers/create-resource! {:resource-ext-id "All DUO codes with restrictions"
        ;;                                              :organization {:organization/id "nbn"}
        ;;                                              :resource/duo {:duo/codes [{:id "DUO:0000007" :restrictions [{:type :mondo
        ;;                                                                                                            :values ["MONDO:0000015"]}]}
        ;;                                                                         {:id "DUO:0000012" :restrictions [{:type :topic
        ;;                                                                                                            :values ["my research type"]}]}
        ;;                                                                         {:id "DUO:0000020" :restrictions [{:type :collaboration
        ;;                                                                                                            :values ["developers"]}]}
        ;;                                                                         {:id "DUO:0000022" :restrictions [{:type :location
        ;;                                                                                                            :values ["egentliga finland"]}]}
        ;;                                                                         {:id "DUO:0000024" :restrictions [{:type :date
        ;;                                                                                                            :values ["2021-10-29"]}]}
        ;;                                                                         {:id "DUO:0000025" :restrictions [{:type :months
        ;;                                                                                                            :values ["120"]}]}
        ;;                                                                         {:id "DUO:0000026" :restrictions [{:type :users
        ;;                                                                                                            :values ["alice"]}]}
        ;;                                                                         {:id "DUO:0000027" :restrictions [{:type :project
        ;;                                                                                                            :values ["rems"]}]}
        ;;                                                                         {:id "DUO:0000028" :restrictions [{:type :institute
        ;;                                                                                                            :values ["csc"]}]}]}})
        item-id1 (test-helpers/create-catalogue-item! {:form-id form :workflow-id wfid :title {:en "Default workflow" :fi "Oletustyövuo"
                                                                                               :sv "Standard arbetsflöde"} :resource-id res-id1})
        _ (test-helpers/create-catalogue-item! {:form-id simple-form
                                                :workflow-id wfid
                                                :title {:en "Default workflow with private form"
                                                        :fi "Oletustyövuo yksityisellä lomakkeella"
                                                        :sv "Standard arbetsflöde med privat blankett"}
                                                :resource-id res-id2})
        ;; item-id3 (test-helpers/create-catalogue-item! {:form-id _simple-form :workflow-id wfid :title {:en "Default workflow with DUO codes" :fi "Oletustyövuo DUO-koodeilla"
        ;;                                                                                                :sv "Standard blankettarbetsflöde med DUO-koder"} :resource-id duo-resource})
        app-id (test-helpers/create-draft! "applicant" [item-id1] "draft")]
    (test-helpers/submit-application {:application-id app-id
                                      :actor "applicant"}))
  (f))

(defn test-dev-or-standalone-fixture
  "Depending on if we are trying to develop browser tests or
  run them for real, we use an existing server and db or
  boot everything up and recreate test data too."
  [f]
  (if (= :development (btu/test-ctx :mode))
    (f)
    ((compose-fixtures standalone-fixture create-test-data) f)))

(use-fixtures
  :each
  btu/reset-context-fixture
  btu/smoke-test-fixture
  btu/init-driver-fixture
  (fn reset-multiplayer-clients [f]
    (f)
    (reset! rems.subscriptions/subscribers-a nil))
  (fn [f] ; XXX: currently no cache reset per each test, so just export statistics for kaocha plugin
    (f)
    (save-cache-statistics!)))

(use-fixtures
  :once
  btu/ensure-empty-directories-fixture
  test-dev-or-standalone-fixture
  btu/accessibility-report-fixture)

;;; common functionality

(defn create-and-approve-application! [{:keys [catalogue-item-ids actor time handler] :as args}]
  (let [app-id (test-helpers/create-application! args)]
    (test-helpers/submit-application (-> args
                                         (dissoc :catalogue-item-ids)
                                         (assoc :application-id app-id)))
    (test-helpers/command! {:type :application.command/approve
                            :application-id app-id
                            :actor "handler"})))
(defn logout []
  (btu/scroll-and-click :logout)
  (btu/wait-visible {:css ".login-component"}))

(defn login-as [username]
  ;; for convenience, log out if logged in already, otherwise scroll-and-click throws
  (when (btu/visible? :logout)
    (logout))
  (btu/go (btu/get-server-url))
  (btu/screenshot "landing-page")
  (btu/gather-axe-results "landing-page")
  (btu/scroll-and-click {:css ".login-btn"})

  (when (btu/visible? :show-special-users) ; sometimes the user is in the hidden part
    (btu/scroll-and-click :show-special-users))
  (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text username}])
  ;; NB. it's better to use wait-visible instead of
  ;; eventually-visible? in utils like this because we want the line
  ;; in the original test in the error, not a line in this util with
  ;; no info of where it was called from.
  (btu/wait-visible :logout)
  (btu/screenshot "logged-in")
  (btu/gather-axe-results "logged-in"))

(defn click-navigation-menu [link-text]
  (btu/scroll-and-click [:big-navbar {:tag :a :fn/text link-text}]))

(defn selected-navigation-menu? [link-text]
  (btu/has-class? [:big-navbar {:tag :a :fn/text link-text}] "active"))

(defn wait-page-title
  "Waits until main header is visible with given text, and document title has the same value."
  [title-text]
  (btu/wait-visible {:tag :h1 :fn/text title-text})
  (btu/wait-predicate #(= title-text (btu/get-title))
                      #(do {:document-title (btu/get-title)})))

(defn go-to-catalogue []
  (click-navigation-menu "Catalogue")
  (wait-page-title "Catalogue – REMS")
  (btu/wait-page-loaded)
  (btu/screenshot "catalogue-page")
  (btu/gather-axe-results "catalogue-page"))

(defn go-to-applications []
  (click-navigation-menu "Applications")
  (wait-page-title "Applications – REMS")
  (btu/wait-page-loaded)
  (btu/screenshot "applications-page")
  (btu/gather-axe-results "applications-page"))

(defn go-to-actions []
  (click-navigation-menu "Actions")
  (wait-page-title "Actions – REMS")
  (btu/wait-page-loaded)
  (btu/screenshot "actions-page")
  (btu/gather-axe-results "actions-page"))

(defn go-to-application [application-id]
  (btu/go (str (btu/get-server-url) "application/" application-id))
  (btu/wait-page-loaded)
  (btu/screenshot "application-page")
  (btu/gather-axe-results "application-page"))

(defn click-administration-menu [link-text]
  (btu/scroll-and-click [:administration-menu {:tag :a :fn/text link-text}]))

(defn go-to-admin [link-text]
  (when-not (selected-navigation-menu? "Administration")
    (click-navigation-menu "Administration")
    (btu/wait-page-loaded))
  (click-administration-menu link-text)
  (wait-page-title (str link-text " – REMS"))
  (btu/wait-page-loaded)
  (btu/screenshot (str "administration-page-" (str/replace link-text " " "-"))))

(defn go-to-categories []
  (go-to-admin "Catalogue items")
  (is (btu/eventually-visible? :catalogue))
  (btu/scroll-and-click {:fn/text "Manage categories"})
  (is (btu/eventually-visible? :categories)))

(defn language-label [language]
  (case language
    :en "English"
    :fi "Suomi"
    :sv "Svenska"))

(defn change-language [language]
  (btu/scroll-and-click [{:css ".language-switcher"}
                         {:fn/text (language-label language)}])
  ;; wait for the new language to take effect
  (btu/wait-predicate #(= (btu/value-of [{:css ".footer-text"}])
                          (with-language language
                            (text :t/footer)))))

(defmacro with-change-language
  "Executes body between calls to `(change-language language)`
   and `(change-language :en)`."
  [language & body]
  `(do
     (try
       (change-language ~language)
       ~@body
       (finally
         (change-language :en)))))

(defn aria-controls [& [id]]
  (if id
    (format "[aria-controls='%s']" (name id))
    "[aria-controls]"))

(defn aria-expanded [& [value]]
  (if (some? value)
    (format "[aria-expanded='%s']" (true? value))
    "[aria-expanded]"))

(defn open-collapsible [id]
  (btu/scroll-and-click {:css (str (aria-controls id) (aria-expanded false))})
  (btu/wait-visible [{:id (name id)}
                     {:css ".collapse-open"}]))

;;; catalogue page

(defn ->add-to-cart-button-q
  ([resource-name] (->add-to-cart-button-q resource-name :catalogue))
  ([resource-name selector]
   [selector
    {:fn/text resource-name}
    {:xpath "./ancestor::tr"}
    {:css ".add-to-cart"}])
  ([resource-name selector & selectors]
   (mapv (partial ->add-to-cart-button-q resource-name) (cons selector selectors))))

(defn ->remove-from-cart-button-q
  ([resource-name] (->remove-from-cart-button-q resource-name :catalogue))
  ([resource-name selector]
   [selector
    {:fn/text resource-name}
    {:xpath "./ancestor::tr"}
    {:css ".remove-from-cart"}])
  ([resource-name selector & selectors]
   (mapv (partial ->remove-from-cart-button-q resource-name) (cons selector selectors))))

(defn add-to-cart [resource-name]
  (btu/scroll-and-click (->add-to-cart-button-q resource-name)))

(defn remove-from-cart [resource-name]
  (btu/scroll-and-click (->remove-from-cart-button-q resource-name)))

(defn click-cart-apply [q]
  (btu/scroll-and-click q)
  (is (btu/eventually-visible? {:tag :h1 :fn/has-text "Application"}))
  (btu/wait-page-loaded)
  (btu/screenshot "application-page")
  (btu/gather-axe-results "application-page"))

(defn click-cart-apply-bundle []
  (click-cart-apply [{:css "table.cart"}
                     {:fn/has-text "Apply for"}
                     {:xpath "./ancestor::tr"}
                     {:css ".apply-for-catalogue-items"}]))

(defn click-cart-apply-single []
  (click-cart-apply [{:css ".rems-table.cart"}
                     {:css ".apply-for-catalogue-items"}]))

;;; application page

(defn- slurp-localized-fields [selector]
  (->> (for [form-group (btu/query-all [selector {:fn/has-classes [:form-group
                                                                   :localized-field]}])
             :when (btu/visible-el? form-group)
             :let [label (btu/get-element-text-el (btu/child form-group {:tag :label}))]
             row (btu/children form-group {:fn/has-class :row})
             :let [k (btu/get-element-text-el (btu/child row {:tag :label}))
                   k (str label " (" k ")")
                   v (btu/first-value-of-el row [{:css ".form-control"}
                                                 {:css ".dropdown-container"}
                                                 {:css ".list-group"}
                                                 {:tag :a}])]]
         [k v])
       (into {})))

(defn slurp-fields [selector]
  (->> (for [row (btu/query-all [selector {:fn/has-class :form-group}])
             :when (and (btu/visible-el? row)
                        (not (btu/has-class-el? row :localized-field))) ; ignore localized fields
             :let [k (btu/get-element-text-el (btu/child row {:tag :label}))
                   v (btu/first-value-of-el row [{:css ".form-control"}
                                                 {:css ".dropdown-container"}
                                                 {:css ".list-group"}
                                                 {:tag :a}])]]
         [k v])
       (into {})
       (merge (slurp-localized-fields selector))))

(defn slurp-tds
  "Slurp the td-elements from elements found with `selectors` into a map."
  [& selectors]
  (for [row-el (btu/query-all (vec selectors))]
    (->> (for [td (btu/children row-el {:css "td"})
               :let [k (str/trim (btu/get-element-attr-el td "class"))
                     v (btu/first-value-of-el td)]]
           [k v])
         (into {}))))

(defn slurp-table
  "Slurp the table element found with `selectors` into a map."
  [& selectors]
  (slurp-tds (vec (concat selectors [{:css "tr"}]))))

(defn slurp-rows
  "Like `slurp-table` but assumes a header row needs to be skipped."
  [& selectors]
  (rest (apply slurp-table selectors)))

(defn slurp-cart []
  (slurp-table {:css ".rems-table.cart"}))

(defn find-rows [table-selectors child-selector]
  (for [row (btu/query-all (vec (concat table-selectors [{:css "tr"}])))
        :when (seq (btu/children row child-selector))]
    row))

(defn click-row-action [table-selectors child-selector button-selector]
  (let [rows (seq (find-rows table-selectors child-selector))]
    (is (= 1 (count rows)))
    (btu/scroll-and-click-el
     (btu/child (first rows)
                button-selector))))

(defn- select-button-by-label [label]
  {:css ".btn" :fn/text label})

(defn get-field-id [label & [opts]]
  (let [id (-> (btu/query-all {:tag :label :fn/has-text label})
               (nth (:index opts 0))
               (btu/get-element-attr-el :for))]
    id))

(defn get-form-field-id [label & [opts]]
  (let [id (-> (btu/query-all {:css ".fields > *"})
               (->> (mapcat #(btu/children % {:tag :label :fn/has-text label})))
               (nth (:index opts 0))
               (btu/get-element-attr-el :for))]
    id))

(defn clear-form-field [label & [opts]]
  (btu/clear {:id (get-form-field-id label opts)}))

(defn fill-form-field
  "Fills a form field named by `label` with `text`.

  Optionally give `:index` when several items match. It starts from 0."
  [label text & [opts]]
  (let [id (get-form-field-id label opts)]
    (btu/scroll-query {:id id} {"block" "center"})
    ;; XXX: need to use `fill-human`, because `fill` is so quick that the form drops characters here and there
    (btu/fill-human {:id id} text)
    (keyword id)))

(defn fill-localized-form-field
  "Fills a localized form field `langcode`, named by `field-label`, with `text`."
  [field-label langcode text]
  (let [id (-> (btu/query-all {:css ".fields > *"})
               (->> (filter #(seq (btu/children % {:fn/has-text field-label})))
                    (mapcat #(btu/children % {:tag :label :fn/has-text langcode})))
               first
               (btu/get-element-attr-el :for))]
    ;; XXX: need to use `fill-human`, because `fill` is so quick that the form drops characters here and there
    (btu/fill-human {:id id} text)))

(defn set-date [id date]
  ;; XXX: The date format depends on operating system settings and is unaffected by browser locale,
  ;;      so we cannot reliably know the date format to type into the date field and anyways WebDriver
  ;;      support for date fields seems buggy. Changing the field with JavaScript is more reliable.
  (btu/js-execute
   ;; XXX: React workaround for dispatchEvent, see https://github.com/facebook/react/issues/10135
   "
   function setNativeValue(element, value) {
       const { set: valueSetter } = Object.getOwnPropertyDescriptor(element, 'value') || {}
       const prototype = Object.getPrototypeOf(element)
       const { set: prototypeValueSetter } = Object.getOwnPropertyDescriptor(prototype, 'value') || {}

       if (prototypeValueSetter && valueSetter !== prototypeValueSetter) {
           prototypeValueSetter.call(element, value)
       } else if (valueSetter) {
           valueSetter.call(element, value)
       } else {
           throw new Error('The given element does not have a value setter')
       }
   }
   var field = document.getElementById(arguments[0])
   setNativeValue(field, arguments[1])
   field.dispatchEvent(new Event('change', {bubbles: true}))
   "
   id date))

(defn set-date-for-label [label date]
  (let [id (get-form-field-id label)]
    (set-date id date)))

(defn clear-option [label]
  (let [id (btu/get-element-attr {:tag :label :fn/has-text label} :for)]
    (btu/clear {:id id})))

(defn select-option [label option]
  (btu/wait-for-idle)
  (let [id (btu/get-element-attr {:tag :label :fn/has-text label} :for)]
    (btu/wait-enabled {:id id})
    (btu/fill {:id id} option etaoin.keys/enter))) ; XXX: react-select does not accept new value without pressing enter

(defn select-option-id [id option]
  (btu/wait-for-idle)
  (btu/wait-enabled {:id id})
  (btu/fill {:id id} option etaoin.keys/enter)) ; as above

(defn remove-option [label option & [opts]]
  (let [value-class "dropdown-select__multi-value"
        selector (filterv some?
                          [(when (:field opts) {:css ".fields"})
                           {:tag :label :fn/has-text label}
                           {:xpath ".."} ; found dropdown label, back up to parent
                           {:fn/has-class value-class :fn/has-text option}
                           {:xpath ".."} ; found option text, back up to parent
                           {:fn/has-class (str value-class "__remove")}])
        remove-button (btu/query selector)]
    (btu/wait-visible-el remove-button)
    (btu/click-el remove-button)))

(defn fill-category-fields [{:keys [title description display-order categories]}]
  (btu/fill-human :title-en title)
  (btu/fill-human :title-fi (str title " (FI)"))
  (btu/fill-human :title-sv (str title " (SV)"))
  (when description
    (btu/fill-human :description-en (str description " (EN)"))
    (btu/fill-human :description-fi (str description " (FI)"))
    (btu/fill-human :description-sv (str description " (SV)")))
  (when display-order
    (btu/fill-human :display-order (str display-order)))
  (when (seq categories)
    (doseq [cat categories]
      (select-option "Subcategories" cat))))

(defn accept-licenses []
  (btu/scroll-and-click :accept-licenses-button)
  (btu/wait-visible :has-accepted-licenses))

(defn send-application []
  (btu/scroll-and-click :submit)
  (btu/wait-visible :status-success)
  (btu/wait-has-class :apply-phase "completed"))

(defn get-application-id []
  (last (str/split (btu/get-url) #"/")))

(defn get-application-event-attachments []
  (->> (btu/query-all {:css ".page-application .event .attachment-link"})
       (mapv btu/get-element-text-el)))

(defn get-application-form-attachments []
  (->> (btu/query-all {:css ".page-application .fields .attachment-link"})
       (mapv btu/get-element-text-el)))

(defn get-application-attachments []
  (into (get-application-event-attachments)
        (get-application-form-attachments)))

(defn get-attachments [selector]
  (->> (btu/query-all [selector {:css ".attachment-link"}])
       (mapv btu/get-element-text-el)))

(defn get-validation-summary []
  (mapv btu/get-element-text-el (btu/query-all {:css "#flash-message-top-validation ul li"})))

(defn get-error-summary [& [location]]
  (let [error-element-id (case location
                           :top :flash-message-top
                           :flash-message-actions)]
    (some-> (btu/get-element-text error-element-id)
            not-blank
            str/split-lines)))

(defn get-validation-for-field [label]
  (let [el (first (btu/query-all [{:css ".fields"}
                                  {:tag :label :fn/has-text label}]))
        id (btu/get-element-attr-el el :for)]
    (btu/wait-visible {:id (str id "-error")})
    (btu/get-element-text {:id (str id "-error")})))

(defn fill-license-fields [{:keys [title external-links inline-text attachments attachment-load-text]}]
  (when title
    (btu/fill-human :localizations-en-title (str title " (EN)"))
    (btu/fill-human :localizations-fi-title (str title " (FI)"))
    (btu/fill-human :localizations-sv-title (str title " (SV)")))
  (when external-links
    (btu/scroll-and-click :licensetype-link)
    (btu/eventually-visible? :localizations-en-link)
    (some->> (:en external-links) (btu/fill-human :localizations-en-link))
    (some->> (:fi external-links) (btu/fill-human :localizations-fi-link))
    (some->> (:sv external-links) (btu/fill-human :localizations-sv-link)))
  (when inline-text
    (btu/scroll-and-click :licensetype-text)
    (btu/eventually-visible? :localizations-en-text)
    (btu/fill-human :localizations-en-text (str inline-text " (EN)"))
    (btu/fill-human :localizations-fi-text (str inline-text " (FI)"))
    (btu/fill-human :localizations-sv-text (str inline-text " (SV)")))
  (when attachments
    (btu/scroll-and-click :licensetype-attachment)
    (btu/eventually-visible? :upload-license-button-en)
    (btu/eventually-visible? :upload-license-button-fi)
    (btu/eventually-visible? :upload-license-button-sv)
    (btu/upload-file :upload-license-button-en-input "test-data/test.txt")
    (btu/wait-predicate #(= (set [(str attachment-load-text " test.txt")])
                            (set (get-attachments {:css ".page-create-license"})))
                        #(do {:attachments (set (get-attachments {:css ".page-create-license"}))}))
    (btu/upload-file :upload-license-button-fi-input "test-data/test-fi.txt")
    (btu/wait-predicate #(= (set [(str attachment-load-text " test.txt") (str attachment-load-text " test-fi.txt")])
                            (set (get-attachments {:css ".page-create-license"})))
                        #(do {:attachments (get-attachments {:css ".page-create-license"})}))
    (btu/upload-file :upload-license-button-sv-input "test-data/test-sv.txt")
    (btu/wait-predicate #(= (set [(str attachment-load-text " test.txt") (str attachment-load-text " test-fi.txt") (str attachment-load-text " test-sv.txt")])
                            (set (get-attachments {:css ".page-create-license"})))
                        #(do {:attachments (get-attachments {:css ".page-create-license"})}))))

;; TODO: return to DUO tests once features are complete
;; (defn get-duo-codes [s]
;;   (let [all-resources (-> (btu/query [{:class :application-resources}])
;;                           (btu/children {:fn/has-class :application-resource}))
;;         expected (->> all-resources
;;                       (filter #(seq (btu/children % {:class :resource-label :fn/has-text s})))
;;                       first)]
;;     (-> (btu/child expected {:class :resource-duo-codes})
;;         (btu/children {:tag :div :fn/has-class "pt-2"}))))

;; (defn get-duo-code [s s2]
;;   (let [has-code-value (re-pattern (str "(?s)^" s2 ".*"))]
;;     (->> (get-duo-codes s)
;;          (filter #(re-matches has-code-value (btu/value-of-el %)))
;;          first)))

;; (defn duo-code-fields [el]
;;   (->> (btu/children el {:fn/has-class :form-group})
;;        (map (fn [form]
;;               [(-> (btu/child form {:index 1})
;;                    btu/value-of-el)
;;                (-> (btu/child form {:index 2})
;;                    btu/value-of-el)]))))

;; applications page

(defn get-application-summary [application-id]
  (let [row (btu/query [{:css "table.my-applications"}
                        {:tag :tr :data-row application-id}])]
    {:id application-id
     :description (btu/get-element-text-el (btu/child row {:css ".description"}))
     :resource (btu/get-element-text-el (btu/child row {:css ".resource"}))
     :state (btu/get-element-text-el (btu/child row {:css ".state"}))}))

(defn- get-application-from-api [application-id & [userid]]
  (:body
   (http/get (str (btu/get-server-url) "/api/applications/" application-id)
             {:as :json
              :headers {"x-rems-api-key" "42"
                        "x-rems-user-id" (or userid "handler")}})))

(defn- restart-handler! []
  (mount/stop #'rems.handler/handler #'rems.main/http-server)
  (mount/start #'rems.handler/handler #'rems.main/http-server))

;;; tests

(deftest test-new-application
  (with-redefs [rems.config/env (assoc rems.config/env :multi-user-editing-poll-timeout-s 5)]
    (btu/with-postmortem
      (login-as "alice")

      (testing "create application"
        (go-to-catalogue)
        (add-to-cart "Default workflow")
        (add-to-cart "Default workflow with private form")
        ;; (add-to-cart "Default workflow with DUO codes")
        (btu/gather-axe-results "application-page-added-to-cart")
        (click-cart-apply-bundle)

        (btu/context-assoc! :application-id (get-application-id))

        (let [application (get-application-from-api (btu/context-getx :application-id) "alice")
              form-id (get-in application [:application/forms 0 :form/id])
              description-field-id (get-in application [:application/forms 0 :form/fields 1 :field/id])
              description-field-selector (keyword (str "form-" form-id "-field-" description-field-id))
              attachment-field (get-in application [:application/forms 0 :form/fields 7])
              attachment-field-id (str "form-" form-id "-field-" (:field/id attachment-field))
              attachment-field-upload-selector (keyword (str "upload-" attachment-field-id "-input"))
              conditional-field (get-in application [:application/forms 0 :form/fields 9])
              conditional-field-id (str "form-" form-id "-field-" (:field/id conditional-field))
              table-field (get-in application [:application/forms 0 :form/fields 11])
              table-field-id (str "form-" form-id "-field-" (:field/id table-field))
              table-add-row (keyword (str table-field-id "-add-row"))
              table-row0-col1 (keyword (str table-field-id "-row0-col1"))
              table-row0-col2 (keyword (str table-field-id "-row0-col2"))
              table-row1-col1 (keyword (str table-field-id "-row1-col1"))
              table-row1-col2 (keyword (str table-field-id "-row1-col2"))]
        ;; sanity checks:
          (is (= "attachment" (:field/type attachment-field)))
          (is (= "table" (:field/type table-field)))
          (is (:field/visibility conditional-field))
          (btu/screenshot "application-page")
          (-> (fill-form-field "Application title field" "Test name") (btu/context-assoc-element-text! :title-field))
          (-> (fill-form-field "Text area" "Test2") (btu/context-assoc-element-text! :text-area))
          (set-date-for-label "Date field" "2050-01-02")

          ;; TODO: return to DUO tests once features are complete
          ;; (testing "check resource DUO codes"
          ;;   (comment
          ;;     (-> (get-duo-code "Default workflow with DUO codes" "DS — disease specific research")
          ;;         (btu/child {:tag :button})
          ;;         btu/click-el))

          ;;   (let [res-label "Default workflow with DUO codes"]
          ;;     (is (btu/eventually-visible? [{:class :application-resources} {:class :resource-label :fn/has-text res-label}]))
          ;;     (is (= (->> (get-duo-codes res-label)
          ;;                 (map btu/value-of-el)
          ;;                 set)
          ;;            #{"DS — disease specific research"
          ;;              "RS — research specific restrictions"
          ;;              "COL — collaboration required"
          ;;              "GS — geographical restriction"
          ;;              "MOR — publication moratorium"
          ;;              "TS — time limit on use"
          ;;              "US — user specific restriction"
          ;;              "PS — project specific restriction"
          ;;              "IS — institution specific restriction"}))

          ;;     (testing "toggle DUO code open and verify fields"
          ;;       (let [duo-label "DS — disease specific research"
          ;;             duo (get-duo-code res-label duo-label)]
          ;;         (btu/click-el (btu/child duo {:tag :button}))
          ;;         (btu/eventually-visible? {:tag :div :fn/has-text "DUO:0000007"})
          ;;         (is (= (duo-code-fields duo)
          ;;                [["DUO code" "DUO:0000007"]
          ;;                 ["Description" "This data use permission indicates that use is allowed provided it is related to the specified disease."]

          ;;                 ["Disease (MONDO)" "MONDO:0000015"]]))))))

          (testing "upload three attachments, then remove one"
            (log/info "uploading test.txt")
            (btu/upload-file attachment-field-upload-selector "test-data/test.txt")
            (Thread/sleep 200)
            (btu/screenshot "attachment-1")
            (is (match? {:application/attachments [{:attachment/filename "test.txt"}]}
                        (get-application-from-api (btu/context-getx :application-id) "alice")))
            (btu/wait-predicate (fn has-one-file [] (= (->> ["test.txt"]
                                                            (mapv (fn [filename]
                                                                    (str/join "\n" (list "Download file" filename "Remove")))))
                                                       (get-application-attachments)))
                                #(do {:attachments (get-application-attachments)}))
            (log/info "uploading test-fi.txt")

            (btu/upload-file attachment-field-upload-selector "test-data/test-fi.txt")
            (Thread/sleep 200)
            (is (match? {:application/attachments (m/in-any-order [{:attachment/filename "test.txt"}
                                                                   {:attachment/filename "test-fi.txt"}])}
                        (get-application-from-api (btu/context-getx :application-id) "alice")))
            (btu/screenshot "attachment-2")
            (btu/wait-predicate (fn has-two-files [] (= (->> ["test.txt" "test-fi.txt"]
                                                             (mapv (fn [filename]
                                                                     (str/join "\n" (list "Download file" filename "Remove")))))
                                                        (get-application-attachments)))
                                #(do {:attachments (get-application-attachments)}))
            (log/info "uploading test-sv.txt")
            (btu/upload-file attachment-field-upload-selector "test-data/test-sv.txt")
            (Thread/sleep 200)
            (is (match? {:application/attachments (m/in-any-order [{:attachment/filename "test.txt"}
                                                                   {:attachment/filename "test-fi.txt"}
                                                                   {:attachment/filename "test-sv.txt"}])}
                        (get-application-from-api (btu/context-getx :application-id) "alice")))
            (btu/screenshot "attachment-3")
            (btu/wait-predicate (fn has-three-files [] (= (->> ["test.txt" "test-fi.txt" "test-sv.txt"]
                                                               (mapv (fn [filename]
                                                                       (str/join "\n" (list "Download file" filename "Remove")))))
                                                          (get-application-attachments)))
                                #(do {:attachments (get-application-attachments)}))
            (btu/scroll-and-click-el (last (btu/query-all [{:css (str "#container-" attachment-field-id)}
                                                           {:css ".attachments button.remove"}]))))

          (testing "uploading oversized attachment should display error"
            (btu/with-client-config {:attachment-max-size 900}
              (btu/upload-file attachment-field-upload-selector "resources/public/img/rems_logo_fi.png")
              (is (btu/eventually-visible? :status-failed))
              (is (= ["Upload an attachment: Failed"
                      "The attachment is too large."
                      "rems_logo_fi.png 10.34 KB"
                      "Allowed maximum size of an attachment: 0.9 KB."]
                     (get-error-summary)))))

          (testing "answers to conditional fields are retained"
            (is (not (btu/field-visible? "Conditional field"))
                "Conditional field is not visible before selecting option")
            (select-option "Option list" "First option")
            (btu/wait-predicate #(btu/field-visible? "Conditional field"))
            (-> (fill-form-field "Conditional field" "Conditional") (btu/context-assoc-element-text! :conditional-field))
            (select-option "Option list" "Second option")
            (btu/wait-predicate #(not (btu/field-visible? "Conditional field")))
            (Thread/sleep 1000) ; XXX: conditional field check sometimes fails due to rendering latency
            (when (btu/autosave-enabled?)
              (btu/wait-visible {:css ".alert-success" :fn/text "Application is saved."}))
            (select-option "Option list" "First option")
            (Thread/sleep 1000) ; XXX: conditional field check sometimes fails due to rendering latency
            (btu/wait-predicate #(btu/field-visible? "Conditional field"))
            (is (= (btu/context-getx :conditional-field)
                   (btu/value-of {:id conditional-field-id}))
                (str "with field" conditional-field-id)))

        ;; pick two options for the multi-select field:
          (btu/check-box "Option2")
          (btu/check-box "Option3")
        ;; fill in two rows for the table
          (btu/scroll-and-click table-add-row)
          (is (btu/eventually-visible? table-row0-col1))
          (btu/scroll-and-click table-add-row)
          (is (btu/eventually-visible? table-row1-col1))
          (doseq [id [(btu/fill-human table-row0-col1 "a")
                      (btu/fill-human table-row0-col2 "b")
                      (btu/fill-human table-row1-col1 "c")
                      (btu/fill-human table-row1-col2 "d")]]
            (btu/context-assoc-element-text! id))

        ;; leave "Text field with max length" empty
        ;; leave "Text are with max length" empty

          (-> (fill-form-field "Phone number" "+358450000100") (btu/context-assoc-element-text! :phone-number))
          (-> (fill-form-field "IP address" "142.250.74.110") (btu/context-assoc-element-text! :ip-address))

          (fill-form-field "Simple text field" "Private field answer before autosave")

          (btu/with-client-config {:enable-autosave false}
            (testing "save draft succesfully, but show validation warnings"
              (fill-form-field "Email field" "user")
              (btu/scroll-and-click :save)
              (is (btu/eventually-visible? :status-warning))
              (is (= ["Field \"Text field\" is required."
                      "Invalid email address."]
                     (get-validation-summary)))
              (is (= "Invalid email address."
                     (get-validation-for-field "Email field")))))

        ;; let's also try autosave
          (btu/with-client-config {:enable-autosave true}
            (clear-form-field "Simple text field")
            (btu/context-assoc-element-text! (fill-form-field "Simple text field" "Private field answer") :private-field)
            (btu/wait-visible {:css ".alert-success" :fn/text "Application is saved."})
            (is (btu/eventually-visible? :status-warning))
            (is (= ["Invalid email address."] ; only invalid values are warned about
                   (get-validation-summary))))

          (testing "try to submit without accepting licenses or filling in a mandatory field"
            (btu/scroll-and-click :submit)
            (is (btu/eventually-visible? {:id "status-failed" :fn/has-text "Send application"}))
            (is (= ["Terms of use not accepted."
                    "Field \"Text field\" is required."
                    "Invalid email address."]
                   (get-validation-summary)))
            (is (= "Field \"Text field\" is required."
                   (get-validation-for-field "Text field"))))

          (-> (fill-form-field "Email field" "@example.com") (btu/context-assoc-element-text! :email)) ; to complete email field value
          (-> (fill-form-field "Text field" "Test") (btu/context-assoc-element-text! :text-field))

          (accept-licenses)
          (btu/gather-axe-results "accepted-licenses")

          (testing "attachment download"
            (let [download-button (->> (btu/query-all {:css ".attachment-link .download"})
                                       (find-first (comp #{"Download file\ntest.txt"} btu/value-of-el)))]
              (btu/scroll-and-click-el download-button)
              (btu/wait-for-downloads "test.txt")
              (is (= (slurp "test-data/test.txt")
                     (slurp (first (btu/downloaded-files "test.txt")))))))

          (send-application)
          (btu/gather-axe-results "sent-application")

          (open-collapsible :header-collapsible) ; show application state details
          (is (btu/eventually-visible? :application-state))
          (is (= "Applied" (btu/get-element-text :application-state)))

          (testing "fetch application from API"
            (let [application (get-application-from-api (btu/context-getx :application-id))]
              (btu/context-assoc! :attachment-ids (mapv :attachment/id (:application/attachments application))
                                  :external-id (:application/external-id application))

              (testing "see application on applications page"
                (go-to-applications)

                (is (= {:id (btu/context-getx :application-id)
                        :resource "Default workflow, Default workflow with private form"
                        :state "Applied"
                        :description (btu/context-getx :title-field)}
                       (get-application-summary (btu/context-getx :application-id)))))

              (testing "attachments"
                (is (match? (m/in-any-order
                             [{:attachment/filename "test.txt"
                               :attachment/type "text/plain"
                               :attachment/user {:email "alice@example.com",
                                                 :name "Alice Applicant",
                                                 :nickname "In Wonderland",
                                                 :organizations [{:organization/id "default"}],
                                                 :researcher-status-by "so",
                                                 :userid "alice"}
                               :attachment/can-redact false}
                              {:attachment/filename "test-fi.txt"
                               :attachment/type "text/plain"
                               :attachment/user {:email "alice@example.com",
                                                 :name "Alice Applicant",
                                                 :nickname "In Wonderland",
                                                 :organizations [{:organization/id "default"}],
                                                 :researcher-status-by "so",
                                                 :userid "alice"}
                               :attachment/can-redact false}])
                            (:application/attachments application))))
              (testing "applicant information"
                (is (= "alice" (get-in application [:application/applicant :userid])))
                (is (= (set (map :license/id (:application/licenses application)))
                       (set (get-in application [:application/accepted-licenses :alice])))))
              (testing "form fields"
                (is (= (btu/context-getx :title-field) (:application/description application)))
                (is (match? (m/in-any-order
                             [{:form/title "Example form with all field types"
                               :form/fields [{:field/type "label"
                                              :field/title {:en "This form demonstrates all possible field types. This is a link https://www.example.org/label (This text itself is a label field.)"}
                                              :field/value str/blank?}
                                             {:field/type "description"
                                              :field/title {:en "Application title field"}
                                              :field/value (btu/context-getx :title-field)}
                                             {:field/type "text"
                                              :field/title {:en "Text field"}
                                              :field/value (btu/context-getx :text-field)}
                                             {:field/type "texta"
                                              :field/title {:en "Text area"}
                                              :field/value (btu/context-getx :text-area)}
                                             {:field/type "header"
                                              :field/title {:en "Header"}
                                              :field/value str/blank?}
                                             {:field/type "date"
                                              :field/title {:en "Date field"}
                                              :field/value "2050-01-02"}
                                             {:field/type "email"
                                              :field/title {:en "Email field"}
                                              :field/value (btu/context-getx :email)}
                                                        ;; accept whichever way the uploads got an id this time
                                             {:field/type "attachment"
                                              :field/title {:en "Attachment"}
                                              :field/value (m/via #(mapv Integer/parseInt (str/split % #","))
                                                                  (m/in-any-order (btu/context-getx :attachment-ids)))}
                                             {:field/type "option"
                                              :field/title {:en "Option list. Choose the first option to reveal a new field."}
                                              :field/value "Option1"}
                                             {:field/type "text"
                                              :field/title {:en "Conditional field. Shown only if first option is selected above."}
                                              :field/value (btu/context-getx :conditional-field)}
                                             {:field/type "multiselect"
                                              :field/title {:en "Multi-select list"}
                                              :field/value "Option2 Option3"}
                                             {:field/type "table"
                                              :field/title {:en "Table"}
                                              :field/value [[{:column "col1", :value (btu/context-getx table-row0-col1)}
                                                             {:column "col2" :value (btu/context-getx table-row0-col2)}]
                                                            [{:column "col1" :value (btu/context-getx table-row1-col1)}
                                                             {:column "col2" :value (btu/context-getx table-row1-col2)}]]}
                                             {:field/type "label"
                                              :field/title {:en "The following field types can have a max length."}
                                              :field/value str/blank?}
                                             {:field/type "text"
                                              :field/title {:en "Text field with max length"}
                                              :field/value str/blank?}
                                             {:field/type "texta"
                                              :field/title {:en "Text area with max length"}
                                              :field/value str/blank?}
                                             {:field/type "phone-number"
                                              :field/title {:en "Phone number"}
                                              :field/value (btu/context-getx :phone-number)}
                                             {:field/type "ip-address"
                                              :field/title {:en "IP address"}
                                              :field/value (btu/context-getx :ip-address)}]}
                              {:form/title "Simple form"
                               :form/fields [{:field/type "text"
                                              :field/title {:en "Simple text field"}
                                              :field/value (btu/context-getx :private-field)}]}])
                            (:application/forms application))))
              (testing "after navigating to the application view again"
                (btu/scroll-and-click [{:css "table.my-applications"}
                                       {:tag :tr :data-row (btu/context-getx :application-id)}
                                       {:css ".btn-primary"}])
                (wait-page-title (format "Application %s: Test name – REMS" (btu/context-getx :external-id)))
                (btu/wait-page-loaded)
                (btu/gather-axe-results "application-page-again")
                (testing "check a field answer"
                  (is (= (btu/context-getx :title-field)
                         (btu/get-element-text description-field-selector))
                      "is unchanged end-to-end"))))))))))

(deftest test-new-application-via-url
  (let [make-localized-title (fn [part] (test-helpers/make-localized (str "test-new-application-via-url " part (btu/get-seed))))
        wfid (test-helpers/create-workflow! {:title (str "test-new-application-via-url workflow " (btu/get-seed))
                                             :type :workflow/default})]
    (btu/context-assoc! :complementary-item-id (test-helpers/create-catalogue-item!
                                                {:title (make-localized-title "complementary")
                                                 :workflow-id wfid}))
    (btu/context-assoc! :top-level-item-id (test-helpers/create-catalogue-item!
                                            {:title (make-localized-title "top-level")
                                             :workflow-id wfid
                                             :children [{:catalogue-item/id (btu/context-getx :complementary-item-id)}]})
                        :disabled-item-id (test-helpers/create-catalogue-item!
                                           {:title (make-localized-title "disabled")
                                            :workflow-id wfid})
                        :unbundlable-item-id (test-helpers/create-catalogue-item!
                                              {:title (make-localized-title "unbundlable")})))
  (with-user "owner"
    (rems.service.catalogue/set-catalogue-item-enabled! {:id (btu/context-getx :disabled-item-id)
                                                         :enabled false}))
  (login-as "alice")

  (testing "happy path"
    (btu/go (str (btu/get-server-url) "application?items=" (btu/context-getx :top-level-item-id) "," (btu/context-getx :complementary-item-id)))
    (btu/wait-page-loaded)
    (is (wait-page-title (->> (get-application-from-api (get-application-id) "alice")
                              :application/external-id
                              (format "Application %s – REMS")))))

  (testing "without catalogue items"
    (btu/go (str (btu/get-server-url) "application?items="))
    (btu/wait-page-loaded)
    (is (wait-page-title "Catalogue – REMS")
        "Applicant is redirected to catalogue page")
    (btu/screenshot "without-catalogue-items")
    (is (= ["Application: Failed"]
           (get-error-summary :top))))

  (testing "with non-existent catalogue item id"
    (btu/go (str (btu/get-server-url) "application?items=-999"))
    (btu/wait-page-loaded)
    (is (wait-page-title "Catalogue – REMS")
        "Applicant is redirected to catalogue page")
    (btu/screenshot "invalid-catalogue-item")
    (is (= ["Invalid catalogue item: -999"]
           (get-error-summary :top))))

  (testing "with disabled catalogue item"
    (btu/go (str (btu/get-server-url) "application?items=" (btu/context-getx :disabled-item-id)))
    (btu/wait-page-loaded)
    (is (wait-page-title "Catalogue – REMS")
        "Applicant is redirected to catalogue page")
    (btu/screenshot "disabled-catalogue-items")
    (is (= [(str "Disabled catalogue item: " (btu/context-getx :disabled-item-id))]
           (get-error-summary :top))))

  (testing "with unbundlable catalogue items"
    (btu/go (str (btu/get-server-url) "application?items=" (btu/context-getx :top-level-item-id) "," (btu/context-getx :unbundlable-item-id)))
    (is (wait-page-title "Catalogue – REMS")
        "Applicant is redirected to catalogue page")
    (btu/screenshot "unbundlable-catalogue-items")
    (is (= [(str "Mismatching workflows in catalogue items: " (btu/context-getx :top-level-item-id) ", " (btu/context-getx :unbundlable-item-id))]
           (get-error-summary :top))))

  (testing "with missing top-level item"
    (btu/go (str (btu/get-server-url) "application?items=" (btu/context-getx :complementary-item-id)))
    (is (wait-page-title "Catalogue – REMS")
        "Applicant is redirected to catalogue page")
    (btu/screenshot "missing-top-level-item")
    (is (= [(str "Missing top-level item: " (btu/context-getx :top-level-item-id))]
           (get-error-summary :top)))))

(deftest test-applicant-member-invite-action
  (testing "submit test data with API"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :license-id (test-helpers/create-license! {:license/title {:en "License title EN"
                                                                                   :fi "License title EN"
                                                                                   :sv "License title EN"}
                                                                   :license/text {:en "License text EN"
                                                                                  :fi "License text FI"
                                                                                  :sv "License text SV"}}))
    (btu/context-assoc! :resource-id (test-helpers/create-resource! {:license-ids [(btu/context-getx :license-id)]}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)
                                                                            :resource-id (btu/context-getx :resource-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)]
                                                                    "test-applicant-member-invite-action"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id)))
  (btu/with-postmortem
    (login-as "alice")
    (go-to-application (btu/context-getx :application-id))
    (wait-page-title (format "Application %s: test-applicant-member-invite-action – REMS"
                             (btu/context-getx :external-id)))

    (testing "invite member"
      (is (not (btu/visible? [:actions-invite-member {:fn/has-text "Invite member"}])))
      (btu/scroll-and-click :invite-member-action-button)
      (is (btu/eventually-visible? [:actions-invite-member {:fn/has-text "Invite member"}]))
      (-> (btu/fill-human [:actions-invite-member :name-invite-member] "John Smith") (btu/context-assoc-element-text! :name-john))
      (-> (btu/fill-human [:actions-invite-member :email-invite-member] "john.smith@generic.name") (btu/context-assoc-element-text! :email-john))
      (btu/scroll-and-click :invite-member)
      (open-collapsible :applicants-info-collapsible)
      (btu/wait-invisible [:actions-invite-member {:fn/has-text "Invite member"}])
      (open-collapsible :invite0-info-collapsible)
      (open-collapsible :header-collapsible) ; show events
      (is (= {"Name" (btu/context-getx :name-john)
              "Email" (btu/context-getx :email-john)}
             (slurp-fields :invite0-info-collapsible)))
      (is (string? (-> (btu/context-getx :application-id)
                       rems.db.applications/get-application-internal
                       :application/invitation-tokens
                       keys
                       first)))
      (is (= {:event/actor "alice"
              :application/member {:name (btu/context-getx :name-john)
                                   :email (btu/context-getx :email-john)}}
             (-> (btu/context-getx :application-id)
                 rems.db.applications/get-application-internal
                 :application/invitation-tokens
                 vals
                 first)))
      (is (btu/visible? {:css "div.event-description" :fn/text "Alice Applicant invited John Smith to the application."})))

    (testing "uninvite member"
      (is (not (btu/visible? :actions-invite0-info-operations-remove)))
      (btu/scroll-and-click :invite0-info-operations-remove-action-button)
      (is (btu/eventually-visible? :actions-invite0-info-operations-remove))
      (btu/fill-human :comment-invite0-info-operations-remove-comment "sorry but no")
      (btu/scroll-and-click :invite0-info-operations-remove-submit)
      (is (btu/eventually-visible? [{:css ".alert-success" :fn/has-text "Remove member: Success"}]))
      (btu/wait-invisible :actions-invite0-info-operations-remove)
      (btu/wait-invisible :invite0-info-collapsible)

      (is (empty? (-> (btu/context-getx :application-id)
                      rems.db.applications/get-application-internal
                      :application/invitation-tokens)))
      (is (btu/visible? {:css "div.event-description" :fn/text "Alice Applicant removed John Smith from the application."}))
      (is (btu/visible? {:css "div.event-comment" :fn/text "sorry but no"})))

    (testing "invite another member"
      (is (not (btu/visible? [:actions-invite-member {:fn/has-text "Invite member"}])))
      (btu/scroll-and-click :invite-member-action-button)
      (is (btu/eventually-visible? [:actions-invite-member {:fn/has-text "Invite member"}]))
      (-> (btu/fill-human [:actions-invite-member :name-invite-member] "Jane Smith") (btu/context-assoc-element-text! :name-jane))
      (-> (btu/fill-human [:actions-invite-member :email-invite-member] "jane.smith@generic.name") (btu/context-assoc-element-text! :email-jane))
      (btu/scroll-and-click :invite-member)
      (is (btu/eventually-visible? {:fn/has-string "Invite member: Success"})))

    (testing "invite handler as member"
      (Thread/sleep 1000)
      (is (not (btu/visible? [:actions-invite-member {:fn/has-text "Invite member"}])))
      (btu/scroll-and-click :invite-member-action-button)
      (is (btu/eventually-visible? [:actions-invite-member {:fn/has-text "Invite member"}]))
      (-> (btu/fill-human [:actions-invite-member :name-invite-member] "Developer") (btu/context-assoc-element-text! :name-developer))
      (-> (btu/fill-human [:actions-invite-member :email-invite-member] "developer@example.com") (btu/context-assoc-element-text! :email-developer))
      (btu/scroll-and-click :invite-member)
      (is (btu/eventually-visible? {:fn/has-string "Invite member: Success"}))

      (testing "get invite token"
        (let [[token invitation] (-> (btu/context-getx :application-id)
                                     rems.db.applications/get-application-internal
                                     :application/invitation-tokens
                                     second)]
          (is (string? token))
          (is (= {:application/member {:name (btu/context-getx :name-developer)
                                       :email (btu/context-getx :email-developer)}
                  :event/actor "alice"}
                 invitation))
          (btu/context-assoc! :handler-token token)))

      (logout)

      (testing "accept invitation as handler"
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :handler-token)))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (btu/wait-page-loaded)
        (btu/scroll-and-click :show-special-users)
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "developer"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "developer"}])
        (btu/wait-page-loaded)

        (testing "can join application"
          (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-applicant-member-invite-action"})
              "gets to the application")
          (is (btu/eventually-visible? {:fn/has-string "Developer joined to the application."}))
          (is (= {:event/type :application.event/member-joined
                  :event/actor "developer"}
                 (-> (btu/context-getx :application-id)
                     rems.db.applications/get-application-internal
                     :application/events
                     last
                     (select-keys [:event/actor :event/type])))))))

    (logout)

    (testing "submit application"
      (login-as "alice")
      (go-to-application (btu/context-getx :application-id))
      (btu/scroll-and-click :submit)
      (is (btu/eventually-visible? {:fn/has-string "Send application: Success"})))

    (logout)

    (testing "get invite token"
      (let [[token invitation] (-> (btu/context-getx :application-id)
                                   rems.db.applications/get-application-internal
                                   :application/invitation-tokens
                                   first)]
        (is (string? token))
        (is (= {:application/member {:name (btu/context-getx :name-jane)
                                     :email (btu/context-getx :email-jane)}
                :event/actor "alice"}
               invitation))
        (btu/context-assoc! :token token)))

    (testing "accept invitation"
      (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :token)))
      (is (btu/eventually-visible? {:css ".login-btn"}))
      (btu/scroll-and-click {:css ".login-btn"})
      (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "frank"}]))
      (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "frank"}])
      (btu/wait-page-loaded)
      ;; NB: this differs a bit from `login-as` and we should keep them the same
      (btu/wait-visible :logout)
      (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-applicant-member-invite-action"}))
      (btu/screenshot "member-joined"))

    (testing "check member-joined event"
      (is (= {:event/type :application.event/member-joined
              :event/actor "frank"}
             (-> (btu/context-getx :application-id)
                 rems.db.applications/get-application-internal
                 :application/events
                 last
                 (select-keys [:event/actor :event/type])))))

    (testing "accept licenses"
      (btu/scroll-and-click :accept-licenses-button)
      (is (btu/eventually-visible? {:fn/has-string "Accept the terms of use: Success"}))
      (btu/screenshot "accepted-licenses"))

    (logout)

    (testing "member can use the link again"
      (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :token)))
      (is (btu/eventually-visible? {:css ".login-btn"}))
      (btu/scroll-and-click {:css ".login-btn"})
      (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "frank"}]))
      (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "frank"}])
      (btu/wait-page-loaded)
      ;; NB: this differs a bit from `login-as` and we should keep them the same
      (btu/wait-visible :logout)
      (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-applicant-member-invite-action"})
          "gets back to the application")
      (btu/screenshot "member-joined-again"))

    (logout)

    (testing "another user can't use the invitation"
      (btu/go (str (btu/get-server-url) "accept-invitation?token=" (btu/context-getx :token)))
      (is (btu/eventually-visible? {:css ".login-btn"}))
      (btu/scroll-and-click {:css ".login-btn"})
      (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "elsa"}]))
      (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "elsa"}])
      (btu/wait-page-loaded)
      ;; NB: this differs a bit from `login-as` and we should keep them the same
      (is (btu/eventually-visible? {:tag :h1 :fn/has-text "Catalogue"})
          "was redirected to catalogue")
      (is (btu/eventually-visible? {:fn/has-text "Joining the application failed."}))
      (btu/screenshot "someone-else-cannot-use-the-link"))

    (logout)

    (testing "handler can use invite link to view submitted application"
      (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :handler-token)))
      (is (btu/eventually-visible? {:css ".login-btn"}))
      (btu/scroll-and-click {:css ".login-btn"})
      (btu/wait-page-loaded)
      (btu/scroll-and-click :show-special-users)
      (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "developer"}]))
      (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "developer"}])
      (btu/wait-page-loaded)
      ;; NB: this differs a bit from `login-as` and we should keep them the same
      (btu/wait-visible :logout)
      (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-applicant-member-invite-action"})
          "gets to the application")
      (btu/screenshot "handler-can-use-link-after-submit"))))

(deftest test-applicant-member-remove-action
  (testing "submit test data with API"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :workflow-id (test-helpers/create-workflow! {:handlers ["handler"]}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)
                                                                            :workflow-id (btu/context-getx :workflow-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)]
                                                                    "test-applicant-member-remove-action"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id))
    (test-helpers/command! {:type :application.command/submit
                            :application-id (btu/context-getx :application-id)
                            :actor "alice"})
    (test-helpers/create-user! {:userid "ionna" :name "Ionna Insprucker" :email "ionna@ins.mail"})
    (test-helpers/create-user! {:userid "jade" :name "Jade Jenner" :email "jade80@mail.name"})
    (test-helpers/create-user! {:userid "kayla" :name "Kayla Kale" :email "kale@is.good"})
    (test-helpers/command! {:type :application.command/add-member
                            :application-id (btu/context-getx :application-id)
                            :member {:userid "ionna"}
                            :actor "handler"})
    (test-helpers/command! {:type :application.command/add-member
                            :application-id (btu/context-getx :application-id)
                            :member {:userid "jade"}
                            :actor "handler"})
    (test-helpers/command! {:type :application.command/add-member
                            :application-id (btu/context-getx :application-id)
                            :member {:userid "kayla"}
                            :actor "handler"}))
  (btu/with-postmortem
    (login-as "alice")
    (go-to-application (btu/context-getx :application-id))
    (wait-page-title (format "Application %s: test-applicant-member-remove-action – REMS"
                             (btu/context-getx :external-id)))

    (testing "remove second member jade"
      (is (not (btu/visible? :actions-member1-operations-remove)))
      (is (not (btu/visible? :member1-info-operations-remove-action-button)))
      (open-collapsible :applicants-info-collapsible)
      (btu/scroll-and-click :member1-info-operations-remove-action-button)
      (is (btu/eventually-visible? :actions-member1-info-operations-remove))
      (btu/fill-human :comment-member1-info-operations-remove-comment "not in research group anymore")
      (btu/scroll-and-click :member1-info-operations-remove-submit)
      (is (btu/eventually-visible? [{:fn/has-string "Remove member: Success"}]))
      (btu/wait-invisible :actions-member1-info-operations-remove)
      (btu/wait-invisible :member2-info) ; last element is removed from DOM, remaining updated
      (open-collapsible :header-collapsible) ; show events

      (is (= #{{:userid "ionna" :name "Ionna Insprucker" :email "ionna@ins.mail"}
               {:userid "kayla" :name "Kayla Kale" :email "kale@is.good"}}
             (-> (btu/context-getx :application-id)
                 rems.db.applications/get-application-internal
                 :application/members)))

      (Thread/sleep 500)
      ;; first event
      (is (btu/visible? [{:css ".event" :index 1} {:css ".event-description" :fn/text "Alice Applicant removed Jade Jenner from the application."}]))
      (is (btu/visible? [{:css ".event" :index 1} {:css ".event-comment" :fn/text "not in research group anymore"}])))))

(deftest test-handling
  (testing "submit test data with API"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}
                                                                           {:field/title {:en "private en" :fi "private fi" :sv "private sv"}
                                                                            :field/optional false
                                                                            :field/type :text
                                                                            :field/privacy :private}]}))
    (btu/context-assoc! :workflow-id (test-helpers/create-workflow! {}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:title {:en "First catalogue item"
                                                                                    :fi "First catalogue item"
                                                                                    :sv "First catalogue item"}
                                                                            :form-id (btu/context-getx :form-id)
                                                                            :workflow-id (btu/context-getx :workflow-id)}))
    (btu/context-assoc! :catalogue-id2 (test-helpers/create-catalogue-item! {:title {:en "Second catalogue item (disabled)"
                                                                                     :fi "Second catalogue item (disabled)"
                                                                                     :sv "Second catalogue item (disabled)"}
                                                                             :form-id (btu/context-getx :form-id)
                                                                             :workflow-id (btu/context-getx :workflow-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id) (btu/context-getx :catalogue-id2)]
                                                                    "test-handling"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id))
    (test-helpers/command! {:type :application.command/submit
                            :application-id (btu/context-getx :application-id)
                            :actor "alice"})

    (testing "disabling the 2nd item"
      (with-user "owner"
        (rems.service.catalogue/set-catalogue-item-enabled! {:id (btu/context-getx :catalogue-id2) :enabled false}))))

  (btu/with-postmortem
    (login-as "developer")
    (testing "handler should see todos on logging in"
      (is (btu/eventually-visible? :todo-applications)))
    (testing "handler should see description of application"
      (is (btu/eventually-visible? {:class :application-description :fn/text "test-handling"})))
    (let [app-button {:tag :a :href (str "/application/" (btu/context-getx :application-id))}]
      (testing "handler should see view button for application"
        (is (btu/eventually-visible? app-button)))
      (btu/scroll-and-click app-button))
    (testing "handler should see application after clicking on View"
      (wait-page-title (format "Application %s: test-handling – REMS" (btu/context-getx :external-id))))
    (testing "handler should see the applicant info"
      (open-collapsible :applicant-info-collapsible)
      (btu/screenshot "after-opening-applicant-info")
      (is (= {"Name" "Alice Applicant"
              "Accepted terms of use" true
              "Username" "alice"
              "Email (from identity provider)" "alice@example.com"
              "Organization" "Default"
              "Nickname" "In Wonderland"
              "Applicant researcher status" true}
             (slurp-fields :applicants-info-collapsible))))
    (testing "handler should see all form fields"
      (is (= {"description" "test-handling"
              "private en" "test-handling"}
             (slurp-fields {:css ".fields"}))))

    (testing "remove the disabled catalogue item"
      (is (btu/eventually-visible? {:css ".alert-warning"}) "sees disabled catalogue item warning")
      (btu/scroll-and-click :change-resources-action-button)
      (is (btu/eventually-visible? [:actions-change-resources {:tag :div :fn/has-text "Second catalogue item (disabled)"}]) "can see the disabled item")
      (btu/scroll-and-click [:actions-change-resources {:tag :div :fn/has-text "Second catalogue item (disabled)"} {:xpath ".."} {:css "svg"}])
      (is (btu/eventually-invisible? [:actions-change-resources {:tag :div :fn/has-text "Second catalogue item (disabled)"}]))
      (btu/scroll-and-click :change-resources)
      (is (btu/eventually-visible? {:css ".alert-success"}) "has removed disabled item"))

    (testing "open the approve form"
      (btu/scroll-and-click :approve-reject-action-button))
    (testing "add a comment and two attachments"
      (is (btu/eventually-visible? :comment-approve-reject))
      (-> (btu/fill-human :comment-approve-reject "this is a comment") (btu/context-assoc-element-text! :comment-approve-reject))
      (btu/upload-file :upload-approve-reject-input "test-data/test.txt")
      (is (btu/eventually-visible? [{:css ".attachment-link"}]))
      (btu/upload-file :upload-approve-reject-input "test-data/test-fi.txt")
      (btu/wait-predicate #(= (->> ["test.txt" "test-fi.txt"]
                                   (mapv (fn [filename]
                                           (str/join "\n" (list "Download file" filename "Remove")))))
                              (get-attachments :actions-approve-reject))
                          #(do {:attachments (get-attachments :actions-approve-reject)})))
    (testing "add and remove a third attachment"
      (btu/upload-file :upload-approve-reject-input "resources/public/img/rems_logo_en.png")
      (btu/wait-predicate #(= (->> ["test.txt" "test-fi.txt" "rems_logo_en.png"]
                                   (mapv (fn [filename]
                                           (str/join "\n" (list "Download file" filename "Remove")))))
                              (get-attachments :actions-approve-reject))
                          #(do {:attachments (get-attachments :actions-approve-reject)}))
      (let [buttons (btu/query-all [:actions-approve-reject {:css ".attachments button.remove"}])]
        (btu/click-el (last buttons)))
      (btu/wait-predicate #(= (->> ["test.txt" "test-fi.txt"]
                                   (mapv (fn [filename]
                                           (str/join "\n" (list "Download file" filename "Remove")))))
                              (get-attachments :actions-approve-reject))
                          #(do {:attachments (get-attachments :actions-approve-reject)})))
    (testing "approve"
      (btu/scroll-and-click :approve)
      (btu/wait-predicate #(= "Approved" (btu/get-element-text :application-state))))
    (testing "event visible in eventlog"
      (is (btu/visible? {:css "div.event-description b" :fn/text "Developer approved the application."})))
    (testing "attachments visible in eventlog"
      (is (= (->> ["test.txt" "test-fi.txt"]
                  (mapv (fn [filename]
                          (str/join "\n" (list "Download file" filename)))))
             (get-application-event-attachments))))

    (testing "event via api"
      ;; Note the absence of :entitlement/end, c.f. test-approve-with-end-date
      (is (= {:application/id (btu/context-getx :application-id)
              :event/type "application.event/approved"
              :application/comment (btu/context-getx :comment-approve-reject)
              :event/actor "developer"}
             (-> (get-application-from-api (btu/context-getx :application-id) "developer")
                 :application/events
                 last
                 (dissoc :event/id :event/time :event/attachments :event/actor-attributes :event/visibility)))))))

(defn- create-processed-application! [start n]
  (doseq [i (range start (+ start n))]
    (let [app-id (test-helpers/create-draft! "alice" [(btu/context-getx :catalogue-id)] (str "test-processed-applications-" (inc i)))]
      (test-helpers/command! {:type :application.command/submit
                              :application-id app-id
                              :actor "alice"})
      (test-helpers/command! {:type :application.command/approve
                              :application-id app-id
                              :comment "looks good"
                              :actor "developer"}))))

(deftest test-processed-applications-and-paging
  (btu/context-assoc! :form-id (test-helpers/create-form! {:actor "owner"
                                                           :organization {:organization/id "nbn"}
                                                           :form/internal-name "Paging test form"
                                                           :form/external-title {:en "Paging test form EN"
                                                                                 :fi "Paging test form FI"
                                                                                 :sv "Paging test form SV"}
                                                           :form/fields [{:field/type :description
                                                                          :field/optional false
                                                                          :field/title {:en "Application title field"
                                                                                        :fi "Hakemuksen otsikko -kenttä"
                                                                                        :sv "Ansökningens rubrikfält"}}]}))
  (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)}))

  (btu/with-postmortem
    (login-as "developer")

    (testing "with 100+ processed applications"
      ;; NB: other tests may process applications too
      ;; the created 100 applications will be the latest
      (create-processed-application! 0 100)
      (btu/context-assoc! :todos (rems.service.application/get-handled-applications "developer")) ; check against API
      (btu/reload)
      (btu/wait-visible {:fn/text (str "There are " (count (btu/context-getx :todos)) " processed applications.")})
      (btu/screenshot "processed-applications-closed")
      (open-collapsible :handled-applications-collapsible)
      (btu/wait-visible {:fn/text "Showing the first 50 rows only."})
      (btu/screenshot "processed-applications-opened")
      (btu/scroll-and-click [:handled-applications-collapsible {:fn/text "Show all rows"}])
      (btu/wait-invisible {:fn/text "Showing the first 50 rows only."})
      (btu/screenshot "processed-applications-show-all-rows"))

    (btu/with-client-config {:tables {:rems.actions/handled-applications {:page-size 10}}}
      ;; revisit (reload without reloading config)
      (click-navigation-menu "Catalogue")
      (click-navigation-menu "Actions")
      (open-collapsible :handled-applications-collapsible)
      (btu/screenshot "processed-applications-paged-opened-page-1")
      (testing "first page has newest rows"
        (is (= (for [i (range 100 90 -1)]
                 (str "test-processed-applications-" i))
               (mapv #(get % "description") (slurp-rows :handled-applications)))))

      (testing "5th page"
        (btu/scroll-and-click [:handled-applications-paging-pages {:fn/text "5"}])
        (btu/wait-visible {:fn/text "test-processed-applications-60"}) ; wait for at least one to appear before checking all

        (is (= (for [i (range 60 50 -1)]
                 (str "test-processed-applications-" i))
               (mapv #(get % "description") (slurp-rows :handled-applications))))
        (btu/screenshot "processed-applications-paged-opened-page-5"))

      (testing "visiting another page will reset current page to first"
        (click-navigation-menu "Catalogue")
        (click-navigation-menu "Actions")
        (open-collapsible :handled-applications-collapsible)
        (btu/screenshot "processed-applications-paged-revisit")
        (testing "first page still has newest rows"
          (is (= (for [i (range 100 90 -1)]
                   (str "test-processed-applications-" i))
                 (mapv #(get % "description") (slurp-rows :handled-applications))))))

      (testing "load all rows to visit 10th page"
        (btu/scroll-and-click [:handled-applications-collapsible {:fn/text "Show all rows"}])
        (btu/scroll-and-click [:handled-applications-paging-pages {:fn/text "10"}])
        (btu/wait-visible {:fn/text "test-processed-applications-10"}) ; wait for at least one to appear before checking all
        (is (= (for [i (range 10 0 -1)]
                 (str "test-processed-applications-" i))
               (mapv #(get % "description") (slurp-rows :handled-applications))))
        (btu/screenshot "processed-applications-paged-opened-page-10-visited-admin")))))

(deftest test-invite-decider
  (testing "create test data"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)]
                                                                    "test-invite-decider"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id))
    (test-helpers/submit-application {:application-id (btu/context-getx :application-id)
                                      :actor "alice"})
    (test-helpers/create-user! {:userid "new-decider" :name "New Decider" :email "new-decider@example.com"}))

  (btu/with-postmortem
    (testing "handler invites decider"
      (login-as "developer")
      (go-to-application (btu/context-getx :application-id))
      (wait-page-title (format "Application %s: test-invite-decider – REMS" (btu/context-getx :external-id)))

      (btu/scroll-and-click :request-decision-dropdown)
      (is (btu/eventually-visible? :invite-decider-action-button))
      (btu/scroll-and-click :invite-decider-action-button)

      (is (btu/eventually-visible? :name-invite-decider))
      (-> (btu/fill-human :name-invite-decider "anybody will do") (btu/context-assoc-element-text! :name-invite-decider))
      (-> (btu/fill-human :email-invite-decider "user@example.com") (btu/context-assoc-element-text! :email-invite-decider))
      (btu/scroll-and-click :invite-decider)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (btu/screenshot "decider-invited"))

    (logout)

    (testing "get invite token"
      (let [[token invitation] (-> (btu/context-getx :application-id)
                                   rems.db.applications/get-application-internal
                                   :application/invitation-tokens
                                   first)]
        (is (string? token))
        (is (= {:application/decider {:name (btu/context-getx :name-invite-decider)
                                      :email (btu/context-getx :email-invite-decider)}
                :event/actor "developer"}
               invitation))
        (btu/context-assoc! :token token)))

    (testing "accept invitation"
      (with-fake-login-users {"new-decider" {:sub "new-decider" :name "New Decider" :email "new-decider@example.com"}}
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :token)))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "new-decider"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "new-decider"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (btu/wait-visible :logout)
        (wait-page-title (format "Application %s: test-invite-decider – REMS" (btu/context-getx :external-id)))
        (btu/screenshot "decider-joined")))

    (testing "check decider-joined event"
      (is (= {:event/type :application.event/decider-joined
              :event/actor "new-decider"}
             (-> (btu/context-getx :application-id)
                 rems.db.applications/get-application-internal
                 :application/events
                 last
                 (select-keys [:event/actor :event/type])))))

    (testing "submit decision"
      (btu/scroll-and-click :decide-action-button)
      (is (btu/eventually-visible? :comment-decide))
      (btu/fill-human :comment-decide "ok")
      (btu/screenshot "about-to-decide")
      (btu/scroll-and-click :decide-approve)
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (btu/screenshot "decided"))

    (testing "check decision event"
      ;; checking has sometimes failed because
      ;; the comment was typoed so let's not compare it
      (is (= {:application/decision :approved
              :event/actor "new-decider"
              :event/type :application.event/decided}
             (-> (btu/context-getx :application-id)
                 rems.db.applications/get-application-internal
                 :application/events
                 last
                 (select-keys [:application/decision :event/actor :event/type])))))

    (logout)

    (testing "decider can use the link again"
      (with-fake-login-users {"new-decider" {:sub "new-decider" :name "New Decider" :email "new-decider@example.com"}}
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :token)))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "new-decider"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "new-decider"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (btu/wait-visible :logout)
        (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-invite-decider"})
            "gets back to the application")
        (btu/screenshot "decider-joined-again")))

    (logout)

    (testing "another user can't use the invitation"
      (with-fake-login-users {"someone-else-id" {:sub "someone-else-id" :name "Someone Else" :email "someone@else.com"}}
        (btu/go (str (btu/get-server-url) "accept-invitation?token=" (btu/context-getx :token)))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "someone-else-id"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "someone-else-id"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (is (btu/eventually-visible? {:tag :h1 :fn/has-text "Catalogue"})
            "was redirected to catalogue")
        (is (btu/eventually-visible? {:fn/has-text "Joining the application failed."}))
        (btu/screenshot "someone-else-cannot-use-the-link")))))

(deftest test-invite-handler
  (testing "create test data"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :workflow-title (str "test-invite-handler " (btu/get-seed)))
    (btu/context-assoc! :workflow-id (test-helpers/create-workflow! {:title (btu/context-getx :workflow-title) :handlers []}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)
                                                                            :workflow-id (btu/context-getx :workflow-id)}))
    (test-helpers/create-user! {:userid "invited-person-id" :name "Invited Person Name" :email "invited-person-id@example.com"})
    (with-user "owner"
      (btu/context-assoc! :invitation-id (getx (rems.service.invitation/create-invitation! {:userid "owner"
                                                                                            :name "Dorothy Vaughan"
                                                                                            :email "dorothy.vaughan@nasa.gov"
                                                                                            :workflow-id (btu/context-getx :workflow-id)}) :invitation/id))))
  (btu/with-postmortem
    (testing "get invitation token"
      (let [invitation (-> (btu/context-getx :invitation-id) rems.service.invitation/get-invitation-full)
            token (:invitation/token invitation)]
        (is (string? token))
        (btu/context-assoc! :token token)))

    (testing "accept invitation"
      (with-fake-login-users {"invited-person-id" {:sub "invited-person-id" :name "Invited Person Name" :email "invite-person-id@example.com"}
                              "someone-else-id" {:sub "someone-else-id" :name "Someone Else" :email "someone@else.com"}}
        (btu/go (str (btu/get-server-url) "accept-invitation?token=" (btu/context-getx :token)))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "invited-person-id"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "invited-person-id"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (is (btu/eventually-visible? {:tag :div :fn/has-text "Successfully joined workflow handling."}))
        (is (btu/eventually-visible? [:workflow-common-fields
                                      {:fn/has-text (btu/context-getx :workflow-title)}]))
        (is (= {"Organization" "The Default Organization"
                "Title" (btu/context-getx :workflow-title)
                "Type" "Master workflow"
                "Handlers" "Invited Person Name (invite-person-id@example.com)"
                "Active" true
                "Forms" "No forms"
                "Licenses" "No licenses"}
               (slurp-fields :workflow-common-fields)))
        (btu/screenshot "handler-joined-by-link")

        (logout)

        (testing "handler can use the link again"
          (btu/go (str (btu/get-server-url) "accept-invitation?token=" (btu/context-getx :token)))
          (is (btu/eventually-visible? {:css ".login-btn"}))
          (btu/scroll-and-click {:css ".login-btn"})
          (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "invited-person-id"}]))
          (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "invited-person-id"}])
          (btu/wait-page-loaded)
          ;; NB: this differs a bit from `login-as` and we should keep them the same
          (is (btu/eventually-visible? [:workflow-common-fields
                                        {:fn/has-text (btu/context-getx :workflow-title)}])
              "gets back to the workflow")
          (btu/screenshot "handler-joined-by-link-again"))

        (logout)

        (testing "another user can't use the invitation"
          (btu/go (str (btu/get-server-url) "accept-invitation?token=" (btu/context-getx :token)))
          (is (btu/eventually-visible? {:css ".login-btn"}))
          (btu/scroll-and-click {:css ".login-btn"})
          (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "someone-else-id"}]))
          (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "someone-else-id"}])
          (btu/wait-page-loaded)
          ;; NB: this differs a bit from `login-as` and we should keep them the same
          (is (btu/eventually-visible? {:tag :h1 :fn/has-text "Catalogue"})
              "was redirected to catalogue")
          (is (btu/eventually-visible? {:fn/has-text "Accepting the invitation failed"}))
          (btu/screenshot "someone-else-cannot-use-the-link"))))))

(deftest test-invite-reviewer
  (testing "create test data"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :private-form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "private" :fi "fi" :sv "sv"}
                                                                                    :field/optional true
                                                                                    :field/type :text
                                                                                    :field/privacy :private}]}))
    (btu/context-assoc! :workflow-id (test-helpers/create-workflow! {}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)
                                                                            :workflow-id (btu/context-getx :workflow-id)}))
    (btu/context-assoc! :catalogue-id-2 (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :private-form-id)
                                                                              :workflow-id (btu/context-getx :workflow-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)
                                                                     (btu/context-getx :catalogue-id-2)]
                                                                    "test-invite-reviewer"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id))
    (test-helpers/submit-application {:application-id (btu/context-getx :application-id)
                                      :actor "alice"}))
  (btu/with-postmortem
    (testing "handler adds existing reviewer"
      (login-as "developer")
      (go-to-application (btu/context-getx :application-id))
      (wait-page-title (format "Application %s: test-invite-reviewer – REMS" (btu/context-getx :external-id)))

      (btu/scroll-and-click :request-review-dropdown)
      (is (btu/eventually-visible? :request-review-action-button))
      (btu/scroll-and-click :request-review-action-button)
      (is (btu/eventually-visible? :actions-request-review))

      (Thread/sleep 500) ; wait for /reviewers api request

      (btu/scroll-and-click [:actions-request-review
                             {:css ".form-group > .dropdown-container"}])
      (is (btu/eventually-visible? {:css ".dropdown-select__menu"}))

      (btu/scroll-and-click [:actions-request-review
                             {:css ".form-group > .dropdown-container"}
                             {:css ".dropdown-select__menu"}
                             {:fn/has-text "Carl Reviewer"}])

      (btu/scroll-and-click :request-review-button)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (logout))

    (testing "reviewer should see applicant non-private form answers"
      (login-as "carl")
      (go-to-application (btu/context-getx :application-id))
      (wait-page-title (format "Application %s: test-invite-reviewer – REMS" (btu/context-getx :external-id)))
      (is (= (count (btu/query-all {:css ".fields"}))
             1))
      (is (= {"description" "test-invite-reviewer"}
             (slurp-fields {:css ".fields"}))))

    (logout)

    (testing "handler invites reviewer by email"
      (login-as "developer")
      (go-to-application (btu/context-getx :application-id))
      (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-invite-reviewer"}))

      (btu/scroll-and-click :request-review-dropdown)
      (is (btu/eventually-visible? :invite-reviewer-action-button))
      (btu/scroll-and-click :invite-reviewer-action-button)

      (is (btu/eventually-visible? :actions-invite-reviewer))
      (btu/fill :name-invite-reviewer "Frank Invited Reviewer")
      (btu/fill :email-invite-reviewer "frank@review.org")

      (btu/scroll-and-click :invite-reviewer)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (btu/screenshot "reviewer-invited-by-email"))

    (logout)

    (testing "accept invitation"
      (let [[token _] (-> (btu/context-getx :application-id)
                          rems.db.applications/get-application-internal
                          :application/invitation-tokens
                          first)]
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" token))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "frank"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "frank"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-invite-reviewer"})
            "gets to the application")
        (btu/screenshot "reviewer-joined-by-link")))

    (logout)

    (testing "reviewer can use the link again"
      (let [[token _] (-> (btu/context-getx :application-id)
                          rems.db.applications/get-application-internal
                          :application/invitation-tokens
                          first)]
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" token))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "frank"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "frank"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (is (btu/eventually-visible? {:tag :h1 :fn/has-text "test-invite-reviewer"})
            "gets back to the application")
        (btu/screenshot "reviewer-joined-by-link-again")))

    (logout)

    (testing "another user can't use the invitation"
      (let [[token _] (-> (btu/context-getx :application-id)
                          rems.db.applications/get-application-internal
                          :application/invitation-tokens
                          first)]
        (btu/go (str (btu/get-server-url) "application/accept-invitation/" token))
        (is (btu/eventually-visible? {:css ".login-btn"}))
        (btu/scroll-and-click {:css ".login-btn"})
        (is (btu/eventually-visible? [{:css ".users"} {:tag :a :fn/text "elsa"}]))
        (btu/scroll-and-click [{:css ".users"} {:tag :a :fn/text "elsa"}])
        (btu/wait-page-loaded)
        ;; NB: this differs a bit from `login-as` and we should keep them the same
        (is (btu/eventually-visible? {:tag :h1 :fn/has-text "Catalogue"})
            "was redirected to catalogue")
        (is (btu/eventually-visible? {:fn/has-text "Joining the application failed"}))
        (btu/screenshot "someone-else-cannot-use-the-link")))))

(deftest test-approve-with-end-date
  (testing "submit test data with API"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)]
                                                                    "test-approve-with-end-date"))
    (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                         (get-application-from-api "alice")
                                         :application/external-id))
    (test-helpers/command! {:type :application.command/submit
                            :application-id (btu/context-getx :application-id)
                            :actor "alice"}))
  (btu/with-postmortem
    (login-as "developer")
    (btu/go (str (btu/get-server-url) "application/" (btu/context-getx :application-id)))
    (wait-page-title (format "Application %s: test-approve-with-end-date – REMS" (btu/context-getx :external-id)))
    (testing "approve"
      (btu/scroll-and-click :approve-reject-action-button)
      (is (btu/eventually-visible? :comment-approve-reject))
      (btu/context-assoc-element-text!
       (btu/fill-human :comment-approve-reject "this is a comment"))
      (set-date :approve-end "2100-05-06")
      (btu/scroll-and-click :approve)
      (btu/wait-predicate #(= "Approved" (btu/get-element-text :application-state))))
    (testing "event visible in eventlog"
      (is (btu/visible? {:css "div.event-description b" :fn/text "Developer approved the application. Access rights end 2100-05-06"})))
    (testing "event via api"
      (is (= {:application/id (btu/context-getx :application-id)
              :event/type "application.event/approved"
              :application/comment (btu/context-getx :comment-approve-reject)
              :entitlement/end "2100-05-06T23:59:59.000Z"
              :event/actor "developer"}
             (-> (get-application-from-api (btu/context-getx :application-id) "developer")
                 :application/events
                 last
                 (dissoc :event/id :event/time :event/attachments :event/actor-attributes :event/visibility)))))))

(deftest test-guide-page
  (btu/with-postmortem
    (btu/go (str (btu/get-server-url) "guide"))
    (wait-page-title "Component Guide – REMS")
    ;; if there is a js exception, nothing renders, so let's check
    ;; that we have lots of examples in the dom:
    (is (< 140 (count (btu/query-all {:class :example}))))))

(deftest test-language-change
  (btu/with-postmortem
    (testing "default language is English"
      (btu/go (btu/get-server-url))
      ;; login page does not set header and document title the same, so we check only header element for now
      (is (btu/eventually-visible? {:tag :h1 :fn/text "Welcome to REMS"}))
      (login-as "alice")
      (wait-page-title "Catalogue – REMS")
      (btu/wait-page-loaded))

    (testing "changing language while logged out"
      (logout)
      (is (btu/eventually-visible? {:tag :h1 :fn/text "Welcome to REMS"}))
      (change-language :fi)
      (is (btu/eventually-visible? {:tag :h1 :fn/text "Tervetuloa REMSiin"})))

    (testing "changed language must persist after login"
      (login-as "alice")
      (wait-page-title "Aineistoluettelo – REMS")
      (btu/wait-page-loaded))

    (testing "wait for language change to show in the db"
      (btu/wait-predicate #(= :fi (:language (rems.db.user-settings/get-user-settings "alice")))))

    (testing "changed language must have been saved for user"
      (logout)
      (change-language :en)
      (is (btu/eventually-visible? {:tag :h1 :fn/text "Welcome to REMS"}))
      (btu/delete-cookies)
      (login-as "alice")
      (wait-page-title "Aineistoluettelo – REMS"))

    (testing "changing language while logged in"
      (change-language :en)
      (wait-page-title "Catalogue – REMS"))

    (rems.db.user-settings/delete-user-settings! "alice"))) ; clear language settings

(defn create-organization []
  (go-to-admin "Organizations")
  (testing "create"
    (btu/scroll-and-click :create-organization)
    (is (btu/eventually-visible? :id))
    (btu/fill-human :id (btu/context-getx :organization-id))
    (btu/fill-human :short-name-en "SNEN")
    (btu/fill-human :short-name-fi "SNFI")
    (btu/fill-human :short-name-sv "SNSV")
    (btu/fill-human :name-en (str (btu/context-getx :organization-name) " EN"))
    (btu/fill-human :name-fi (str (btu/context-getx :organization-name) " FI"))
    (btu/fill-human :name-sv (str (btu/context-getx :organization-name) " SV"))
    (select-option "Owners" "Organization owner 1")
    (btu/scroll-and-click :add-review-email)
    (btu/scroll-and-click :add-review-email)

    (is (btu/eventually-visible? :review-emails-1-name-en))
    (btu/fill-human :review-emails-1-name-en "Review mail EN") ; fill second
    (btu/fill-human :review-emails-1-name-fi "Review mail FI")
    (btu/fill-human :review-emails-1-name-sv "Review mail SV")
    (btu/fill-human :review-emails-1-email "review.email@example.com")
    (btu/scroll-and-click {:css ".remove"}) ; remove first
    (btu/scroll-and-click :save)
    (is (btu/eventually-visible? {:css ".alert-success"}))
    (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))))

(defn create-license []
  (testing "create license"
    (btu/with-postmortem
      (go-to-admin "Licenses")
      (btu/scroll-and-click :create-license)
      (wait-page-title "Create license – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" "nbn")
      (btu/scroll-and-click :licensetype-link)
      (btu/fill-human :localizations-en-title (str (btu/context-getx :license-name) " EN"))
      (btu/fill-human :localizations-en-link "https://www.csc.fi/home")
      (btu/fill-human :localizations-fi-title (str (btu/context-getx :license-name) " FI"))
      (btu/fill-human :localizations-fi-link "https://www.csc.fi/etusivu")
      (btu/fill-human :localizations-sv-title (str (btu/context-getx :license-name) " SV"))
      (btu/fill-human :localizations-sv-link "https://www.csc.fi/home")
      (btu/screenshot "about-to-create-license")
      (btu/scroll-and-click :save)
      (wait-page-title "License – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "created-license")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "NBN"
              "Title (EN)" (str (btu/context-getx :license-name) " EN")
              "Title (FI)" (str (btu/context-getx :license-name) " FI")
              "Title (SV)" (str (btu/context-getx :license-name) " SV")
              "Type" "link"
              "External link (EN)" "https://www.csc.fi/home \nOpens in a new window"
              "External link (FI)" "https://www.csc.fi/etusivu \nOpens in a new window"
              "External link (SV)" "https://www.csc.fi/home \nOpens in a new window"
              "Active" true}
             (slurp-fields :license)))
      (go-to-admin "Licenses")
      (wait-page-title "Licenses – REMS")
      (is (some #{{"organization" "NBN"
                   "title" (str (btu/context-getx :license-name) " EN")
                   "type" "link"
                   "active" true
                   "commands" "View\nModify"}}
                (slurp-rows :licenses)))
      (click-row-action [:licenses]
                        {:fn/text (str (btu/context-getx :license-name) " EN")}
                        (select-button-by-label "View"))
      (is (btu/eventually-visible? :license))
      (is (= {"Organization" "NBN"
              "Title (EN)" (str (btu/context-getx :license-name) " EN")
              "Title (FI)" (str (btu/context-getx :license-name) " FI")
              "Title (SV)" (str (btu/context-getx :license-name) " SV")
              "Type" "link"
              "External link (EN)" "https://www.csc.fi/home \nOpens in a new window"
              "External link (FI)" "https://www.csc.fi/etusivu \nOpens in a new window"
              "External link (SV)" "https://www.csc.fi/home \nOpens in a new window"
              "Active" true}
             (slurp-fields :license))))))

;; TODO: return to DUO tests once features are complete
;; (def duo-codes (->> (slurp "duo.edn")
;;                     clojure.edn/read-string
;;                     (group-by :id)))

;; (defn select-duo-code [code]
;;   (let [duo (first (get duo-codes code))
;;         shorthand (:shorthand duo)
;;         label (get-in duo [:label :en])]
;;     (select-option "DUO codes" (str shorthand " — " label))))

(defn create-resource []
  (testing "create resource"
    (btu/with-postmortem
      (go-to-admin "Resources")
      (btu/scroll-and-click :create-resource)
      (wait-page-title "Create resource – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" "nbn")
      (fill-form-field "Resource identifier" (btu/context-getx :resid))
      (select-option "License" (str (btu/context-getx :license-name) " EN"))
      ;; (select-duo-code "DUO:0000026")
      ;; (fill-form-field "Approved user(s)" "developers developers developers")
      (btu/screenshot "about-to-create-resource")
      (btu/scroll-and-click :save)
      (wait-page-title "Resource – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "created-resource")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "NBN"
              "Resource" (btu/context-getx :resid)
              "Active" true}
             (slurp-fields :resource)))
      (is (= (str "License \"" (btu/context-getx :license-name) " EN\"")
             (btu/get-element-text [:licenses {:class :license-title}])))
      (go-to-admin "Resources")
      (is (some #(= (btu/context-getx :resid) (get % "title"))
                (slurp-rows :resources))))))

(defn create-form []
  (testing "create form"
    (btu/with-postmortem
      (go-to-admin "Forms")
      (btu/scroll-and-click :create-form)
      (wait-page-title "Create form – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" "nbn")
      (fill-form-field "Name" (btu/context-getx :form-name))
      (fill-form-field "EN" (str (btu/context-getx :form-name) " EN"))
      (fill-form-field "FI" (str (btu/context-getx :form-name) " FI"))
      (fill-form-field "SV" (str (btu/context-getx :form-name) " SV"))
      ;; TODO: create fields
      (btu/screenshot "about-to-create-form")
      (btu/scroll-and-click :save)
      (wait-page-title "Form – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "created-form")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "NBN"
              "Name" (btu/context-getx :form-name)
              "Title (EN)" (str (btu/context-getx :form-name) " EN")
              "Title (FI)" (str (btu/context-getx :form-name) " FI")
              "Title (SV)" (str (btu/context-getx :form-name) " SV")
              "Active" true}
             (slurp-fields :form)))
      (go-to-admin "Forms")
      (is (some #(= (btu/context-getx :form-name) (get % "internal-name"))
                (slurp-rows :forms))))))

(defn create-workflow []
  (testing "create workflow"
    (btu/with-postmortem
      (go-to-admin "Workflows")
      (btu/scroll-and-click :create-workflow)
      (wait-page-title "Create workflow – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" "nbn")
      (fill-form-field "Title" (btu/context-getx :workflow-name))
      ;; Default workflow is already checked
      (select-option "Handlers" "handler")
      ;; No form
      (btu/screenshot "about-to-create-workflow")
      (btu/scroll-and-click :save)
      (wait-page-title "Workflow – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "created-workflow")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "NBN"
              "Title" (btu/context-getx :workflow-name)
              "Type" "Default workflow"
              "Handlers" "Hannah Handler (handler@example.com)"
              "Forms" "No forms"
              "Licenses" "No licenses"
              "Active" true}
             (slurp-fields :workflow-common-fields)))
      (go-to-admin "Workflows")
      (is (some #(= (btu/context-getx :workflow-name) (get % "title"))
                (slurp-rows :workflows))))))

(defn create-category []
  (go-to-categories)
  (testing "create new category"
    (btu/scroll-and-click :create-category)
    (is (btu/eventually-visible? :create-category))
    (fill-category-fields {:title (btu/context-getx :category-name)
                           :description "Description"
                           :display-order 1})
    (btu/scroll-and-click :save)

    (testing "after create"
      (is (btu/eventually-visible? :category))
      (is (= {"Title (EN)" (btu/context-getx :category-name)
              "Title (FI)" (str (btu/context-getx :category-name) " (FI)")
              "Title (SV)" (str (btu/context-getx :category-name) " (SV)")
              "Description (EN)" "Description (EN)"
              "Description (FI)" "Description (FI)"
              "Description (SV)" "Description (SV)"
              "Display order" "1"
              "Subcategories" ""}
             (slurp-fields :category))))))

(defn create-catalogue-item []
  (testing "create catalogue item"
    (btu/with-postmortem
      (go-to-admin "Catalogue items")
      (btu/scroll-and-click :create-catalogue-item)
      (wait-page-title "Create catalogue item – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" (btu/context-getx :organization-name))
      (fill-localized-form-field "Title" "EN" (btu/context-getx :catalogue-item-name))
      (fill-localized-form-field "Title" "FI" (str (btu/context-getx :catalogue-item-name) " FI"))
      (fill-localized-form-field "Title" "SV" (str (btu/context-getx :catalogue-item-name) " SV"))
      (select-option "Workflow" (btu/context-getx :workflow-name))
      (select-option "Resource" (btu/context-getx :resid))
      (when-let [form-name (btu/context-getx :form-name)]
        (select-option "Form" form-name))
      (select-option "Categories" (btu/context-getx :category-name))
      (btu/screenshot "about-to-create-catalogue-item")
      (btu/scroll-and-click :save)
      (wait-page-title "Catalogue item – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "created-catalogue-item")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" (str (btu/context-getx :organization-name) " EN")
              "Title (EN)" (btu/context-getx :catalogue-item-name)
              "Title (FI)" (str (btu/context-getx :catalogue-item-name) " FI")
              "Title (SV)" (str (btu/context-getx :catalogue-item-name) " SV")
              "More info (EN)" ""
              "More info (FI)" ""
              "More info (SV)" ""
              "Workflow" (btu/context-getx :workflow-name)
              "Resource" (btu/context-getx :resid)
              "Form" (or (btu/context-getx :form-name)
                         "")
              "Categories" (btu/context-getx :category-name)
              "Active" false
              "End" ""
              "Complementary items" ""
              "Top-level catalogue item" ""}
             (dissoc (slurp-fields :catalogue-item)
                     "Start")))
      (go-to-admin "Catalogue items")
      (is (some #(= {"workflow" (btu/context-getx :workflow-name)
                     "resource" (btu/context-getx :resid)
                     "form" (or (btu/context-getx :form-name)
                                "No form")
                     "name" (btu/context-getx :catalogue-item-name)}
                    (select-keys % ["resource" "workflow" "form" "name"]))
                (slurp-rows :catalogue))))))

(defn enable-catalogue-item [item-name]
  (go-to-admin "Catalogue items")
  (btu/wait-page-loaded)
  ;; incidentally test search while we're at it
  (btu/fill-human :catalogue-search item-name)
  (btu/wait-page-loaded)
  (btu/screenshot "about-to-enable-catalogue-item")
  (btu/scroll-and-click {:css ".modify-dropdown"})
  (btu/scroll-and-click {:tag :a :fn/text "Enable"})
  (btu/wait-page-loaded)
  (btu/screenshot "enabled-catalogue-item")
  (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success")))

(deftest test-create-catalogue-item
  (test-helpers/create-user! {:userid "organization-owner1"
                              :name "Organization Owner 1"
                              :email "organization-owner1@example.com"
                              :organizations [{:organization/id "Default"}]})
  (btu/with-postmortem
    (testing "create objects"
      (login-as "owner")
      (btu/context-assoc! :license-name (str "Browser Test License " (btu/get-seed))
                          :resid (str "browser.testing.resource/" (btu/get-seed))
                          :form-name (str "Browser Test Form " (btu/get-seed))
                          :workflow-name (str "Browser Test Workflow " (btu/get-seed))
                          :catalogue-item-name (str "Browser Test Catalogue Item " (btu/get-seed))
                          :category-name (str "test-create-catalogue-item category " (btu/get-seed))
                          :organization-id (str "test-create-catalogue-item org id " (btu/get-seed))
                          :organization-name (str "test-create-catalogue-item org name " (btu/get-seed)))
      (create-organization)
      (create-license)
      (create-resource)
      (create-form)
      (create-workflow)
      (create-category)
      (create-catalogue-item))
    (testing "check that catalogue item is not visible before enabling"
      ;; technically we could check this from
      ;; the catalogue page but we'd need to search
      (let [public-catalogue-items-by-name (with-user "owner"
                                             (->> (rems.service.catalogue/get-catalogue-table {:enabled true})
                                                  (group-by (comp :title :en :localizations))))]
        (is (= nil (public-catalogue-items-by-name (btu/context-getx :catalogue-item-name))))))
    (testing "enable catalogue item"
      (enable-catalogue-item (btu/context-getx :catalogue-item-name)))
    (testing "check that catalogue item is visible for applicants"
      (logout)
      (login-as "alice")
      (go-to-catalogue)
      (is (btu/visible? {:fn/text (btu/context-getx :catalogue-item-name)})))
    (testing "catalogue item with no form"
      (logout)
      (login-as "owner")
      (btu/context-assoc! :form-name nil
                          :catalogue-item-name (str "Browser Test No Form " (btu/get-seed)))
      (create-catalogue-item))))

(deftest test-edit-catalogue-item
  (btu/with-postmortem
    (btu/context-assoc! :organization-id (str "organization " (btu/get-seed)))
    (btu/context-assoc! :organization-name (str "Organization " (btu/get-seed)))
    (btu/context-assoc! :organization (test-helpers/create-organization! {:organization/id (btu/context-getx :organization-id)
                                                                          :organization/short-name {:en "ORGen" :fi "ORGfi" :sv "ORGsv"}
                                                                          :organization/name {:en (str (btu/context-getx :organization-name) " en")
                                                                                              :fi (str (btu/context-getx :organization-name) " fi")
                                                                                              :sv (str (btu/context-getx :organization-name) " sv")}}))
    (btu/context-assoc! :workflow (test-helpers/create-workflow! {:title "test-edit-catalogue-item workflow"
                                                                  :type :workflow/default
                                                                  :organization {:organization/id (btu/context-getx :organization-id)}
                                                                  :handlers ["handler"]}))
    (btu/context-assoc! :resource (test-helpers/create-resource! {:resource-ext-id "test-edit-catalogue-item resource"
                                                                  :organization {:organization/id (btu/context-getx :organization-id)}}))
    (btu/context-assoc! :form (test-helpers/create-form! {:form/internal-name "test-edit-catalogue-item form"
                                                          :form/external-title {:en "Test Edit Catalogue Item Form EN"
                                                                                :fi "Test Edit Catalogue Item Form FI"
                                                                                :sv "Test Edit Catalogue Item Form SV"}
                                                          :form/fields []
                                                          :form/organization {:organization/id (btu/context-getx :organization-id)}}))
    (btu/context-assoc! :catalogue-item (test-helpers/create-catalogue-item! {:title {:en "test-edit-catalogue-item EN"
                                                                                      :fi "test-edit-catalogue-item FI"
                                                                                      :sv "test-edit-catalogue-item SV"}
                                                                              :resource-id (btu/context-getx :resource)
                                                                              :form-id (btu/context-getx :form)
                                                                              :workflow-id (btu/context-getx :workflow)
                                                                              :organization {:organization/id (btu/context-getx :organization-id)}}))
    (login-as "owner")
    (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :catalogue-item)))
    (btu/wait-page-loaded)
    (is (btu/eventually-visible? {:id :title-en :fn/has-text "test-edit-catalogue-item EN"}))
    (btu/screenshot "test-edit-catalogue-item-1")
    (is (= {"Organization" (str (btu/context-getx :organization-name) " en")
            "Title (EN)" "test-edit-catalogue-item EN"
            "Title (FI)" "test-edit-catalogue-item FI"
            "Title (SV)" "test-edit-catalogue-item SV"
            "More info URL (optional) (EN)" ""
            "More info URL (optional) (FI)" ""
            "More info URL (optional) (SV)" ""
            "Form (optional)" "test-edit-catalogue-item form"
            "Categories" "No categories"
            "Workflow" "test-edit-catalogue-item workflow"
            "Resource" "test-edit-catalogue-item resource"
            "Complementary items" "No complementary items"}
           (slurp-fields :catalogue-item-editor)))
    (btu/fill-human :infourl-en "http://google.com")
    (btu/screenshot "test-edit-catalogue-item-2")
    (btu/scroll-and-click :save)
    (wait-page-title "Catalogue item – REMS")
    (btu/wait-page-loaded)
    (is (= {"Organization" (str (btu/context-getx :organization-name) " en")
            "Title (EN)" "test-edit-catalogue-item EN"
            "Title (FI)" "test-edit-catalogue-item FI"
            "Title (SV)" "test-edit-catalogue-item SV"
            "More info (EN)" "http://google.com \nOpens in a new window"
            "More info (FI)" ""
            "More info (SV)" ""
            "Form" "test-edit-catalogue-item form"
            "Categories" ""
            "Workflow" "test-edit-catalogue-item workflow"
            "Resource" "test-edit-catalogue-item resource"
            "End" ""
            "Active" true
            "Complementary items" ""
            "Top-level catalogue item" ""}
           (dissoc (slurp-fields :catalogue-item) "Start")))
    (testing "after disabling the components"
      (with-user "owner"
        (rems.service.organizations/set-organization-enabled! {:enabled false :organization/id (btu/context-getx :organization-id)})
        (rems.service.form/set-form-enabled! {:id (btu/context-getx :form) :enabled false})
        (rems.service.resource/set-resource-enabled! {:id (btu/context-getx :resource) :enabled false})
        (rems.service.workflow/set-workflow-enabled! {:id (btu/context-getx :workflow) :enabled false}))
      (testing "editing"
        (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :catalogue-item)))
        (btu/wait-page-loaded)
        (is (btu/eventually-visible? {:id :title-en :fn/has-text "test-edit-catalogue-item EN"}))
        (is (= {"Organization" "Select..." ; unable to select a disabled org again
                "Title (EN)" "test-edit-catalogue-item EN"
                "Title (FI)" "test-edit-catalogue-item FI"
                "Title (SV)" "test-edit-catalogue-item SV"
                "More info URL (optional) (EN)" "http://google.com"
                "More info URL (optional) (FI)" ""
                "More info URL (optional) (SV)" ""
                "Form (optional)" "test-edit-catalogue-item form"
                "Categories" "No categories"
                "Workflow" "test-edit-catalogue-item workflow"
                "Resource" "test-edit-catalogue-item resource"
                "Complementary items" "No complementary items"}
               (dissoc (slurp-fields :create-catalogue-item) "Start"))))
      (testing "viewing"
        (btu/scroll-and-click :cancel)
        (btu/wait-page-loaded)
        (is (btu/eventually-visible? {:id :title :fn/has-text "test-edit-catalogue-item EN"}))
        (is (= {"Organization" (str (btu/context-getx :organization-name) " en")
                "Title (EN)" "test-edit-catalogue-item EN"
                "Title (FI)" "test-edit-catalogue-item FI"
                "Title (SV)" "test-edit-catalogue-item SV"
                "More info (EN)" "http://google.com \nOpens in a new window"
                "More info (FI)" ""
                "More info (SV)" ""
                "Form" "test-edit-catalogue-item form"
                "Categories" ""
                "Workflow" "test-edit-catalogue-item workflow"
                "Resource" "test-edit-catalogue-item resource"
                "End" ""
                "Active" true
                "Complementary items" "",
                "Top-level catalogue item" ""}

               (dissoc (slurp-fields :catalogue-item) "Start")))))))


(deftest test-catalogue-item-hierarchy
  (btu/with-postmortem
    (btu/context-assoc! :organization-id (str "organization " (btu/get-seed))
                        :organization-name (str "Organization " (btu/get-seed)))
    (btu/context-assoc! :organization (test-helpers/create-organization!
                                       {:organization/id (btu/context-getx :organization-id)
                                        :organization/short-name (->> (str/split (btu/get-seed) #" ")
                                                                      (transduce (comp (map first) (map str) (interpose "-")) str "ORG ")
                                                                      test-helpers/make-localized)
                                        :organization/name (test-helpers/make-localized (btu/context-getx :organization-name))}))
    (btu/context-assoc! :workflow-name (str "test-catalogue-item-hierarchy workflow " (btu/context-getx :organization-name)))
    (btu/context-assoc! :workflow (test-helpers/create-workflow!
                                   {:title (btu/context-getx :workflow-name)
                                    :type :workflow/default
                                    :organization {:organization/id (btu/context-getx :organization-id)}
                                    :handlers ["handler"]}))
    (btu/context-assoc! :resource-1 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-1")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-2 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-2")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-3 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-3")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-4 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-4")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-5 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-5")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-6 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-6")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :resource-7 (test-helpers/create-resource!
                                     {:resource-ext-id (str "test-catalogue-item-hierarchy" (btu/get-seed) " resource-7")
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :form (test-helpers/create-form!
                               {:form/internal-name "test-catalogue-item-hierarchy form"
                                :form/external-title (test-helpers/make-localized "Test Edit Catalogue Item Children Form EN")
                                :form/fields []
                                :form/organization {:organization/id (btu/context-getx :organization-id)}}))
    (btu/context-assoc! :parent-1-name (str "test-catalogue-item-hierarchy parent created with form " (btu/get-seed))
                        :parent-2-name (str "test-catalogue-item-hierarchy-parent 2 " (btu/get-seed))
                        :parent-3-name (str "test-catalogue-item-hierarchy-parent 3 " (btu/get-seed))
                        :child-1-name (str "test-catalogue-item-hierarchy-child-1 " (btu/get-seed))
                        :child-2-name (str "test-catalogue-item-hierarchy-child-2 " (btu/get-seed))
                        :child-3-name (str "test-catalogue-item-hierarchy-child-3 " (btu/get-seed))
                        :child-4-name (str "test-catalogue-item-hierarchy-child-4 " (btu/get-seed))
                        :child-5-name (str "test-catalogue-item-hierarchy-child-5 " (btu/get-seed)))
    (btu/context-assoc! :parent-1-title-en (:en (test-helpers/make-localized (btu/context-getx :parent-1-name)))
                        :parent-2-title-en (:en (test-helpers/make-localized (btu/context-getx :parent-2-name)))
                        :parent-3-title-en (:en (test-helpers/make-localized (btu/context-getx :parent-3-name)))
                        :child-1-title-en (:en (test-helpers/make-localized (btu/context-getx :child-1-name)))
                        :child-2-title-en (:en (test-helpers/make-localized (btu/context-getx :child-2-name)))
                        :child-3-title-en (:en (test-helpers/make-localized (btu/context-getx :child-3-name)))
                        :child-4-title-en (:en (test-helpers/make-localized (btu/context-getx :child-4-name))))
    (btu/context-assoc! :child-1-id (test-helpers/create-catalogue-item!
                                     {:title (test-helpers/make-localized (btu/context-getx :child-1-name))
                                      :resource-id (btu/context-getx :resource-2)
                                      :form-id (btu/context-getx :form)
                                      :workflow-id (btu/context-getx :workflow)
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :parent-2-id (test-helpers/create-catalogue-item!
                                      {:title (test-helpers/make-localized (btu/context-getx :parent-2-name))
                                       :resource-id (btu/context-getx :resource-3)
                                       :form-id (btu/context-getx :form)
                                       :workflow-id (btu/context-getx :workflow)
                                       :organization {:organization/id (btu/context-getx :organization-id)}})
                        :parent-3-id (test-helpers/create-catalogue-item!
                                      {:title (test-helpers/make-localized (btu/context-getx :parent-3-name))
                                       :resource-id (btu/context-getx :resource-4)
                                       :form-id (btu/context-getx :form)
                                       :workflow-id (btu/context-getx :workflow)
                                       :organization {:organization/id (btu/context-getx :organization-id)}})
                        :child-2-id (test-helpers/create-catalogue-item!
                                     {:title (test-helpers/make-localized (btu/context-getx :child-2-name))
                                      :resource-id (btu/context-getx :resource-5)
                                      :form-id (btu/context-getx :form)
                                      :workflow-id (btu/context-getx :workflow)
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :child-3-id (test-helpers/create-catalogue-item!
                                     {:title (test-helpers/make-localized (btu/context-getx :child-3-name))
                                      :resource-id (btu/context-getx :resource-6)
                                      :form-id (btu/context-getx :form)
                                      :workflow-id (btu/context-getx :workflow)
                                      :organization {:organization/id (btu/context-getx :organization-id)}})
                        :child-5-id (test-helpers/create-catalogue-item!
                                     {:title (test-helpers/make-localized (btu/context-getx :child-5-name))
                                      :resource-id (btu/context-getx :resource-7)
                                      :form-id (btu/context-getx :form)
                                      :workflow-id (btu/context-getx :workflow)
                                      :organization {:organization/id (btu/context-getx :organization-id)}}))
    (test-helpers/edit-catalogue-item! {:id (btu/context-getx :parent-3-id)
                                        :children [{:catalogue-item/id (btu/context-getx :child-5-id)}]})
    (login-as "owner")

    (testing "create catalogue item with child"
      (go-to-admin "Catalogue items")
      (btu/scroll-and-click :create-catalogue-item)
      (wait-page-title "Create catalogue item – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" (btu/context-getx :organization-name))
      (fill-localized-form-field "Title" "EN" (str (btu/context-getx :parent-1-name) " EN"))
      (fill-localized-form-field "Title" "FI" (str (btu/context-getx :parent-1-name) " FI"))
      (fill-localized-form-field "Title" "SV" (str (btu/context-getx :parent-1-name) " SV"))
      (select-option "Workflow" (btu/context-getx :workflow-name))
      (select-option "Resource" (btu/context-getx :resource-1))
      (select-option "Form" (btu/context-getx :form))
      (select-option "Complementary items" (btu/context-getx :child-1-name))
      (btu/screenshot "about-to-create-catalogue-item")
      (btu/scroll-and-click :save)
      (wait-page-title "Catalogue item – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "after-create-catalogue-item")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= (str (btu/context-getx :child-1-id))
             (get (slurp-fields :catalogue-item) "Complementary items")))
      (enable-catalogue-item (btu/context-getx :parent-1-name)))

    (testing "add child item"
      (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :parent-2-id)))
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? {:id :catalogue-item-children-dropdown}))
      (btu/scroll-query {:id :catalogue-item-children-dropdown})
      (btu/screenshot "before-adding-child")
      (is (= "No complementary items"
             (get (slurp-fields :catalogue-item-editor) "Complementary items")))
      (select-option "Complementary items" (btu/context-getx :child-2-name))
      (btu/screenshot "after-adding-child")
      (btu/scroll-and-click :save)
      (wait-page-title "Catalogue item – REMS")
      (is (btu/eventually-visible? {:css ".alert-success"}))

      (testing "catalogue item page displays child info"
        (btu/wait-page-loaded)
        (is (= (str (btu/context-getx :child-2-id))
               (get (slurp-fields :catalogue-item) "Complementary items")))))

    (testing "add second child item"
      (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :parent-2-id)))
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? {:id :catalogue-item-children-dropdown}))
      (btu/scroll-query {:id :catalogue-item-children-dropdown})
      (btu/screenshot "before-adding-second-child")
      (is (= (str (btu/context-getx :child-2-name) " EN")
             (get (slurp-fields :catalogue-item-editor) "Complementary items")))
      (select-option "Complementary items" (btu/context-getx :child-3-name))
      (is (match? (m/in-any-order  [(btu/context-getx :child-2-title-en)
                                    (btu/context-getx :child-3-title-en)])
                  (-> (slurp-fields :catalogue-item-editor)
                      (get "Complementary items")
                      (str/split #"\n"))))
      (btu/screenshot "after-adding-second-child")
      (btu/scroll-and-click :save)
      (wait-page-title "Catalogue item – REMS")
      (is (btu/eventually-visible? {:css ".alert-success"}))

      (testing "catalogue item page displays child info"
        (btu/wait-page-loaded)
        (is (match? (m/in-any-order [(str (btu/context-getx :child-2-id))
                                     (str (btu/context-getx :child-3-id))])
                    (-> (slurp-fields :catalogue-item)
                        (get "Complementary items")
                        (str/split #", "))))))

    (testing "when editing child item"
      (doseq [child [(btu/context-getx :child-2-id) (btu/context-getx :child-3-id)]]
        (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" child))
        (is (btu/eventually-invisible? {:id :catalogue-item-children-dropdown})
            "cannot add children, already has a parent")
        (is (btu/eventually-visible? {:id :catalogue-item-parent-id})
            "can view parent")
        (btu/scroll-query {:id :catalogue-item-parent-id})
        (btu/screenshot "child-item-sees-parent")
        (is (= (str (btu/context-getx :parent-2-id))
               (get (slurp-fields :catalogue-item-editor) "Top-level catalogue item"))
            (str "with child id " child))))

    (testing "remove child item 2"
      (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :parent-2-id)))
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? {:id :catalogue-item-children-dropdown}))
      (btu/scroll-query {:id :catalogue-item-children-dropdown})
      (btu/screenshot "before-removing-child-item")
      (remove-option "Complementary items" (btu/context-getx :child-2-name))
      (is (= (btu/context-getx :child-3-title-en)
             (get (slurp-fields :catalogue-item-editor) "Complementary items")))
      (btu/screenshot "after-removing-child-item")
      (btu/scroll-and-click :save)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (testing "child 2 is removed and child 3 visible"
        (is (= (str (btu/context-getx :child-3-id))
               (get (slurp-fields :catalogue-item) "Complementary items")))))

    (testing "as an applicant"
      (logout)
      (login-as "alice")
      (go-to-catalogue)
      (testing "can see the items"
        (let [item-titles [(btu/context-getx :parent-1-title-en)
                           (btu/context-getx :child-1-title-en)
                           (btu/context-getx :parent-2-title-en)
                           (btu/context-getx :child-2-title-en)
                           (btu/context-getx :child-3-title-en)]]
          (is (match? (m/in-any-order item-titles)
                      (into []
                            (keep (comp (set item-titles) #(get % "name")))
                            (slurp-rows :catalogue))))))

      (testing "with empty cart"
        (btu/screenshot "empty-cart")
        (is (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-1-title-en))))
        (is (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-1-title-en) :catalogue-tree)))
        (is (not (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-2-title-en))))
            "should not be disabled with an item not belonging to hierarchy")
        (is (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-3-title-en))))
        (is (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-3-title-en) :catalogue-tree))))

      (testing "with parent in cart"
        (add-to-cart (btu/context-getx :parent-1-title-en))
        (btu/screenshot "parent-in-cart")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en))))
            "can remove parent")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en) :catalogue-tree)))
            "can remove parent")
        (is (not (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-1-title-en))))
            "can add child")
        (is (not (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-1-title-en) :catalogue-tree)))
            "can add child"))

      (testing "with child in cart"
        (add-to-cart (btu/context-getx :child-1-title-en))
        (btu/screenshot "child-in-cart")
        (is (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en)))
            "cannot remove parent")
        (is (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en) :cart))
            "cannot remove parent")
        (is (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en) :catalogue-tree))
            "cannot remove parent")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :child-1-title-en))))
            "can remove child")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :child-1-title-en) :cart)))
            "can remove child")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :child-1-title-en) :catalogue-tree)))
            "can remove child"))

      (testing "with child removed from cart"
        (remove-from-cart (btu/context-getx :child-1-title-en))
        (btu/screenshot "child-removed-from-cart")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en))))
            "can remove parent again")
        (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-1-title-en) :catalogue-tree)))
            "can remove parent again")
        (remove-from-cart (btu/context-getx :parent-1-title-en)))

      (testing "new application"
        (add-to-cart (btu/context-getx :parent-2-title-en))
        (add-to-cart (btu/context-getx :child-3-title-en))
        (btu/screenshot "about-to-apply")
        (click-cart-apply-bundle)
        (btu/context-assoc! :application-id (Integer/parseInt (get-application-id)))
        (wait-page-title (->> (get-application-from-api (btu/context-getx :application-id) "alice")
                              :application/external-id
                              (format "Application %s – REMS")))
        (btu/screenshot "draft-application")
        (is (match? (m/in-any-order [(btu/context-getx :parent-2-title-en)
                                     (btu/context-getx :child-3-title-en)])
                    (into []
                          (map btu/value-of-el)
                          (-> (btu/query [{:class :application-resources}])
                              (btu/children {:fn/has-class :application-resource}))))))

      (test-helpers/submit-application {:application-id (btu/context-getx :application-id)
                                        :actor "alice"})
      (test-helpers/command! {:type :application.command/approve
                              :application-id (btu/context-getx :application-id)
                              :actor "handler"})
      (let [child-4-id (test-helpers/create-catalogue-item!
                        {:title (test-helpers/make-localized (btu/context-getx :child-4-name))
                         :resource-id (btu/context-getx :resource-5)
                         :form-id (btu/context-getx :form)
                         :workflow-id (btu/context-getx :workflow)
                         :organization {:organization/id (btu/context-getx :organization-id)}})]
        (test-helpers/edit-catalogue-item! {:id (btu/context-getx :parent-2-id)
                                            :children [{:catalogue-item/id child-4-id}]})
        (btu/context-assoc! :child-4-id child-4-id))

      (testing "with entitlement"
        (go-to-catalogue)

        (testing "can add child item to cart on it's own"
          (btu/screenshot "before-add-child")
          (is (not (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-4-title-en)))))
          (is (not (btu/disabled? (->add-to-cart-button-q (btu/context-getx :child-4-title-en) :catalogue-tree))))
          (add-to-cart (btu/context-getx :child-4-title-en))
          (btu/wait-page-loaded)
          (btu/screenshot "after-add-child")
          (is (= [(btu/context-getx :child-4-title-en)]
                 (into []
                       (mapcat (comp vals #(dissoc % "commands")))
                       (slurp-cart))))
          (remove-from-cart (btu/context-getx :child-4-title-en)))

        (testing "can add and remove parent"
          (add-to-cart (btu/context-getx :child-4-title-en))
          (add-to-cart (btu/context-getx :parent-2-title-en))
          (btu/wait-page-loaded)
          (btu/screenshot "child-and-parent-added")
          (is (match? (m/in-any-order [(btu/context-getx :parent-2-title-en)
                                       (btu/context-getx :child-4-title-en)])
                      (into []
                            (mapcat (comp vals #(dissoc % "commands")))
                            (butlast (slurp-cart)))))
          (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-2-title-en)))))
          (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-2-title-en) :cart))))
          (is (not (btu/disabled? (->remove-from-cart-button-q (btu/context-getx :parent-2-title-en) :catalogue-tree))))
          (btu/screenshot "add-and-remove-parent-2")
          (remove-from-cart (btu/context-getx :parent-2-title-en))
          (remove-from-cart (btu/context-getx :child-4-title-en)))

        (testing "can apply for child item on it's own"
          (add-to-cart (btu/context-getx :child-4-title-en))
          (btu/wait-page-loaded)
          (is (= [(btu/context-getx :child-4-title-en)]
                 (into []
                       (mapcat (comp vals #(dissoc % "commands")))
                       (slurp-cart))))
          (btu/screenshot "about-to-apply-for-child-item")
          (click-cart-apply-single)
          (wait-page-title (->> (get-application-from-api (get-application-id) "alice")
                                :application/external-id
                                (format "Application %s – REMS")))
          (btu/screenshot "draft-application-for-child-item")
          (is (= [(btu/context-getx :child-4-title-en)]
                 (into []
                       (map btu/value-of-el)
                       (-> (btu/query [{:class :application-resources}])
                           (btu/children {:fn/has-class :application-resource})))))

          (btu/context-assoc! :application-id (Integer/parseInt (get-application-id)))

          (testing "invited user cannot join application of complementary item without also having entitlement to top-level item"
            (test-helpers/command! {:type :application.command/invite-member
                                    :actor "alice"
                                    :application-id (btu/context-getx :application-id)
                                    :member {:name "Frank" :email "frank@example.com"}})
            (btu/context-assoc! :invitation-token (-> (btu/context-getx :application-id)
                                                      rems.db.applications/get-application-internal
                                                      :application/invitation-tokens
                                                      first
                                                      key))
            (logout)
            (login-as "frank")
            (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :invitation-token)))
            (btu/wait-page-loaded)
            (btu/screenshot "after-accept-invitation-fail")
            (btu/eventually-exists? :flash-message-top)
            (is (= ["Accept invitation: Failed"
                    (str "Missing top-level item: " (btu/context-getx :parent-2-id))]
                   (get-error-summary :top)))
            (is (empty? (rems.db.entitlements/get-entitlements "frank")))

            (testing "with entitlement granted for invited user"
              (create-and-approve-application! {:actor "frank"
                                                :catalogue-item-ids [(btu/context-getx :parent-2-id)]})
              (btu/go (str (btu/get-server-url) "application/accept-invitation/" (btu/context-getx :invitation-token)))
              (is (btu/eventually-visible? {:fn/has-string "Frank Roleless joined to the application."})
                  "Frank can now join")
              (btu/screenshot "after-accept-invitation-success")
              (is (= {:event/type :application.event/member-joined
                      :event/actor "frank"}
                     (-> (btu/context-getx :application-id)
                         rems.db.applications/get-application-internal
                         :application/events
                         last
                         (select-keys [:event/actor :event/type])))))

            (testing "cannot change resource to a complementary item, when invited member doesn't have entitlement to it's parent"
              (create-and-approve-application! {:actor "alice"
                                                :catalogue-item-ids [(btu/context-getx :parent-3-id)]})
              (is (match? [{:resourceid (btu/context-getx :resource-4)}]
                          (filterv (comp #{(btu/context-getx :resource-4)} :resourceid)
                                   (rems.db.entitlements/get-entitlements "alice")))
                  "Alice now has entitlement to parent 3, so she could apply for child 5 on it's own.")
              (is (= []
                     (filterv (comp #{(btu/context-getx :resource-4)} :resourceid)
                              (rems.db.entitlements/get-entitlements "frank ")))
                  "Frank doesn't have entitlement, and with him as a member, the application's resources cannot be changed to include child 5.")
              (logout)
              (login-as "alice")
              (go-to-application (btu/context-getx :application-id))
              (btu/scroll-and-click :change-resources-action-button)
              (btu/wait-page-loaded)
              (select-option-id :change-resources-dropdown (btu/context-getx :child-5-name))
              (btu/screenshot "about-to-change-resources")
              (btu/scroll-and-click :change-resources)
              (btu/wait-page-loaded)
              (is (btu/eventually-visible? [:flash-message-change-resources]))
              (is (= (str "Missing top-level item: " (btu/context-getx :parent-3-id))
                     (btu/get-element-text [:flash-message-change-resources]))
                  (str "flash message contains parent id: " (btu/context-getx :parent-3-id)))
              (btu/screenshot "after-change-resources")
              (btu/scroll-and-click :cancel-change-resources)
              (btu/scroll-and-click :change-resources-action-button)
              (select-option-id :change-resources-dropdown (btu/context-getx :parent-3-name))
              (btu/wait-page-loaded)
              (btu/screenshot "about-to-change-resources")
              (btu/scroll-and-click :change-resources)
              (btu/wait-page-loaded)
              (is (btu/eventually-visible? [:flash-message-change-resources {:id :status-success}]))
              (btu/screenshot "after-change-resources"))))))

    (testing "with different workflows"
      (testing "it is allowed to create hierarchical items with different workflow"
        (btu/context-assoc! :child-6-title (test-helpers/make-localized (str "complementary1 " (btu/get-seed)))
                            :parent-4-title (test-helpers/make-localized (str "top-level1 " (btu/get-seed))))
        (btu/context-assoc! :child-6 (test-helpers/create-catalogue-item!
                                      {:title (btu/context-getx :child-6-title)
                                       :resource-id (test-helpers/create-resource! {:organization {:organization/id (btu/context-getx :organization-id)}})
                                       :organization {:organization/id (btu/context-getx :organization-id)}}))
        (btu/context-assoc! :parent-4 (test-helpers/create-catalogue-item!
                                       {:title (btu/context-getx :parent-4-title)
                                        :resource-id (test-helpers/create-resource! {:organization {:organization/id (btu/context-getx :organization-id)}})
                                        :workflow-id (btu/context-getx :workflow)
                                        :organization {:organization/id (btu/context-getx :organization-id)}
                                        :children [{:catalogue-item/id (btu/context-getx :child-6)}]}))
        (is (not= (-> (btu/context-get :parent-4) rems.db.catalogue/get-catalogue-item :wfid rems.db.workflow/get-workflow :id)
                  (-> (btu/context-get :child-6) rems.db.catalogue/get-catalogue-item :wfid rems.db.workflow/get-workflow :id))))

      (testing "as applicant"
        (logout)
        (login-as "alice")
        (go-to-catalogue)
        (btu/screenshot "empty-cart")
        (is (btu/disabled? (->add-to-cart-button-q (:en (btu/context-getx :child-6-title)))))
        (is (not (btu/disabled? (->add-to-cart-button-q (:en (btu/context-getx :parent-4-title))))))
        (add-to-cart (:en (btu/context-getx :parent-4-title)))
        (is (btu/disabled? (->add-to-cart-button-q (:en (btu/context-getx :child-6-title))))
            "remains disabled because it can't be bundled with parent, and without entitlement to parent, a child item is not applicable on it's own")
        (btu/screenshot "parent-in-cart")
        (click-cart-apply-single)
        (wait-page-title (->> (get-application-from-api (get-application-id) "alice")
                              :application/external-id
                              (format "Application %s – REMS")))
        (btu/context-assoc! :application-id (Integer/parseInt (get-application-id)))
        (test-helpers/submit-application {:application-id (btu/context-getx :application-id)
                                          :actor "alice"})
        (test-helpers/command! {:type :application.command/approve
                                :application-id (btu/context-getx :application-id)
                                :actor "handler"})
        (go-to-catalogue)
        (is (not (btu/disabled? (->add-to-cart-button-q (:en (btu/context-getx :child-6-title)))))
            "not disabled anymore with entitlement to parent")))

    (testing "with feature flag off"
      (try
        (with-redefs [rems.config/env (assoc rems.config/env :enable-catalogue-hierarchy false)]
          (restart-handler!)

          (testing "admin ui components are not visible"
            (logout)
            (login-as "owner")

            (testing "create"
              (go-to-admin "Catalogue items")
              (btu/scroll-and-click :create-catalogue-item)
              (wait-page-title "Create catalogue item – REMS")
              (btu/wait-page-loaded)
              (btu/screenshot "create-catalogue-item-when-hierarchy-off")
              (is (= {}
                     (select-keys
                      (slurp-fields :catalogue-item-editor)
                      ["Complementary items"
                       "Top-level catalogue item"]))))

            (testing "edit"
              (btu/go (str (btu/get-server-url) "administration/catalogue-items/edit/" (btu/context-getx :parent-2-id)))
              (btu/wait-page-loaded)
              (btu/screenshot "edit-catalogue-item-when-hierarchy-off")
              (is (= {}
                     (select-keys
                      (slurp-fields :catalogue-item-editor)
                      ["Complementary items"
                       "Top-level catalogue item"])))))

          (testing "applicant can apply for child item on it's own"
            (logout)
            (login-as "alice")
            (go-to-catalogue)
            (add-to-cart (btu/context-getx :child-1-title-en))
            (btu/screenshot "child-in-cart-when-hierarchy-off")
            (click-cart-apply-single)
            (wait-page-title (->> (get-application-from-api (get-application-id) "alice")
                                  :application/external-id
                                  (format "Application %s – REMS")))
            (btu/screenshot "application-draft")
            (send-application)))

        (finally
          (restart-handler!)
          (btu/reload))))))

(deftest test-update-catalogue-item
  (btu/with-postmortem
    (btu/context-assoc! :workflow1 (test-helpers/create-workflow! {:title "test-update-catalogue-item workflow 1"}))
    (btu/context-assoc! :workflow2 (test-helpers/create-workflow! {:title "test-update-catalogue-item workflow 2"}))
    (btu/context-assoc! :workflow3 (test-helpers/create-workflow! {:title "test-update-catalogue-item workflow 3"}))
    (btu/context-assoc! :workflow4 (test-helpers/create-workflow! {:title "test-update-catalogue-item workflow 4"
                                                                   :organization {:organization/id "nbn"}}))
    (btu/context-assoc! :form1 (test-helpers/create-form! {:form/internal-name "test-update-catalogue-item form 1"
                                                           :form/title {:en "test-update-catalogue-item form 1 EN"
                                                                        :fi "test-update-catalogue-item form 1 FI"
                                                                        :sv "test-update-catalogue-item form 1 SV"}}))
    (btu/context-assoc! :form2 (test-helpers/create-form! {:form/internal-name "test-update-catalogue-item form 2"}))
    (btu/context-assoc! :form4 (test-helpers/create-form! {:form/internal-name "test-update-catalogue-item form 4"
                                                           :organization {:organization/id "nbn"}}))
    (btu/context-assoc! :catalogue-item1 (test-helpers/create-catalogue-item! {:title {:en "test-update-catalogue-item 1 EN"
                                                                                       :fi "test-update-catalogue-item 1 FI"
                                                                                       :sv "test-update-catalogue-item 1 SV"}
                                                                               :form-id (btu/context-getx :form1)
                                                                               :workflow-id (btu/context-getx :workflow1)}))
    (btu/context-assoc! :catalogue-item2 (test-helpers/create-catalogue-item! {:title {:en "test-update-catalogue-item 2 EN"
                                                                                       :fi "test-update-catalogue-item 2 FI"
                                                                                       :sv "test-update-catalogue-item 2 SV"}
                                                                               :form-id (btu/context-getx :form1)
                                                                               :workflow-id (btu/context-getx :workflow2)}))
    (btu/context-assoc! :catalogue-item3 (test-helpers/create-catalogue-item! {:title {:en "test-update-catalogue-item 3 EN"
                                                                                       :fi "test-update-catalogue-item 3 FI"
                                                                                       :sv "test-update-catalogue-item 3 SV"}
                                                                               :form-id (btu/context-getx :form2)
                                                                               :workflow-id (btu/context-getx :workflow2)}))
    (btu/context-assoc! :catalogue-item4 (test-helpers/create-catalogue-item! {:title {:en "test-update-catalogue-item 4 EN"
                                                                                       :fi "test-update-catalogue-item 4 FI"
                                                                                       :sv "test-update-catalogue-item 4 SV"}
                                                                               :form-id (btu/context-getx :form4)
                                                                               :workflow-id (btu/context-getx :workflow4)
                                                                               :organization {:organization/id "nbn"}}))
    (login-as "owner")
    (go-to-admin "Catalogue items")
    (btu/wait-page-loaded)
    (testing "update is disabled without selection"
      (btu/screenshot "test-update-catalogue-item-1")
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 1 EN"}))
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 2 EN"}))
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 3 EN"}))
      (is (btu/eventually-disabled? {:tag :button :id "update-catalogue-item"})))

    (testing "update button reflects number of selected items"
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 1 EN"})
      (is (btu/eventually-visible? {:tag :button :id "update-catalogue-item" :fn/text "Update catalogue items (1 selected)"}))
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 2 EN"})
      (is (btu/eventually-enabled? {:tag :button :id "update-catalogue-item" :fn/text "Update catalogue items (2 selected)"}))
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 1 EN"})
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 2 EN"})
      (is (btu/eventually-visible? {:tag :button :id "update-catalogue-item" :fn/text "Update catalogue items (0 selected)"})))

    (testing "select to go to update"
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 1 EN"})
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 2 EN"})
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 3 EN"})
      (is (btu/eventually-enabled? {:tag :button :id "update-catalogue-item"}))
      (btu/scroll-and-click {:tag :button :id "update-catalogue-item"})
      (wait-page-title "Update catalogue item – REMS"))

    (testing "initial state"
      (btu/screenshot "test-update-catalogue-item-initial-state")
      (btu/eventually-disabled? {:tag :button :fn/text "Update catalogue item"}))

    (testing "can set form to empty"
      (select-option "Form" "No form")
      (btu/eventually-enabled? {:tag :button :fn/text "Update catalogue item"})
      (btu/screenshot "test-update-catalogue-item-before-update-1")
      (btu/scroll-and-click-until-disabled {:tag :button :fn/text "Update catalogue item"})
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (is (btu/eventually-disabled? {:tag :button :fn/text "Update catalogue item"}))
      (is (= [{"name" "test-update-catalogue-item 1 EN"
               "form" "No form"
               "workflow" "test-update-catalogue-item workflow 1"}
              {"name" "test-update-catalogue-item 2 EN"
               "form" "No form"
               "workflow" "test-update-catalogue-item workflow 2"}
              {"name" "test-update-catalogue-item 3 EN"
               "form" "No form"
               "workflow" "test-update-catalogue-item workflow 2"}]
             (slurp-rows :catalogue)))
      (btu/screenshot "test-update-catalogue-item-done-1"))

    (testing "can change form and workflow"
      (select-option "Form" "test-update-catalogue-item form 1")
      (select-option "Workflow" "test-update-catalogue-item workflow 3")
      (is (btu/eventually-enabled? {:tag :button :fn/text "Update catalogue item"}))
      (btu/screenshot "test-update-catalogue-item-before-update-2")
      (btu/scroll-and-click-until-disabled {:tag :button :fn/text "Update catalogue item"})
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (is (btu/eventually-disabled? {:tag :button :fn/text "Update catalogue item"}))
      (is (= [{"name" "test-update-catalogue-item 1 EN"
               "form" "test-update-catalogue-item form 1"
               "workflow" "test-update-catalogue-item workflow 3"}
              {"name" "test-update-catalogue-item 2 EN"
               "form" "test-update-catalogue-item form 1"
               "workflow" "test-update-catalogue-item workflow 3"}
              {"name" "test-update-catalogue-item 3 EN"
               "form" "test-update-catalogue-item form 1"
               "workflow" "test-update-catalogue-item workflow 3"}]
             (slurp-rows :catalogue)))
      (btu/screenshot "test-update-catalogue-item-done-2"))

    (testing "selection is kept on catalogue items page"
      (btu/scroll-and-click {:fn/text "Back"})
      (btu/screenshot "test-update-catalogue-item-back")
      (is (= [{"form" "test-update-catalogue-item form 1"
               "name" "test-update-catalogue-item 3 EN"
               "workflow" "test-update-catalogue-item workflow 3"
               "selection" true
               "active" true
               "organization" "Default"}
              {"form" "test-update-catalogue-item form 1"
               "name" "test-update-catalogue-item 2 EN"
               "workflow" "test-update-catalogue-item workflow 3"
               "selection" true
               "active" true
               "organization" "Default"}
              {"form" "test-update-catalogue-item form 1"
               "name" "test-update-catalogue-item 1 EN"
               "workflow" "test-update-catalogue-item workflow 3"
               "selection" true
               "active" true
               "organization" "Default"}]
             (->> (slurp-tds [:catalogue {:css "tr:has(td.selection *[aria-checked=true])"}])
                  (mapv #(dissoc % "resource" "created" "commands"))))))

    (testing "modify actions are not enabled when not organization owner"
      (logout)
      (login-as "organization-owner2")
      (go-to-admin "Catalogue items")
      (btu/wait-page-loaded)
      (is (not (btu/visible? {:fn/text "test-update-catalogue-item 1 EN"})))
      (is (not (btu/visible? {:fn/text "test-update-catalogue-item 2 EN"})))
      (is (not (btu/visible? {:fn/text "test-update-catalogue-item 3 EN"})))
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 4 EN"}))
      (btu/scroll-and-click {:fn/text "Own organization only"})
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 1 EN"}))
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 2 EN"}))
      (is (btu/eventually-visible? {:fn/text "test-update-catalogue-item 3 EN"}))
      (is (->> (slurp-rows :catalogue)
               (filter #(= "Default" (get % "organization")))
               (every? #(= "View" (get % "commands"))))))

    (testing "update is disabled when not owner of selected items"
      (is (btu/eventually-disabled? {:tag :button :id "update-catalogue-item"}))
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 4 EN"})
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 1 EN"})
      (is (btu/eventually-disabled? {:tag :button :id "update-catalogue-item"}))
      (btu/scroll-and-click {:fn/text "test-update-catalogue-item 1 EN"})
      (btu/wait-enabled {:tag :button :id "update-catalogue-item"})

      (testing "update remains disabled when selecting all items with toggle-all"
        (btu/scroll-and-click {:id ":rems.administration.catalogue-items/catalogue-selection-toggle-all"})
        (btu/wait-predicate #(empty? (slurp-tds [:catalogue {:css "tr:has(td.selection *[aria-checked=true])"}])))
        (btu/scroll-and-click {:id ":rems.administration.catalogue-items/catalogue-selection-toggle-all"})
        (btu/wait-predicate #(seq (slurp-tds [:catalogue {:css "tr:has(td.selection *[aria-checked=true])"}])))
        (is (btu/eventually-disabled? {:tag :button :id "update-catalogue-item"})))

      (testing "update is enabled when selecting all items under the user's organization with toggle-all"
        (btu/scroll-and-click {:id ":rems.administration.catalogue-items/catalogue-selection-toggle-all"})
        (btu/scroll-and-click {:fn/text "Own organization only"})
        (btu/scroll-and-click {:id ":rems.administration.catalogue-items/catalogue-selection-toggle-all"})
        (btu/wait-predicate #(= ["test-update-catalogue-item 4 EN"]
                                (mapv (fn [td] (get td "name"))
                                      (slurp-tds [:catalogue {:css "tr:has(td.selection *[aria-checked=true])"}]))))
        (is (btu/eventually-enabled? {:tag :button :id "update-catalogue-item"}))))

    (testing "edit buttons are not visible"
      (btu/scroll-and-click {:fn/text "Own organization only"})
      (btu/wait-page-loaded)
      (click-row-action [:catalogue]
                        {:fn/text "test-update-catalogue-item 1 EN"}
                        (select-button-by-label "View"))
      (is (btu/eventually-visible? :back))
      (is (not (btu/visible? :edit)))
      (is (not (btu/visible? :disable)))
      (is (not (btu/visible? :archive)))
      (is (not (btu/visible? :manage-categories))))))

;;; form editor test utilities


;; NB: admin components use 0-base index (for both data and id)
(defn field-component [attr] {:id (format "fields-%s-%s" (btu/context-getx :field-index) (name attr))})
(defn preview-component [attr] {:id (format "form-1-field-%s-%s" (btu/context-getx :field-id) (name attr))})

(defn field-settings-collapsible [] {:id (format "field-collapsible-%s-settings" (btu/context-getx :field-id))})
(defn field-placeholder-collapsible [] {:id (format "field-collapsible-%s-placeholder" (btu/context-getx :field-id))})
(defn field-description-collapsible [] {:id (format "field-collapsible-%s-description" (btu/context-getx :field-id))})

(defn field-editor [& [id index]]
  {:css (str ".form-field"
             (format "[data-field-id='%s']" (name (or id (btu/context-getx :field-id))))
             (format "[data-field-index='%s']" (or index (btu/context-getx :field-index))))})

(defn field-preview [& [id index]]
  {:css (str ".field-preview"
             (format "[data-field-id='%s']" (name (or id (btu/context-getx :field-id))))
             (format "[data-field-index='%s']" (or index (btu/context-getx :field-index))))})

(defn add-form-field! [& [{:keys [expected-field-id expected-field-index]}]]
  (btu/context-assoc! :field-index (or expected-field-index
                                       (some-> (btu/context-get :field-index) inc)
                                       0))
  (btu/context-assoc! :field-id (or expected-field-id
                                    (str "fld" (inc (btu/context-getx :field-index)))))
  (let [idx (btu/context-getx :field-index)]
    (btu/scroll-and-click [{:css (format ".new-form-field[data-field-index='%s']" idx)}
                           {:fn/text "Add field"}])
    (btu/wait-visible (field-editor))))

(defn fill-localized-title! [fmt]
  (btu/fill-human (field-component :title-en) (format fmt "EN"))
  (btu/fill-human (field-component :title-fi) (format fmt "FI"))
  (btu/fill-human (field-component :title-sv) (format fmt "SV")))

(defn fill-localized-placeholder! [fmt]
  (btu/fill-human (field-component :placeholder-en) (format fmt "EN"))
  (btu/fill-human (field-component :placeholder-fi) (format fmt "FI"))
  (btu/fill-human (field-component :placeholder-sv) (format fmt "SV")))

(defn fill-localized-description! [fmt]
  (btu/fill-human (field-component :info-text-en) (format fmt "EN"))
  (btu/fill-human (field-component :info-text-fi) (format fmt "FI"))
  (btu/fill-human (field-component :info-text-sv) (format fmt "SV"))
  ;; check preview as well
  (btu/scroll-and-click {:css (aria-controls (:id (preview-component :collapsible)))})
  (is (btu/eventually-visible? (preview-component :collapsible)))
  (is (= (btu/value-of (preview-component :collapsible))
         (format fmt "EN"))))

(deftest test-form-editor
  (btu/context-dissoc! :field-id :field-index) ; empty form

  (btu/with-postmortem
    (login-as "owner")
    (go-to-admin "Forms")

    (testing "create form"
      (btu/scroll-and-click {:fn/text "Create form"})
      (wait-page-title "Create form – REMS")
      (select-option "Organization" "Default")
      (fill-form-field "Name" "Form editor test")
      (fill-form-field "EN" "Form Editor Test (EN)")
      (fill-form-field "FI" "Form Editor Test (FI)")
      (fill-form-field "SV" "Form Editor Test (SV)")

      (testing "add and remove a field"
        (add-form-field! {:expected-field-index 0})
        (testing "add field title with line breaks"
          (fill-localized-title! "This\nfield\n\nhas\nline breaks (%s)")
          (is (= "This\nfield\n\nhas\nline breaks (EN)"
                 (btu/get-element-text [(field-preview) {:class :application-field-label}])))
          (is (= 4 (count (btu/query-all [(field-preview) {:class :application-field-label} {:tag :br}])))))
        (btu/scroll-and-click [(field-editor) {:css ".form-field-controls .remove"}])
        (btu/wait-has-alert)
        (btu/accept-alert)
        (btu/wait-invisible (field-editor))
        (btu/context-dissoc! :field-id :field-index))

      (testing "create all field types"

        (testing "create text field"
          (add-form-field! {:expected-field-index 0})
          (testing "fill localized title"
            (fill-localized-title! "Text field (%s)"))
          (testing "fill localized placeholder"
            (open-collapsible (:id (field-placeholder-collapsible)))
            (fill-localized-placeholder! "Text field placeholder (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Text field description (%s)"))
          (testing "set optional"
            (btu/scroll-and-click (field-component :optional)))
          (testing "set maximum length"
            (open-collapsible (:id (field-settings-collapsible)))
            (btu/fill-human (field-component :max-length) "127")))

        (testing "create text area"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-texta))
          (testing "fill localized title"
            (fill-localized-title! "Text area (%s)"))
          (testing "fill localized placeholder"
            (open-collapsible (:id (field-placeholder-collapsible)))
            (fill-localized-placeholder! "Text area placeholder (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Text area description (%s)"))
          (testing "set optional"
            (btu/scroll-and-click (field-component :optional)))
          (testing "set maximum length"
            (open-collapsible (:id (field-settings-collapsible)))
            (btu/fill-human (field-component :max-length) "127")))

        (testing "create option field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-option))
          (testing "fill localized title"
            (fill-localized-title! "Option list (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Option description (%s)"))
          (testing "create two options"
            (btu/scroll-and-click (field-component :add-option))
            (is (btu/eventually-visible? (field-component :options-0-key)))
            (btu/fill-human (field-component :options-0-key) "true")
            (btu/fill-human (field-component :options-0-label-en) "Yes")
            (btu/fill-human (field-component :options-0-label-fi) "Kyllä")
            (btu/fill-human (field-component :options-0-label-sv) "Ja")

            (btu/scroll-and-click (field-component :add-option))
            (is (btu/eventually-visible? (field-component :options-1-key)))
            (btu/fill-human (field-component :options-1-key) "false")
            (btu/fill-human (field-component :options-1-label-en) "No")
            (btu/fill-human (field-component :options-1-label-fi) "Ei")
            (btu/fill-human (field-component :options-1-label-sv) "Nej")))

        (testing "create multi-select field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-multiselect))
          (testing "fill localized title"
            (fill-localized-title! "Multi-select list (%s)"))
          (testing "create three options"
            (doseq [i (range 3)
                    :let [option-id (keyword (format "options-%s-key" i))
                          label-id (comp keyword (partial format "options-%s-label-%s" i) name)]]
              (btu/scroll-and-click (field-component :add-option))
              (is (btu/eventually-visible? (field-component option-id)))
              (btu/fill-human (field-component option-id) (format "multi-select-option-%s" i))
              (btu/fill-human (field-component (label-id :en)) (format "Multi-select option %s (EN)" i))
              (btu/fill-human (field-component (label-id :fi)) (format "Multi-select option %s (FI)" i))
              (btu/fill-human (field-component (label-id :sv)) (format "Multi-select option %s (SV)" i))))
          (testing "preview is updated when multi-select option order changes"
            (is (= ["multi-select-option-0"
                    "multi-select-option-1"
                    "multi-select-option-2"]
                   (map btu/value-of-el (btu/query-all [(field-preview) {:class :form-check}]))))
            (btu/scroll-and-click [(field-editor) {:css (str ".form-field-option .move-up[data-index='1']")}])
            (Thread/sleep 250) ; wait for re-frame + React
            (is (= ["multi-select-option-1"
                    "multi-select-option-0"
                    "multi-select-option-2"]
                   (map btu/value-of-el (btu/query-all [(field-preview) {:class :form-check}]))))))

        (testing "create table field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-table))
          (testing "fill localized title"
            (fill-localized-title! "Table (%s)"))
          (testing "create three columns and fill localized fields"
            (doseq [i (range 3)
                    :let [column-id (keyword (format "columns-%s-key" i))
                          label-id (comp keyword (partial format "columns-%s-label-%s" i) name)]]
              (btu/scroll-and-click (field-component :add-column))
              (btu/wait-visible (field-component (label-id :sv)))
              (btu/fill-human (field-component column-id) (format "table-column-%s" i))
              (btu/fill-human (field-component (label-id :en)) (format "Table column %s (EN)" i))
              (btu/fill-human (field-component (label-id :fi)) (format "Table column %s (FI)" i))
              (btu/fill-human (field-component (label-id :sv)) (format "Table column %s (SV)" i)))
            (testing "preview shows correct table headers"
              (is (= (->> (btu/query-all [(field-preview) {:tag :table} {:tag :th}])
                          (map btu/value-of-el)
                          (remove str/blank?))
                     ["Table column 0 (EN)"
                      "Table column 1 (EN)"
                      "Table column 2 (EN)"
                      "Actions"])))))

        (testing "create date field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-date))
          (testing "fill localized title"
            (fill-localized-title! "Date (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Date description (%s)")))

        (testing "create email address field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-email))
          (testing "fill localized title"
            (fill-localized-title! "Email (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Email description (%s)")))

        (testing "create phone number field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-phone-number))
          (testing "fill localized title"
            (fill-localized-title! "Phone number (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Phone number description (%s)")))

        (testing "create ip address field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-ip-address))
          (testing "fill localized title"
            (fill-localized-title! "IP address (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "IP address description (%s)")))

        (testing "create attachment field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-attachment))
          (testing "fill localized title"
            (fill-localized-title! "Attachment (%s)"))
          (testing "fill localized description"
            (open-collapsible (:id (field-description-collapsible)))
            (fill-localized-description! "Attachment description (%s)"))
          (testing "attachment has extra info in preview"
            (btu/context-assoc! ::attachment-collapsible (str "upload-" (:id (preview-component :info-collapsible))))
            (is (not (btu/visible? {:id (btu/context-getx ::attachment-collapsible)})))
            (btu/scroll-and-click {:css (aria-controls (btu/context-getx ::attachment-collapsible))})
            (is (btu/eventually-visible? {:id (btu/context-getx ::attachment-collapsible)}))))

        (testing "create label field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-label))
          (testing "fill localized title"
            (fill-localized-title! "Label (%s)")
            (is (btu/eventually-visible? [(field-preview) {:tag :label :fn/text "Label (EN)"}]))))

        (testing "create header field"
          (add-form-field!)
          (btu/scroll-and-click (field-component :type-header))
          (testing "fill localized title"
            (fill-localized-title! "Header (%s)")
            (is (btu/eventually-visible? [(field-preview) {:tag :h3 :fn/text "Header (EN)"}])))))

      (btu/scroll-and-click {:fn/text "Save"}))

    (testing "view form"
      (wait-page-title "Form – REMS")
      (btu/wait-page-loaded)
      (is (= {"Organization" "The Default Organization"
              "Name" "Form editor test"
              "Title (EN)" "Form Editor Test (EN)"
              "Title (FI)" "Form Editor Test (FI)"
              "Title (SV)" "Form Editor Test (SV)"
              "Active" true}
             (slurp-fields :form)))
      (testing "preview"
        (is (btu/eventually-visible? :preview-form-contents))
        (is (= ["Text field (EN) (max 127 characters) (optional)"
                "Text area (EN) (max 127 characters) (optional)"
                "Option list (EN)"
                "Multi-select list (EN)"
                "Table (EN)"
                "Date (EN)"
                "Email (EN)"
                "Phone number (EN)"
                "IP address (EN)"
                "Attachment (EN)"
                "Label (EN)"
                "Header (EN)"]
               (->> (btu/query-all [:preview-form-contents {:class :field-preview}])
                    (filter btu/visible-el?)
                    (map btu/get-element-text-el)
                    (map (comp first str/split-lines))))))

      (testing "info collapse can be toggled"
        (btu/context-assoc! ::info-collapsible (btu/get-element-attr {:css ".info-collapsible-toggle[aria-controls]"} "aria-controls"))
        (btu/context-assoc! ::info-collapsible-toggle (str ".info-collapsible-toggle" (aria-controls (btu/context-getx ::info-collapsible))))
        (testing "open collapse"
          (is (not (btu/visible? {:id (btu/context-getx ::info-collapsible)})))
          (is (not (btu/visible? {:tag :div :fn/has-text "Text field description (EN)"})))
          (btu/scroll-and-click {:css (btu/context-getx ::info-collapsible-toggle)})
          (is (btu/eventually-visible? {:id (btu/context-getx ::info-collapsible)}))
          (is (btu/visible? {:tag :div :fn/has-text "Text field description (EN)"})))
        (testing "close collapse"
          (btu/scroll-and-click {:css (btu/context-getx ::info-collapsible-toggle)})
          (btu/wait-invisible {:tag :div :fn/has-text "Text field description (EN)"})
          (btu/wait-predicate #(not (btu/visible? {:tag :div :fn/has-text "Text field description (EN)"})) {:timeout 30}))
        (testing "change language and re-open collapse"
          (change-language :fi)
          (is (not (btu/visible? {:id (btu/context-getx ::info-collapsible)})))
          (is (not (btu/visible? {:tag :div :fn/has-text "Text field description (FI)"})))
          (btu/scroll-and-click {:css (btu/context-getx ::info-collapsible-toggle)})
          (is (btu/eventually-visible? {:id (btu/context-getx ::info-collapsible)}))
          (is (btu/visible? {:tag :div :fn/has-text "Text field description (FI)"})))))

    (testing "edit form"
      (change-language :en)
      (wait-page-title "Form – REMS")
      (btu/scroll-and-click {:fn/text "Edit"})
      (wait-page-title "Edit form – REMS")

      (testing "add description field"
        (add-form-field! {:expected-field-index 0 :expected-field-id "fld13"})
        (btu/scroll-and-click (field-component :type-description))
        (testing "fill localized title"
          (fill-localized-title! "Description (%s)"))
        (testing "save"
          (btu/scroll-and-click {:fn/text "Save"})
          (btu/wait-page-loaded)
          (wait-page-title "Form – REMS")))

      (testing "edit description field"
        (btu/scroll-and-click {:fn/text "Edit"})
        (btu/wait-page-loaded)
        (wait-page-title "Edit form – REMS")

        (open-collapsible (str "field-collapsible-" (btu/context-getx :field-id)))
        (btu/scroll-and-click (field-component :type-description))
        (open-collapsible (:id (field-description-collapsible)))
        (btu/fill-human (field-component :info-text-en) "Description (EN)")
        (btu/fill-human (field-component :info-text-fi) "Description (FI)")
        (btu/fill-human (field-component :info-text-sv) " ")

        (btu/scroll-and-click {:fn/text "Save"})

        (testing "check that error message is present on field empty"
          (btu/wait-page-loaded)
          (wait-page-title "Edit form – REMS")
          (is (btu/visible? (merge (field-component :info-text-sv) {:fn/has-class :is-invalid})))
          ;; :fn/has-text has trouble working for the whole "Field \"Field description (optional)\" is required." string
          (is (btu/visible? {:fn/has-class :invalid-feedback :fn/has-text "Field description (optional)"}))
          (is (btu/visible? {:fn/has-class :invalid-feedback :fn/has-text "is required"}))
          (is (btu/visible? {:fn/has-class :alert-danger :fn/has-text "Check the following errors"})))

        (testing "fill empty field and save successfully"
          (btu/clear (field-component :info-text-sv))
          (btu/fill-human (field-component :info-text-sv) "Description (SV)")
          (Thread/sleep 2000) ; XXX: too fast for rate limited button, could wait for attribute
          (btu/scroll-and-click {:fn/text "Save"})
          (btu/wait-page-loaded)
          (wait-page-title "Form – REMS")))

      (testing "edit buttons are not visible when not organization owner"
        (logout)
        (login-as "organization-owner2")
        (go-to-admin "Forms")
        (btu/wait-page-loaded)
        (btu/scroll-query :forms)
        (is (not (btu/visible? {:fn/text "Form editor test"})))
        (btu/scroll-and-click {:fn/text "Own organization only"})
        (btu/eventually-visible? {:fn/text "Form editor test"})
        (is (= "View\nCopy as new"
               (->> (slurp-table :forms)
                    (some #(when (= "Default" (get % "organization"))
                             (get % "commands"))))))
        (click-row-action [:forms]
                          {:fn/text "Form editor test"}
                          (select-button-by-label "View"))
        (is (btu/eventually-visible? :back))
        (is (btu/visible? {:fn/has-class :btn :fn/has-text "Copy as new"}))
        (is (not (btu/visible? :edit)))
        (is (not (btu/visible? :disable)))
        (is (not (btu/visible? :archive))))

      (testing "fetch form via api"
        (let [form-id (Integer/parseInt (last (str/split (btu/get-url) #"/")))]
          (is (= {:form/id form-id
                  :organization {:organization/id "default" :organization/name {:fi "Oletusorganisaatio" :en "The Default Organization" :sv "Standardorganisationen"} :organization/short-name {:fi "Oletus" :en "Default" :sv "Standard"}}
                  :form/internal-name "Form editor test"
                  :form/external-title {:en "Form Editor Test (EN)"
                                        :fi "Form Editor Test (FI)"
                                        :sv "Form Editor Test (SV)"}
                  :form/title "Form editor test" ; deprecated
                  :form/fields [{:field/title {:fi "Description (FI)" :en "Description (EN)" :sv "Description (SV)"}
                                 :field/info-text {:en "Description (EN)", :fi "Description (FI)", :sv "Description (SV)"}
                                 :field/type "description"
                                 :field/id "fld13"
                                 :field/max-length nil
                                 :field/optional false}
                                {:field/placeholder {:fi "Text field placeholder (FI)" :en "Text field placeholder (EN)" :sv "Text field placeholder (SV)"}
                                 :field/title {:fi "Text field (FI)" :en "Text field (EN)" :sv "Text field (SV)"}
                                 :field/info-text {:fi "Text field description (FI)" :en "Text field description (EN)" :sv "Text field description (SV)"}
                                 :field/type "text"
                                 :field/id "fld1"
                                 :field/max-length 127
                                 :field/optional true}
                                {:field/placeholder {:fi "Text area placeholder (FI)" :en "Text area placeholder (EN)" :sv "Text area placeholder (SV)"}
                                 :field/title {:fi "Text area (FI)" :en "Text area (EN)" :sv "Text area (SV)"}
                                 :field/info-text {:fi "Text area description (FI)" :en "Text area description (EN)" :sv "Text area description (SV)"}
                                 :field/type "texta"
                                 :field/id "fld2"
                                 :field/max-length 127
                                 :field/optional true}
                                {:field/title {:fi "Option list (FI)" :en "Option list (EN)" :sv "Option list (SV)"}
                                 :field/info-text {:en "Option description (EN)" :fi "Option description (FI)" :sv "Option description (SV)"}
                                 :field/type "option"
                                 :field/id "fld3"
                                 :field/options [{:key "true" :label {:fi "Kyllä" :en "Yes" :sv "Ja"}}
                                                 {:key "false" :label {:fi "Ei" :en "No" :sv "Nej"}}]
                                 :field/optional false}
                                {:field/id "fld4"
                                 :field/optional false
                                 :field/options [{:key "multi-select-option-1"
                                                  :label {:en "Multi-select option 1 (EN)"
                                                          :fi "Multi-select option 1 (FI)"
                                                          :sv "Multi-select option 1 (SV)"}}
                                                 {:key "multi-select-option-0"
                                                  :label {:en "Multi-select option 0 (EN)"
                                                          :fi "Multi-select option 0 (FI)"
                                                          :sv "Multi-select option 0 (SV)"}}
                                                 {:key "multi-select-option-2"
                                                  :label {:en "Multi-select option 2 (EN)"
                                                          :fi "Multi-select option 2 (FI)"
                                                          :sv "Multi-select option 2 (SV)"}}]
                                 :field/title {:en "Multi-select list (EN)"
                                               :fi "Multi-select list (FI)"
                                               :sv "Multi-select list (SV)"}
                                 :field/type "multiselect"}
                                {:field/columns [{:key "table-column-0"
                                                  :label {:en "Table column 0 (EN)"
                                                          :fi "Table column 0 (FI)"
                                                          :sv "Table column 0 (SV)"}}
                                                 {:key "table-column-1"
                                                  :label {:en "Table column 1 (EN)"
                                                          :fi "Table column 1 (FI)"
                                                          :sv "Table column 1 (SV)"}}
                                                 {:key "table-column-2"
                                                  :label {:en "Table column 2 (EN)"
                                                          :fi "Table column 2 (FI)"
                                                          :sv "Table column 2 (SV)"}}]
                                 :field/id "fld5"
                                 :field/optional false
                                 :field/title {:en "Table (EN)" :fi "Table (FI)" :sv "Table (SV)"}
                                 :field/type "table"}
                                {:field/title {:fi "Date (FI)" :en "Date (EN)" :sv "Date (SV)"}
                                 :field/info-text {:en "Date description (EN)", :fi "Date description (FI)", :sv "Date description (SV)"}
                                 :field/type "date"
                                 :field/id "fld6"
                                 :field/optional false}
                                {:field/title {:fi "Email (FI)" :en "Email (EN)" :sv "Email (SV)"}
                                 :field/info-text {:en "Email description (EN)", :fi "Email description (FI)", :sv "Email description (SV)"}
                                 :field/type "email"
                                 :field/id "fld7"
                                 :field/optional false}
                                {:field/title {:fi "Phone number (FI)" :en "Phone number (EN)" :sv "Phone number (SV)"}
                                 :field/info-text {:en "Phone number description (EN)", :fi "Phone number description (FI)", :sv "Phone number description (SV)"}
                                 :field/type "phone-number"
                                 :field/id "fld8"
                                 :field/optional false}
                                {:field/title {:fi "IP address (FI)" :en "IP address (EN)" :sv "IP address (SV)"}
                                 :field/info-text {:en "IP address description (EN)", :fi "IP address description (FI)", :sv "IP address description (SV)"}
                                 :field/type "ip-address"
                                 :field/id "fld9"
                                 :field/optional false}
                                {:field/title {:fi "Attachment (FI)" :en "Attachment (EN)" :sv "Attachment (SV)"}
                                 :field/info-text {:en "Attachment description (EN)", :fi "Attachment description (FI)", :sv "Attachment description (SV)"}
                                 :field/type "attachment"
                                 :field/id "fld10"
                                 :field/optional false}
                                {:field/title {:fi "Label (FI)" :en "Label (EN)" :sv "Label (SV)"}
                                 :field/type "label"
                                 :field/id "fld11"
                                 :field/optional false}
                                {:field/title {:fi "Header (FI)" :en "Header (EN)" :sv "Header (SV)"}
                                 :field/type "header"
                                 :field/id "fld12"
                                 :field/optional false}]
                  :form/errors nil
                  :enabled true
                  :archived false}
                 (:body
                  (http/get (str (btu/get-server-url) "/api/forms/" form-id)
                            {:as :json
                             :headers {"x-rems-api-key" "42"
                                       "x-rems-user-id" "handler"}})))))))))

(deftest test-conditional-field
  (btu/context-dissoc! :field-id :field-index)

  (btu/with-postmortem
    (login-as "owner")
    (go-to-admin "Forms")

    (testing "create form"
      (btu/scroll-and-click :create-form)
      (wait-page-title "Create form – REMS")
      (select-option "Organization" "nbn")
      (fill-form-field "Name" "Conditional field test")
      (fill-form-field "EN" "Conditional field test (EN)")
      (fill-form-field "FI" "Conditional field test (FI)")
      (fill-form-field "SV" "Conditional field test (SV)")

      (testing "create option field"
        (add-form-field!)
        (btu/scroll-and-click (field-component :type-option))
        (testing "fill localized title"
          (fill-localized-title! "Option (%s)"))
        (testing "create two options"
          (btu/scroll-and-click (field-component :add-option))
          (is (btu/eventually-visible? (field-component :options-0-key)))
          (btu/fill-human (field-component :options-0-key) "true")
          (btu/fill-human (field-component :options-0-label-en) "Yes")
          (btu/fill-human (field-component :options-0-label-fi) "Kyllä")
          (btu/fill-human (field-component :options-0-label-sv) "Ja")

          (btu/scroll-and-click (field-component :add-option))
          (is (btu/eventually-visible? (field-component :options-1-key)))
          (btu/fill-human (field-component :options-1-key) "false")
          (btu/fill-human (field-component :options-1-label-en) "No")
          (btu/fill-human (field-component :options-1-label-fi) "Ei")
          (btu/fill-human (field-component :options-1-label-sv) "Nej")))

      (testing "create multiselect field"
        (add-form-field!)
        (btu/scroll-and-click (field-component :type-multiselect))
        (testing "fill localized title"
          (fill-localized-title! "Multiselect (%s)"))
        (testing "create three options"
          (btu/scroll-and-click (field-component :add-option))
          (is (btu/eventually-visible? (field-component :options-0-key)))
          (btu/fill-human (field-component :options-0-key) "x")
          (btu/fill-human (field-component :options-0-label-en) "X")
          (btu/fill-human (field-component :options-0-label-fi) "X")
          (btu/fill-human (field-component :options-0-label-sv) "X")

          (btu/scroll-and-click (field-component :add-option))
          (is (btu/eventually-visible? (field-component :options-1-key)))
          (btu/wait-visible (field-component :options-1-label-sv))
          (btu/fill-human (field-component :options-1-key) "y")
          (btu/fill-human (field-component :options-1-label-en) "Y")
          (btu/fill-human (field-component :options-1-label-fi) "Y")
          (btu/fill-human (field-component :options-1-label-sv) "Y")

          (btu/scroll-and-click (field-component :add-option))
          (is (btu/eventually-visible? (field-component :options-2-key)))
          (btu/wait-visible (field-component :options-2-label-sv))
          (btu/fill-human (field-component :options-2-key) "z")
          (btu/fill-human (field-component :options-2-label-en) "Z")
          (btu/fill-human (field-component :options-2-label-fi) "Z")
          (btu/fill-human (field-component :options-2-label-sv) "Z")))

      (testing "create conditional text field"
        (add-form-field!)
        (testing "fill localized title"
          (fill-localized-title! "Text (%s)"))
        (testing "set visibility to only if field 1 has true selected"
          (open-collapsible (:id (field-settings-collapsible)))
          (is (btu/eventually-visible? (field-component :visibility-type)))
          (btu/fill (field-component :visibility-type) "Only if\n")
          (is (btu/eventually-visible? (field-component :visibility-field)))
          (btu/fill (field-component :visibility-field) "Field 1: Option (EN)\n")
          (is (btu/eventually-visible? (field-component :visibility-value)))
          (btu/fill (field-component :visibility-value) "Yes\n")))

      (testing "create conditional email field"
        (add-form-field!)
        (btu/scroll-and-click :fields-3-type-email)
        (testing "fill localized title"
          (fill-localized-title! "Email (%s)"))
        (testing "set visibility to only if field 2 has X,Z selected"
          (open-collapsible (:id (field-settings-collapsible)))
          (is (btu/eventually-visible? (field-component :visibility-type)))
          (btu/fill (field-component :visibility-type) "Only if\n")
          (is (btu/eventually-visible? (field-component :visibility-field)))
          (btu/fill (field-component :visibility-field) "Field 2: Multiselect (EN)\n")
          (is (btu/eventually-visible? (field-component :visibility-value)))
          (btu/fill (field-component :visibility-value) "X\n")
          (btu/fill (field-component :visibility-value) "Z\n")))

      (btu/scroll-and-click :save)
      (wait-page-title "Form – REMS")
      (btu/context-assoc! :form-id (Integer/parseInt (last (str/split (btu/get-url) #"/")))))

    (testing "fetch form via api"
      (is (= {:form/title "Conditional field test"
              :form/external-title {:fi "Conditional field test (FI)" :en "Conditional field test (EN)" :sv "Conditional field test (SV)"}
              :organization {:organization/id "nbn"
                             :organization/short-name {:fi "NBN" :en "NBN" :sv "NBN"}
                             :organization/name {:fi "NBN" :en "NBN" :sv "NBN"}}
              :form/errors nil
              :form/id (btu/context-getx :form-id)

              :form/internal-name "Conditional field test"
              :form/fields [{:field/title {:fi "Option (FI)" :en "Option (EN)" :sv "Option (SV)"}
                             :field/type "option"
                             :field/id "fld1"
                             :field/optional false
                             :field/options [{:key "true" :label {:fi "Kyllä" :en "Yes" :sv "Ja"}}
                                             {:key "false" :label {:fi "Ei" :en "No" :sv "Nej"}}]}
                            {:field/title {:fi "Multiselect (FI)" :en "Multiselect (EN)" :sv "Multiselect (SV)"}
                             :field/type "multiselect"
                             :field/id "fld2"
                             :field/optional false
                             :field/options [{:key "x" :label {:fi "X" :en "X" :sv "X"}}
                                             {:key "y" :label {:fi "Y" :en "Y" :sv "Y"}}
                                             {:key "z" :label {:fi "Z" :en "Z" :sv "Z"}}]}
                            {:field/title {:fi "Text (FI)" :en "Text (EN)" :sv "Text (SV)"}
                             :field/type "text"
                             :field/visibility {:visibility/type "only-if"
                                                :visibility/field {:field/id "fld1"}
                                                :visibility/values ["true"]}
                             :field/id "fld3"
                             :field/max-length nil
                             :field/optional false}
                            {:field/title {:fi "Email (FI)" :en "Email (EN)" :sv "Email (SV)"}
                             :field/type "email"
                             :field/visibility {:visibility/type "only-if"
                                                :visibility/field {:field/id "fld2"}
                                                :visibility/values ["x" "z"]}
                             :field/id "fld4"
                             :field/optional false}]
              :archived false
              :enabled true}
             (:body
              (http/get (str (btu/get-server-url) "/api/forms/" (btu/context-getx :form-id))
                        {:as :json
                         :headers {"x-rems-api-key" "42"
                                   "x-rems-user-id" "handler"}})))))

    ;; TODO: the UI looks odd without catalogue item names, would be better to include them
    ;; TODO: "More info" is shown for this item too
    (testing "create catalogue item and application"
      (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)}))
      (btu/context-assoc! :application-id (test-helpers/create-application! {:actor "alice"
                                                                             :catalogue-item-ids [(btu/context-getx :catalogue-id)]}))
      (btu/context-assoc! :external-id (-> (btu/context-getx :application-id)
                                           (get-application-from-api "alice")
                                           :application/external-id)))

    (testing "fill in application"
      (logout)
      (login-as "alice")
      (go-to-application (btu/context-getx :application-id))
      (wait-page-title (format "Application %s – REMS" (btu/context-getx :external-id)))
      (is (btu/field-visible? "Option (EN)"))
      (is (btu/field-visible? "Multiselect (EN)"))

      (testing "toggle text field visibility"
        (is (not (btu/field-visible? "Text (EN)")))
        (select-option "Option (EN)" "Yes")
        (is (btu/eventually-visible? {:fn/has-text "Text (EN)"}))
        (Thread/sleep 1000) ; XXX: idle callback is not enough due to dropdown lagging?
        (select-option "Option (EN)" "No")
        (is (btu/eventually-invisible? {:fn/has-text "Text (EN)"})))

      (testing "toggle email field visibility"
        (is (not (btu/field-visible? "Email (EN)")))
        (btu/check-box "x") ; x selected
        (is (btu/no-timeout? (fn [] (btu/wait-predicate #(btu/field-visible? "Email (EN)")))))
        (btu/check-box "z") ; x and z selected
        (is (btu/field-visible? "Email (EN)"))
        (btu/check-box "x") ; z selected
        (btu/wait-for-idle) ; Small wait to make sure the field really stays visible
        (is (btu/field-visible? "Email (EN)"))
        (btu/check-box "y") ; z and y selected
        (is (btu/field-visible? "Email (EN)"))
        (btu/check-box "z") ; y zelected
        (is (btu/no-timeout? (fn [] (btu/wait-predicate #(not (btu/field-visible? "Email (EN)"))))))))))

(deftest test-workflow-create-edit
  (btu/with-postmortem
    (login-as "owner")
    (go-to-admin "Workflows")

    (testing "create workflow"
      (btu/context-assoc! :workflow-title (str "test-workflow-create-edit " (btu/get-seed)))
      (btu/scroll-and-click :create-workflow)
      (wait-page-title "Create workflow – REMS")
      (btu/wait-page-loaded)
      (select-option "Organization" "nbn")
      (fill-form-field "Title" (btu/context-getx :workflow-title))
      (btu/scroll-and-click :type-decider)
      (is (btu/eventually-visible?
           {:css ".workflow-type-description"
            :fn/text "The handler does not have the authority to approve or reject, but only a separate decider has."}))
      (select-option "Handlers" "handler")
      (select-option "Handlers" "carl")
      (select-option "Forms" "Simple form")
      (select-option "Licenses" "General Terms of Use")
      (btu/screenshot "test-workflow-create-edit-1")
      (btu/scroll-and-click :save))

    (testing "view workflow"
      (wait-page-title "Workflow – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "test-workflow-create-edit-2")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "NBN"
              "Title" (btu/context-getx :workflow-title)
              "Type" "Decider workflow"
              "Handlers" "Carl Reviewer (carl@example.com), Hannah Handler (handler@example.com)"
              "Forms" "Simple form"
              "Licenses" "General Terms of Use"
              "Active" true}
             (slurp-fields :workflow-common-fields))))
    (testing "edit workflow"
      (btu/scroll-and-click {:css ".edit-workflow"})
      (wait-page-title "Edit workflow – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "test-workflow-create-edit-3")
      (select-option "Organization" "Default")
      (fill-form-field "Title" " v2") ;; fill-form-field appends text to existing value
      (is (btu/disabled? :type-default)) ;; can't change type
      ;; removing an item is hard to script reliably, so let's just add one
      (select-option "Handlers" "reporter")
      (is (= "Simple form" (btu/get-element-text {:tag :div :id :workflow-forms}))) ; readonly field
      (is (= "General Terms of Use" (btu/get-element-text {:tag :div :id :workflow-licenses}))) ; readonly field
      (btu/screenshot "test-workflow-create-edit-4")
      (btu/scroll-and-click :save))

    (testing "view workflow again"
      (wait-page-title "Workflow – REMS")
      (btu/wait-page-loaded)
      (btu/screenshot "test-workflow-create-edit-5")
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (= {"Organization" "The Default Organization"
              "Title" (str (btu/context-getx :workflow-title) " v2")
              "Type" "Decider workflow"
              "Handlers" "Carl Reviewer (carl@example.com), Hannah Handler (handler@example.com), Reporter (reporter@example.com)"
              "Forms" "Simple form"
              "Licenses" "General Terms of Use"
              "Active" true}
             (slurp-fields :workflow-common-fields)))
      (is (btu/visible? {:tag :a :fn/text "Simple form"})))

    (testing "edit buttons are not visible when not organization owner"
      (logout)
      (login-as "organization-owner2")
      (go-to-admin "Workflows")
      (btu/wait-page-loaded)
      (is (not (btu/visible? {:fn/text (str (btu/context-getx :workflow-title) " v2")})))
      (btu/scroll-and-click {:fn/text "Own organization only"})
      (btu/eventually-visible? {:fn/text (str (btu/context-getx :workflow-title) " v2")})
      (is (= "View"
             (->> (slurp-table :workflows)
                  (some #(when (= "Default" (get % "organization"))
                           (get % "commands"))))))
      (click-row-action [:workflows]
                        {:fn/text (str (btu/context-getx :workflow-title) " v2")}
                        (select-button-by-label "View"))
      (is (btu/eventually-visible? :back))
      (is (not (btu/visible? :edit)))
      (is (not (btu/visible? :disable)))
      (is (not (btu/visible? :archive))))))

(deftest test-blacklist
  (btu/with-postmortem
    (testing "set up resource & user"
      (is (test-helpers/create-resource! {:resource-ext-id "blacklist-test"}))
      (is (test-helpers/create-user! {:userid "baddie" :name "Bruce Baddie" :email "bruce@example.com"})))
    (testing "add blacklist entry via resource page"
      (login-as "owner")
      (go-to-admin "Resources")
      (click-row-action [:resources] {:fn/text "blacklist-test"}
                        (select-button-by-label "View"))
      (wait-page-title "Resource – REMS")
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? :blacklist))
      (is (= [{"rems-no-rows" "No rows"}]
             (slurp-rows :blacklist)))
      (btu/fill-human :blacklist-user "baddie\n")
      (-> (btu/fill-human :blacklist-comment "This is a test.") (btu/context-assoc-element-text!))
      (btu/screenshot "test-blacklist-1")
      (btu/scroll-and-click :blacklist-add)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success")))
    (testing "check entry on resource page"
      (is (btu/eventually-visible? :blacklist))
      (is (= [{"resource" "blacklist-test"
               "user" "Bruce Baddie"
               "userid" "baddie"
               "email" "bruce@example.com"
               "added-by" "Owner"
               "comment" (btu/context-getx :blacklist-comment)
               "commands" "Remove"}]
             (mapv #(dissoc % "added-at") (slurp-rows :blacklist)))))
    (testing "check entry on blacklist page"
      (go-to-admin "Blacklist")
      (wait-page-title "Blacklist – REMS")
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? :blacklist))
      (is (= [{"resource" "blacklist-test"
               "user" "Bruce Baddie"
               "userid" "baddie"
               "email" "bruce@example.com"
               "added-by" "Owner"
               "comment" (btu/context-getx :blacklist-comment)
               "commands" "Remove"}]
             (mapv #(dissoc % "added-at") (slurp-rows :blacklist)))))
    (testing "remove entry"
      (click-row-action [:blacklist] {:fn/text "baddie"}
                        (select-button-by-label "Remove"))
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))
      (is (btu/eventually-visible? :blacklist))
      (is (= [{"rems-no-rows" "No rows"}]
             (slurp-rows :blacklist))))))

(deftest test-report
  (btu/with-postmortem
    (testing "set up form and submit an application using it"
      (btu/context-assoc! :form-title (str "Reporting Test Form " (btu/get-seed)))
      (btu/context-assoc! :form-id (test-helpers/create-form! {:form/internal-name (btu/context-getx :form-title)
                                                               :form/external-title {:en (str (btu/context-getx :form-title) " EN")
                                                                                     :fi (str (btu/context-getx :form-title) " FI")
                                                                                     :sv (str (btu/context-getx :form-title) " SV")}
                                                               :form/fields [{:field/id "desc"
                                                                              :field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                              :field/optional false
                                                                              :field/type :description}]}))
      (btu/context-assoc! :workflow-id (test-helpers/create-workflow! {:handlers ["handler"]}))
      (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id) :workflow-id (btu/context-getx :workflow-id)}))

      (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                      [(btu/context-getx :catalogue-id)]
                                                                      (str "test-reporting " (btu/get-seed))))
      (test-helpers/command! {:type :application.command/save-draft
                              :application-id (btu/context-getx :application-id)
                              :field-values [{:form (btu/context-getx :form-id)
                                              :field "desc"
                                              :value "Tämä on monimutkainen arvo skandein varusteltuna!"}]
                              :actor "alice"})
      (test-helpers/command! {:type :application.command/submit
                              :application-id (btu/context-getx :application-id)
                              :actor "alice"})

      (btu/delete-downloaded-files! #"applications_.*\.csv")) ; make sure no report exists

    (testing "open report"
      (login-as "reporter")
      (go-to-admin "Reports")
      (btu/scroll-and-click :export-applications-button)
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? {:tag :label :fn/text "Form"}))
      (select-option "Form" (btu/context-getx :form-title))
      (btu/scroll-and-click :export-applications-button)
      (btu/wait-for-downloads #"applications_.*\.csv")) ; report has time in it that is difficult to control

    (testing "check report CSV"
      (let [application (get-application-from-api (btu/context-getx :application-id))
            q (fn [s] (str "\"" s "\""))]
        (is (= ["\"Id\",\"External id\",\"Applicant\",\"Submitted\",\"State\",\"Resources\",\"description\""
                (str/join ","
                          [(:application/id application)
                           (q (:application/external-id application))
                           (q (get-in application [:application/applicant :name]))
                           (q (localize-time (get-in application [:application/first-submitted])))
                           (q "Applied")
                           (q "")
                           (q "Tämä on monimutkainen arvo skandein varusteltuna!")])]
               (->> #"applications_.*\.csv"
                    btu/downloaded-files
                    first
                    slurp
                    str/split-lines)))))))

(deftest test-organizations
  (test-helpers/create-user! {:userid "organization-owner1"
                              :name "Organization Owner 1"
                              :email "organization-owner1@example.com"
                              :organizations [{:organization/id "Default"}]})
  (test-helpers/create-user! {:userid "organization-owner2"
                              :name "Organization Owner 2"
                              :email "organization-owner2@example.com"
                              :organizations [{:organization/id "Default"}]})
  (test-helpers/create-organization! {:actor "owner"
                                      :organization/id (str "organization-owner2-dummy-organization-" (btu/get-seed))
                                      :organization/short-name {:en "dummy-en" :fi "dummy-fi" :sv "dummy-sv"}
                                      :organization/name {:en (str "dummy-organization-" (btu/get-seed) " en")
                                                          :fi (str "dummy-organization-" (btu/get-seed) " fi")
                                                          :sv (str "dummy-organization-" (btu/get-seed) " sv")}
                                      :organization/owners [{:userid "organization-owner2"}]})

  (btu/with-postmortem
    (login-as "owner")

    (btu/context-assoc! :organization-id (str "test-organizations org id " (btu/get-seed))
                        :organization-name (str "test-organizations org name " (btu/get-seed)))

    (testing "view all organizations"
      (go-to-admin "Organizations")
      (is (every? #(= "View\nModify" %)
                  (->> (slurp-table :organizations)
                       (keep (fn [row] (get row "commands")))))
          "owner can see all actions for all organizations"))

    (testing "view after creation"
      (create-organization)
      (is (btu/eventually-visible? :organization))
      (is (= {"Id" (btu/context-getx :organization-id)
              "Short name (FI)" "SNFI"
              "Short name (EN)" "SNEN"
              "Short name (SV)" "SNSV"
              "Title (EN)" (str (btu/context-getx :organization-name) " EN")
              "Title (FI)" (str (btu/context-getx :organization-name) " FI")
              "Title (SV)" (str (btu/context-getx :organization-name) " SV")
              "Owners" "Organization Owner 1 (organization-owner1@example.com)"
              "Name (FI)" "Review mail FI"
              "Name (SV)" "Review mail SV"
              "Name (EN)" "Review mail EN"
              "Email" "review.email@example.com"
              "Active" true}
             (slurp-fields :organization))))

    (testing "edit after creation"
      (is (btu/visible? :enable-toggle)) ; should be visible for owner
      (is (btu/visible? :archive-toggle)) ; should be visible for owner
      (btu/scroll-and-click {:css ".edit-organization"})
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? :short-name-en))
      (select-option "Owners" "Organization owner 2")
      (btu/clear :short-name-en)
      (btu/fill-human :short-name-en "SNEN2")
      (btu/clear :short-name-fi)
      (btu/fill-human :short-name-fi "SNFI2")
      (btu/clear :short-name-sv)
      (btu/fill-human :short-name-sv "SNSV2")
      (btu/scroll-and-click :save)
      (is (btu/eventually-visible? {:css ".alert-success"}))
      (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))

      (testing "view after editing"
        (is (btu/eventually-visible? :organization))
        (is (= {"Id" (btu/context-getx :organization-id)
                "Short name (FI)" "SNFI2"
                "Short name (EN)" "SNEN2"
                "Short name (SV)" "SNSV2"
                "Title (EN)" (str (btu/context-getx :organization-name) " EN")
                "Title (FI)" (str (btu/context-getx :organization-name) " FI")
                "Title (SV)" (str (btu/context-getx :organization-name) " SV")
                "Owners" "Organization Owner 1 (organization-owner1@example.com)\nOrganization Owner 2 (organization-owner2@example.com)"
                "Name (FI)" "Review mail FI"
                "Name (SV)" "Review mail SV"
                "Name (EN)" "Review mail EN"
                "Email" "review.email@example.com"
                "Active" true}
               (slurp-fields :organization)))))

    (testing "use after creation"
      (go-to-admin "Resources")
      (btu/wait-page-loaded)
      (btu/scroll-and-click :create-resource)
      (btu/wait-page-loaded)
      (is (btu/eventually-visible? :organization))
      (btu/fill-human :resid (str "resource for " (btu/context-getx :organization-name)))
      (select-option "Organization" (btu/context-getx :organization-name))
      (btu/scroll-and-click :save)
      (is (btu/eventually-visible? {:css ".alert-success"})))

    (testing "as organization owner"
      (logout)
      (login-as "organization-owner2")
      (go-to-admin "Organizations")

      (testing "list shows created organization"
        (is (btu/eventually-visible? :organizations))
        (let [orgs (slurp-rows :organizations)]
          (is (some #{{"short-name" "SNEN2"
                       "name" (str (btu/context-getx :organization-name) " EN")
                       "active" true
                       "commands" "View\nEdit"}}
                    orgs)
              "Organization owner cannot disable or archive organization")))

      (testing "view from list"
        (click-row-action [:organizations]
                          {:fn/text (str (btu/context-getx :organization-name) " EN")}
                          (select-button-by-label "View"))
        (btu/wait-page-loaded)
        (is (btu/eventually-visible? :organization))
        (is (= {"Id" (btu/context-getx :organization-id)
                "Short name (FI)" "SNFI2"
                "Short name (EN)" "SNEN2"
                "Short name (SV)" "SNSV2"
                "Title (EN)" (str (btu/context-getx :organization-name) " EN")
                "Title (FI)" (str (btu/context-getx :organization-name) " FI")
                "Title (SV)" (str (btu/context-getx :organization-name) " SV")
                "Owners" "Organization Owner 1 (organization-owner1@example.com)\nOrganization Owner 2 (organization-owner2@example.com)"
                "Name (FI)" "Review mail FI"
                "Name (SV)" "Review mail SV"
                "Name (EN)" "Review mail EN"
                "Email" "review.email@example.com"
                "Active" true}
               (slurp-fields :organization))))

      (testing "edit as organization owner 2"
        (is (not (btu/visible? :enable-toggle))) ; only visible to owner user
        (is (not (btu/visible? :archive-toggle))) ; only visible to owner user
        (btu/scroll-and-click {:css ".edit-organization"})
        (btu/wait-page-loaded)
        (is (btu/eventually-visible? :short-name-en))
        (btu/clear :short-name-en)
        (btu/fill-human :short-name-en "SNEN")
        (btu/clear :short-name-fi)
        (btu/fill-human :short-name-fi "SNFI")
        (btu/clear :short-name-sv)
        (btu/fill-human :short-name-sv "SNSV")
        (btu/scroll-and-click :save)
        (is (btu/eventually-visible? {:css ".alert-success"}))
        (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))

        (testing "view after editing"
          (is (btu/eventually-visible? :organization))
          (is (= {"Id" (btu/context-getx :organization-id)
                  "Short name (FI)" "SNFI"
                  "Short name (EN)" "SNEN"
                  "Short name (SV)" "SNSV"
                  "Title (EN)" (str (btu/context-getx :organization-name) " EN")
                  "Title (FI)" (str (btu/context-getx :organization-name) " FI")
                  "Title (SV)" (str (btu/context-getx :organization-name) " SV")
                  "Owners" "Organization Owner 1 (organization-owner1@example.com)\nOrganization Owner 2 (organization-owner2@example.com)"
                  "Name (FI)" "Review mail FI"
                  "Name (SV)" "Review mail SV"
                  "Name (EN)" "Review mail EN"
                  "Email" "review.email@example.com"
                  "Active" true}
                 (slurp-fields :organization))))
        (testing "edit again, remove self as organization owner"
          (btu/scroll-and-click {:css ".edit-organization"})
          (btu/wait-page-loaded)
          (is (btu/eventually-visible? :short-name-en))

          (remove-option "Owners (optional)" "Organization Owner 2")
          (btu/scroll-and-click :save)
          (btu/wait-page-loaded)
          (is (btu/eventually-visible? {:css ".alert-success"}))
          (is (str/includes? (btu/get-element-text {:css ".alert-success"}) "Success"))

          (testing "view after editing, organization owner 2 is no longer in organization owners"
            (is (btu/eventually-visible? :organization))
            (is (= {"Id" (btu/context-getx :organization-id)
                    "Short name (FI)" "SNFI"
                    "Short name (EN)" "SNEN"
                    "Short name (SV)" "SNSV"
                    "Title (EN)" (str (btu/context-getx :organization-name) " EN")
                    "Title (FI)" (str (btu/context-getx :organization-name) " FI")
                    "Title (SV)" (str (btu/context-getx :organization-name) " SV")
                    "Owners" "Organization Owner 1 (organization-owner1@example.com)"
                    "Name (FI)" "Review mail FI"
                    "Name (SV)" "Review mail SV"
                    "Name (EN)" "Review mail EN"
                    "Email" "review.email@example.com"
                    "Active" true}
                   (slurp-fields :organization)))
            (is (not (btu/visible? {:css ".edit-organization"})))

            (testing "organization list and own organizations"
              (go-to-admin "Organizations")

              (is (= nil
                     (->> (slurp-table :organizations)
                          (some #(when (= "SNEN" (get % "short-name"))
                                   (get % "commands")))))
                  "by default you can see only own organization and this is not anymore")

              ;; toggle other organizations to view
              (btu/scroll-and-click {:fn/text "Own organization only"})

              (btu/wait-visible [:organizations {:fn/text "SNEN"}])

              (is (= "View"
                     (->> (slurp-table :organizations)
                          (some #(when (= "SNEN" (get % "short-name"))
                                   (get % "commands")))))
                  "organization actions should not be visible for non organization owner")
              (testing "edit button is not visible when not organization owner"
                (click-row-action [:organizations]
                                  {:fn/text (str (btu/context-getx :organization-name) " EN")}
                                  (select-button-by-label "View"))
                (btu/wait-page-loaded)
                (is (btu/eventually-visible? :back))
                (is (not (btu/visible? :edit)))))))))))

(deftest test-small-navbar
  (testing "create a test application with the API to have another page to navigate to"
    (btu/context-assoc! :form-id (test-helpers/create-form! {:form/fields [{:field/title {:en "description" :fi "kuvaus" :sv "rubrik"}
                                                                            :field/optional false
                                                                            :field/type :description}]}))
    (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:form-id (btu/context-getx :form-id)}))
    (btu/context-assoc! :application-id (test-helpers/create-draft! "alice"
                                                                    [(btu/context-getx :catalogue-id)]
                                                                    "test-small-navbar"))
    (test-helpers/command! {:type :application.command/submit
                            :application-id (btu/context-getx :application-id)
                            :actor "alice"}))
  (btu/with-postmortem
    (login-as "alice")
    (go-to-catalogue)
    (btu/set-window-rect {:width 400 :height 600}) ; small enough for mobile
    (btu/wait-invisible :small-navbar)
    (btu/scroll-and-click {:css ".navbar-toggler"})
    (is (btu/eventually-visible? :small-navbar))
    (btu/screenshot "small-navbar")
    (btu/gather-axe-results "small-navbar")
    (btu/scroll-and-click [:small-navbar {:tag :a :fn/text "Applications"}])
    (btu/wait-invisible :small-navbar) ; menu should be hidden
    (wait-page-title "Applications – REMS")
    (btu/scroll-and-click {:css ".navbar-toggler"})
    (btu/scroll-and-click [:small-navbar {:tag :button :fn/text "Suomi"}])
    (btu/wait-invisible :small-navbar) ; menu should be hidden
    (wait-page-title "Hakemukset – REMS")
    (rems.db.user-settings/delete-user-settings! "alice"))) ; clear language settings

(defn slurp-categories-by-title []
  (->> (map #(get % "title") (slurp-rows :categories))
       (filter some?)))

(deftest test-categories
  (btu/with-postmortem
    (login-as "owner")
    (go-to-categories)

    (btu/context-assoc! :category-name (str "test-categories category " (btu/get-seed)))

    (create-category)

    (testing "edit category"
      (btu/scroll-and-click :back)
      (is (btu/eventually-visible? :categories))
      (click-row-action [:categories]
                        {:fn/text (btu/context-getx :category-name)}
                        (select-button-by-label "View"))
      (btu/scroll-and-click {:css ".edit-category"})
      (btu/wait-visible :title-en)
      (btu/clear :title-en)
      (btu/fill-human :title-en (str (btu/context-getx :category-name) " Edited"))
      (btu/scroll-and-click :save)

      (testing "after edit"
        (is (btu/eventually-visible? :category))
        (is (= {"Title (EN)" (str (btu/context-getx :category-name) " Edited")
                "Title (FI)" (str (btu/context-getx :category-name) " (FI)")
                "Title (SV)" (str (btu/context-getx :category-name) " (SV)")
                "Description (EN)" "Description (EN)"
                "Description (FI)" "Description (FI)"
                "Description (SV)" "Description (SV)"
                "Display order" "1"
                "Subcategories" ""}
               (slurp-fields :category)))))

    (testing "shows error on updating ancestor category as child"
      (btu/scroll-and-click :back)

      (testing "create ancestor category"
        (btu/scroll-and-click :create-category)
        (is (btu/eventually-visible? :create-category))
        (fill-category-fields {:title (str (btu/context-getx :category-name) " Ancestor")
                               :description "Description"
                               :display-order 2
                               :categories [(str (btu/context-getx :category-name) " Edited")]})
        (btu/scroll-and-click :save)

        (testing "after create"
          (is (btu/eventually-visible? :category))
          (is (= {"Title (EN)" (str (btu/context-getx :category-name) " Ancestor")
                  "Title (FI)" (str (btu/context-getx :category-name) " Ancestor (FI)")
                  "Title (SV)" (str (btu/context-getx :category-name) " Ancestor (SV)")
                  "Description (EN)" "Description (EN)"
                  "Description (FI)" "Description (FI)"
                  "Description (SV)" "Description (SV)"
                  "Display order" "2"
                  "Subcategories" (str (btu/context-getx :category-name) " Edited")}
                 (slurp-fields :category)))))

      (btu/scroll-and-click :back)
      (is (btu/eventually-visible? :categories))
      (click-row-action [:categories]
                        {:fn/text (str (btu/context-getx :category-name) " Edited")}
                        (select-button-by-label "View"))
      (btu/scroll-and-click {:css ".edit-category"})
      (btu/wait-visible :categories-dropdown)
      (select-option "Subcategories" (str (btu/context-getx :category-name) " Ancestor"))
      (btu/scroll-and-click :save)
      (btu/wait-visible {:css "#flash-message-top"})
      (is (= ["Save: Failed"
              "Cannot set category as subcategory, because it would create a loop"
              (str "Category: " (btu/context-getx :category-name) " Ancestor")]
             (-> (btu/get-element-text-el (btu/query {:css "#flash-message-top"}))
                 (str/split-lines))))

      (testing "shows dependency error on delete category"
        (btu/scroll-and-click :cancel)
        (btu/scroll-and-click :delete)
        (btu/wait-has-alert)
        (btu/accept-alert)
        (btu/wait-for-idle 500)
        (is (btu/eventually-visible? {:css "#flash-message-top"}))

        (is (= ["Delete: Failed"
                "It is in use by:"
                (str "Category: " (btu/context-getx :category-name) " Ancestor")]
               (-> (btu/get-element-text-el (btu/query {:css "#flash-message-top"}))
                   (str/split-lines))))))

    (testing "delete category"
      (testing "should contain created categories before delete"
        (go-to-categories)
        (is (btu/eventually-visible? :categories))
        (is (= #{(str (btu/context-getx :category-name) " Edited") (str (btu/context-getx :category-name) " Ancestor")}
               (->> (set (slurp-categories-by-title))
                    (set/intersection #{(str (btu/context-getx :category-name) " Edited") (str (btu/context-getx :category-name) " Ancestor")})))))

      (click-row-action [:categories]
                        {:fn/text (str (btu/context-getx :category-name) " Ancestor")}
                        (select-button-by-label "View"))
      (btu/scroll-and-click :delete)
      (btu/wait-has-alert)
      (btu/accept-alert)

      (is (btu/eventually-visible? :categories))
      (is (= #{(str (btu/context-getx :category-name) " Edited")}
             (->> (set (slurp-categories-by-title))
                  (set/intersection #{(str (btu/context-getx :category-name) " Edited") (str (btu/context-getx :category-name) " Ancestor")})))))))

(deftest test-catalogue-tree
  (btu/context-assoc! :category-name (str "Catalogue tree test parent category " (btu/get-seed) " (EN)"))
  (btu/context-assoc! :category-id (test-helpers/create-category! {:category/title {:en (btu/context-getx :category-name)
                                                                                    :fi (str "Catalogue tree test parent category " (btu/get-seed) " (FI)")
                                                                                    :sv (str "Catalogue tree test parent category " (btu/get-seed) " (SV)")}}))
  (btu/context-assoc! :root-category-name (str "Catalogue tree test root category " (btu/get-seed) " (EN)"))
  (btu/context-assoc! :root-category-id (test-helpers/create-category! {:category/title {:en (btu/context-getx :root-category-name)
                                                                                         :fi (str "Catalogue tree test root category " (btu/get-seed) " (FI)")
                                                                                         :sv (str "Catalogue tree test root category " (btu/get-seed) " (SV)")}
                                                                        :category/children [{:category/id (btu/context-getx :category-id)}]}))
  (btu/context-assoc! :catalogue-item-name (str "Catalogue tree test item " (btu/get-seed) " (EN)"))
  (btu/context-assoc! :catalogue-id (test-helpers/create-catalogue-item! {:enabled false
                                                                          :title {:en (btu/context-getx :catalogue-item-name)
                                                                                  :fi (str "Catalogue tree test item " (btu/get-seed) " (FI)")
                                                                                  :sv (str "Catalogue tree test item " (btu/get-seed) " (SV)")}
                                                                          :categories [{:category/id (btu/context-getx :category-id)}]}))

  (btu/with-postmortem
    (login-as "alice")
    (testing "catalogue tree"
      (btu/screenshot "before-opening")

      (is (nil? (some #{{"name bg-depth-2" (btu/context-getx :catalogue-item-name) "commands bg-depth-2" "More info\nOpens in a new window\nAdd to cart"}}
                      (slurp-rows :catalogue-tree)))
          "can't see item yet")

      (is (nil? (some #{{"name bg-depth-1" (str (btu/context-getx :category-name) "\nCategory description")}}
                      (slurp-rows :catalogue-tree)))
          "can't see category either because it's empty")

      (is (nil? (some #{{"name bg-depth-0" (str (btu/context-getx :root-category-name) "\nCategory description")}}
                      (slurp-rows :catalogue-tree)))
          "can't see root category either because it's empty")

      (with-user "owner"
        (rems.service.catalogue/set-catalogue-item-enabled! {:id (btu/context-getx :catalogue-id) :enabled true}))

      ;; must reload to see
      (btu/reload)
      (wait-page-title "Catalogue – REMS")
      (btu/wait-page-loaded)

      (btu/screenshot "after-reloading")

      (btu/scroll-and-click [:catalogue-tree {:fn/text (btu/context-getx :root-category-name)}])

      (btu/screenshot "after-opening-root-category")

      (btu/scroll-and-click [:catalogue-tree {:fn/text (btu/context-getx :category-name)}])

      (btu/screenshot "after-opening-category")

      (is (some #{{"name bg-depth-2" (btu/context-getx :catalogue-item-name) "commands bg-depth-2" "More info\nOpens in a new window\nAdd to cart"}}
                (slurp-rows :catalogue-tree))
          "can open the category and see the item")

      (btu/gather-axe-results "after-opening-category")

      (click-row-action [:catalogue-tree] {:fn/text (btu/context-getx :catalogue-item-name)} {:css ".add-to-cart"})

      (btu/screenshot "after-adding-to-cart")

      (is (= [{"title" (btu/context-getx :catalogue-item-name) "commands" "Remove from cart\nApply"}]
             (slurp-cart)))

      (btu/scroll-and-click [:catalogue-tree {:fn/text (btu/context-getx :category-name)}])

      (btu/screenshot "after-closing")

      (is (nil? (some #{{"name bg-depth-2" (btu/context-getx :catalogue-item-name) "commands bg-depth-2" "More info\nOpens in a new window\nRemove from cart"}}
                      (slurp-rows :catalogue-tree)))
          "can't see item anymore because it's hidden again"))))

(deftest test-licenses
  (btu/with-postmortem
    (login-as "owner")
    (testing "create licenses with different license types"
      (testing "external link"
        (with-change-language :en
          (go-to-admin "Licenses")
          (btu/scroll-and-click :create-license)
          (btu/screenshot "before-filling-external-links-en")
          (wait-page-title "Create license – REMS")
          (select-option "Organization" "NBN")
          (fill-license-fields {:title "E2E license with external links"
                                :external-links {:en "http://www.google.com"
                                                 :fi "http://www.google.fi"}})
          ;; test save button not active
          (btu/screenshot "saving-disabled-external-links-en")
          (is (btu/disabled? :save))
          (fill-license-fields {:external-links {:sv "http://www.google.sv"}})
          (is (not (btu/disabled? :save)))
          (btu/scroll-and-click :save)
          (btu/screenshot "after-saving-external-links-en")
          (wait-page-title "License – REMS")
          (is (= {"Organization" "NBN"
                  "Title (EN)" "E2E license with external links (EN)"
                  "Title (FI)" "E2E license with external links (FI)"
                  "Title (SV)" "E2E license with external links (SV)"
                  "Type" "link"
                  "External link (EN)" "http://www.google.com \nOpens in a new window"
                  "External link (FI)" "http://www.google.fi \nOpens in a new window"
                  "External link (SV)" "http://www.google.sv \nOpens in a new window"
                  "Active" true}
                 (slurp-fields :license)))))
      (testing "inline text"
        (go-to-admin "Licenses")
        (with-change-language :fi
          (wait-page-title "Lisenssit – REMS")
          (btu/scroll-and-click :create-license)
          (btu/screenshot "before-filling-inline-text-fi")
          (wait-page-title "Uusi lisenssi – REMS")
          (select-option "Organisaatio" "NBN")
          (fill-license-fields {:inline-text "Inline text lorem ipsum"})
          (btu/screenshot "saving-disabled-inline-text-fi")
          (is (btu/disabled? :save))
          (fill-license-fields {:title "E2E license with inline text"})
          (is (not (btu/disabled? :save)))
          (btu/scroll-and-click :save)
          (btu/screenshot "after-saving-inline-text-fi")
          (wait-page-title "Lisenssi – REMS")
          (is (= {"Organisaatio" "NBN"
                  "Nimi (EN)" "E2E license with inline text (EN)"
                  "Nimi (FI)" "E2E license with inline text (FI)"
                  "Nimi (SV)" "E2E license with inline text (SV)"
                  "Tyyppi" "text"
                  "Lisenssin teksti (EN)" "Inline text lorem ipsum (EN)"
                  "Lisenssin teksti (FI)" "Inline text lorem ipsum (FI)"
                  "Lisenssin teksti (SV)" "Inline text lorem ipsum (SV)"
                  "Aktiivinen" true}
                 (slurp-fields :license)))))
      (testing "attachment"
        (go-to-admin "Licenses")
        (with-change-language :sv
          (wait-page-title "Licenser – REMS")
          (btu/scroll-and-click :create-license)
          (btu/screenshot "before-filling-attachments-sv")
          (wait-page-title "Ny licens – REMS")
          (select-option "Organisation" "NBN")

          (testing "uploading oversized attachment should display error"
            (btu/with-client-config {:attachment-max-size 900}
              (btu/scroll-and-click :licensetype-attachment)
              (is (btu/eventually-exists? :upload-license-button-fi-input))
              (btu/upload-file :upload-license-button-fi-input "resources/public/img/rems_logo_fi.png")
              (is (btu/eventually-visible? :status-failed))
              (is (= ["Spara bilaga: Misslyckades"
                      "Bilagan är för stort."
                      "rems_logo_fi.png 10.34 KB"
                      "Maximal storlek på bilaga: 0.9 KB."]
                     (get-error-summary :top)))))

          (fill-license-fields {:title "E2E license with attachments"
                                :attachments true
                                :attachment-load-text "Ladda ner fil\n"})
          (btu/scroll-and-click :save)
          (btu/screenshot "after-saving-attachments-sv")
          (wait-page-title "Licens – REMS")
          (is (= {"Organisation" "NBN"
                  "Namn (EN)" "E2E license with attachments (EN)"
                  "Namn (FI)" "E2E license with attachments (FI)"
                  "Namn (SV)" "E2E license with attachments (SV)"
                  "Typ" "attachment"
                  "Bilaga (EN)" "Ladda ner fil\nE2E license with attachments (EN)"
                  "Bilaga (FI)" "Ladda ner fil\nE2E license with attachments (FI)"
                  "Bilaga (SV)" "Ladda ner fil\nE2E license with attachments (SV)"
                  "Aktiv" true}
                 (slurp-fields :license))))))
    (testing "edit buttons are not visible when not organization owner"
      (with-change-language :en
        (test-helpers/create-license! {:license/title {:en "License-EN"
                                                       :fi "License-FI"
                                                       :sv "License-SV"}
                                       :license/text {:en "License text EN"
                                                      :fi "License text FI"
                                                      :sv "License text SV"}})
        (logout)
        (login-as "organization-owner2")
        (go-to-admin "Licenses")
        (btu/wait-visible [:licenses {:fn/text "E2E license with external links (EN)"}])
        (is (not (btu/visible? [:licenses {:fn/text "License-EN"}])))
        (btu/scroll-and-click {:fn/text "Own organization only"})
        (btu/wait-visible [:licenses {:fn/text "License-EN"}])
        (is (= "View"
               (->> (slurp-table :licenses)
                    (some #(when (= "Default" (get % "organization"))
                             (get % "commands"))))))
        (click-row-action [:licenses]
                          {:fn/text "Default"}
                          (select-button-by-label "View"))
        (is (btu/eventually-visible? :back))
        (is (not (btu/visible? :disable)))
        (is (not (btu/visible? :archive)))))

    (testing "adding licenses to application"
      (logout)
      (login-as "handler")
      (go-to-actions)
      (btu/scroll-and-click {:fn/text "View"})
      (btu/scroll-and-click {:fn/text "Add terms of use"})

      (is (btu/dropdown-contains-value :add-licenses-dropdown "E2E license with external links (EN)"))

      (select-option "Add terms of use" "E2E license with external links (EN)")
      (btu/scroll-and-click :add-licenses))

    (testing "added licenses are no longer visible in dropdown"
      (btu/scroll-and-click {:fn/text "Add terms of use"})
      (is (not (btu/dropdown-contains-value :add-licenses-dropdown "E2E license with external links (EN)"))))))

(deftest test-extra-pages
  (btu/with-postmortem
    (testing "without login"
      (btu/go (btu/get-server-url))

      (testing "extra page in menu"
        (is (btu/eventually-visible? [:big-navbar {:tag :a :fn/has-text "About"}]))
        (btu/scroll-and-click [:big-navbar {:tag :a :fn/has-text "About"}])
        (wait-page-title "About – REMS")
        (is (btu/eventually-visible? {:css ".document" :fn/has-text "This is a dummy About page for REMS."})))

      (testing "extra page in footer"
        (is (btu/eventually-visible? [{:css ".footer"} {:tag :a :fn/has-text "Footer"}]))
        (btu/scroll-and-click [{:css ".footer"} {:tag :a :fn/has-text "Footer"}])
        (wait-page-title "Footer – REMS")
        (is (btu/eventually-visible? {:css ".document" :fn/has-text "This is a dummy footer page for REMS."})))

      (testing "extra page in link"
        (is (not (btu/visible? [:big-navbar {:tag :a :fn/has-text "Link"}])))
        (is (not (btu/visible? [{:css ".footer"} {:tag :a :fn/has-text "Link"}])))
        (btu/go (str (btu/get-server-url) "extra-pages/link"))
        (wait-page-title "Link – REMS")
        (is (btu/eventually-visible? {:css ".document" :fn/has-text "This is a dummy extra page for REMS that can only be shown with a direct link."}))))

    (testing "localizations"
      (btu/go (btu/get-server-url))

      (testing "fi"
        (change-language :fi)

        (testing "markdown content"
          (is (btu/eventually-visible? [{:css ".footer"} {:tag :a :fn/has-text "Footer"}]))
          (btu/scroll-and-click [{:css ".footer"} {:tag :a :fn/has-text "Footer"}])
          (wait-page-title "Footer – REMS")
          (is (btu/eventually-visible? {:css ".document" :fn/has-text "Tämä on REMSin footer sivun tynkä."})))

        (testing "link content"
          (testing "roles"
            (is (not (btu/visible? [:big-navbar {:tag :a :fn/has-text "Esimerkki"}])))
            (login-as "alice")
            (is (btu/eventually-visible? [:big-navbar {:tag :a :fn/has-text "Esimerkki"}]))
            (is (= "https://example.org/fi" (btu/get-element-attr [:big-navbar {:tag :a :fn/has-text "Esimerkki"}] :href)))
            (logout)
            (is (btu/eventually-invisible? [:big-navbar {:tag :a :fn/has-text "Esimerkki"}]))))

        (testing "mixed markdown content"
          (btu/go (str (btu/get-server-url) "extra-pages/mixed"))
          ;; mixed page has disabled heading config, so document title and header are different
          (is (btu/eventually-visible? {:tag :h1 :fn/text "Tämä otsikko on Markdown-tiedostosta"}))
          (is (= "Mixed – REMS" (btu/get-title)))
          (is (btu/eventually-visible? {:css ".document" :fn/has-text "Tämä on REMSin info-sivun tynkä, jossa muilla kielillä käytetään linkkiä."}))))

      (testing "fallback"
        (btu/go (btu/get-server-url))

        (testing "en"
          (change-language :en)

          (testing "markdown content"
            (is (btu/eventually-visible? [{:css ".footer"} {:tag :a :fn/has-text "Footer"}]))
            (btu/scroll-and-click [{:css ".footer"} {:tag :a :fn/has-text "Footer"}])
            (wait-page-title "Footer – REMS")
            (is (btu/eventually-visible? {:css ".document" :fn/has-text "This is a dummy footer page for REMS."})))

          (testing "link content"
            (testing "roles"
              (is (not (btu/visible? [:big-navbar {:tag :a :fn/has-text "Example"}])))
              (login-as "elsa")
              (is (btu/eventually-visible? [:big-navbar {:tag :a :fn/has-text "Example"}]))
              (is (= "https://example.org/" (btu/get-element-attr [:big-navbar {:tag :a :fn/has-text "Example"}] :href)))
              (logout)
              (is (btu/eventually-invisible? [:big-navbar {:tag :a :fn/has-text "Example"}]))))

          (testing "mixed link content"
            (btu/go (str (btu/get-server-url) "extra-pages/mixed"))
            ;; no header, only default translation in document title
            (is (not (btu/visible? {:tag :h1})))
            (is (= "Mixed – REMS" (btu/get-title)))
            (is (btu/eventually-visible? {:tag :a :fn/has-text "https://example.org/en/mixed"}))))

        (btu/go (btu/get-server-url))

        (testing "sv"
          (change-language :sv)

          (testing "mixed missing content"
            (btu/go (str (btu/get-server-url) "extra-pages/mixed"))
            (wait-page-title "Sidan hittades inte – REMS")
            (is (btu/eventually-visible? {:tag :p :fn/has-text "Denna sida hittades inte."})))))

      (change-language :en)
      (rems.db.user-settings/delete-user-settings! "alice")
      (rems.db.user-settings/delete-user-settings! "elsa")))) ; clear language settings


(deftest test-hooks
  (btu/with-postmortem
    (testing "install navigation hook via extra scripts"
      (try
        (with-redefs [rems.config/env (assoc rems.config/env
                                             :extra-scripts {:root "./" :files ["/test-data/extra-scripts/hooks.js"]})]
          (restart-handler!)

          (btu/with-postmortem
            (login-as "owner")

            (testing "navigation shows up in hooks"
              (go-to-admin "Workflows")
              (is (= ["/administration/workflows"]
                     (take-last 1 (btu/js-execute "return window.test_navigations;"))))
              (go-to-catalogue)
              (is (= ["/administration/workflows"
                      "/catalogue"]
                     (take-last 2 (btu/js-execute "return window.test_navigations;")))))))
        (finally
          (restart-handler!)
          (logout)
          (btu/reload))))

    (testing "install navigation hook via console"
      (login-as "owner")

      ;; XXX: could test all the hook types and in more places

      (testing "navigation shows up in hooks"
        ;; install navigation hook
        (btu/js-execute "window.test_navigations = [];
                         window.rems_hooks = {};
                         window.rems_hooks.navigate = (url) => test_navigations.push(url);")


        (go-to-admin "Workflows")
        (is (= ["/administration/workflows"]
               (btu/js-execute "return window.test_navigations;")))
        (go-to-catalogue)
        (is (= ["/administration/workflows"
                "/catalogue"]
               (btu/js-execute "return window.test_navigations;")))))))

(defn get-long-poll [application-id userid client-id]
  (api-response :get
                "/api/subscriptions/long-poll"
                nil
                test-data/+test-api-key+
                userid
                {:application-id application-id
                 :client-id client-id}))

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

(defn- get-client-id [userid]
  (getx {"frank" (btu/context-getx :frank-client-id)
         "alice" (btu/context-getx :alice-client-id)}
        userid))

(defn- poll-as [userid]
  (read-ok-body (get-long-poll (btu/context-getx :application-id)
                               userid
                               (get-client-id userid))))

(defn- take-focus [userid form-id field-id]
  (is (= {:success true}
         (read-ok-body (post-focus (btu/context-getx :application-id)
                                   userid
                                   (get-client-id userid)
                                   form-id
                                   field-id)))))

(defn- release-focus [userid]
  (is (= {:success true}
         (read-ok-body (post-focus (btu/context-getx :application-id)
                                   userid
                                   (get-client-id userid)
                                   nil
                                   nil)))))

(defn- poll-until-consumed
  "Poll `userid`'s message queue until it's fully consumed (server responds with `all-quiet`)"
  [userid]
  (into []
        (halt-when (comp #{"all-quiet"} :status)
                   (fn [messages _all-quiet]
                     (Thread/sleep 100)
                     messages))
        (repeatedly #(poll-as userid))))

(defn- last-app-event-field-value [& field-ids]
  (->> (rems.db.applications/get-application (btu/context-getx :application-id))
       :application/events
       last
       :application/field-values
       (filterv (comp (into #{} field-ids) :field))))

(deftest test-multiplayer
  (reset! rems.subscriptions/subscribers-a nil) ; for development, reset any clients before running the tests
  (btu/context-assoc! :form-id
                      (test-data/create-all-field-types-example-form!
                       "owner"
                       {:organization/id "nbn"}
                       "Example form with all field types" {:en "Example form with all field types"
                                                            :fi "Esimerkkilomake kaikin kenttätyypein"
                                                            :sv "Exempelblankett med alla fälttyper"}))
  (btu/context-assoc! :application-id
                      (test-helpers/create-application! {:actor "alice"
                                                         :catalogue-item-ids [(test-helpers/create-catalogue-item!
                                                                               {:form-id (btu/context-getx :form-id)
                                                                                :organization {:organization/id "nbn"}})]}))
  (let [frank (get test-users/+fake-user-data+ "frank")]
    (test-helpers/create-user! frank)
    (test-helpers/invite-and-accept-member! {:actor "alice"
                                             :application-id (btu/context-getx :application-id)
                                             :member frank}))
  (login-as "alice")
  (go-to-application (btu/context-getx :application-id))
  (btu/wait-page-loaded)
  (is (btu/eventually-visible? {:fn/has-string "Frank Roleless joined to the application."}))
  (btu/context-assoc! :alice-client-id (->> (rems.subscriptions/get-application-subscribed-clients (btu/context-getx :application-id))
                                            (filter (comp #{"alice"} :userid :user))
                                            (some :client-id)))
  (btu/context-assoc! :frank-client-id (random-uuid))

  (testing "when Alice is editing"
    (testing "Frank inits client"
      (is (match? [{:client-id (btu/context-getx :alice-client-id)}]
                  (rems.subscriptions/get-application-subscribed-clients (btu/context-getx :application-id)))
          "only alice has a client right now")
      (is (match? [{:status "updated"
                    :user-id "frank"
                    :client-id (str (btu/context-getx :frank-client-id))
                    :application-update {:application-id (btu/context-getx :application-id)
                                         :clients (m/in-any-order [{:user {:userid "alice"}}
                                                                   {:user {:userid "frank"}}])}}]
                  (poll-until-consumed "frank"))
          "instantiates frank's client on first poll request")
      (is (match? [{:client-id (btu/context-getx :alice-client-id)}
                   {:client-id (btu/context-getx :frank-client-id)}]
                  (rems.subscriptions/get-application-subscribed-clients (btu/context-getx :application-id)))))

    (testing "frank can see what alice is doing"
      (btu/mouse-click-on [(keyword (get-form-field-id "Application title field"))])
      (Thread/sleep 200)
      (btu/context-assoc-element-text!
       (fill-form-field "Application title field" "This is Alice.") :application-title-field)
      (btu/scroll-and-click :save)
      (is (match? [;; alice took focus of fld2
                   {:status "updated"
                    :application-update {:clients [{:client-id (str (btu/context-getx :alice-client-id))
                                                    :form-id (btu/context-getx :form-id)
                                                    :field-id "fld2"}
                                                   {:client-id (str (btu/context-getx :frank-client-id))}]}}
                   ;; message contains field values
                   {:status "updated"
                    :application-update {:clients [{:client-id (str (btu/context-getx :alice-client-id))
                                                    :form-id (btu/context-getx :form-id)
                                                    :field-id "fld2"}
                                                   {:client-id (str (btu/context-getx :frank-client-id))}]
                                         :field-values (m/via second {:form (btu/context-getx :form-id)
                                                                      :field "fld2"
                                                                      :value (btu/context-getx :application-title-field)})}}
                   ;; alice released focus
                   {:status "updated"
                    :application-update {:clients [{:client-id (str (btu/context-getx :alice-client-id))
                                                    :form-id m/absent
                                                    :field-id m/absent}
                                                   {:client-id (str (btu/context-getx :frank-client-id))}]}}]
                  (poll-until-consumed "frank")))))

  (testing "when frank is editing"
    (take-focus "frank" (btu/context-getx :form-id) "fld3")

    (testing "alice gets notified"
      (is (btu/eventually-visible? :subscribed-client-names)
          "can see frank's client")
      (is (= "Alice Applicant, Frank Roleless"
             (btu/get-element-text :subscribed-client-names)))
      (btu/wait-disabled (keyword (get-form-field-id "Text field")))
      (is (= "true" (btu/get-element-attr (keyword (get-form-field-id "Text field")) :readonly))
          "field is read-only for alice")
      (btu/wait-visible {:id (keyword (str (get-form-field-id "Text field") "-other-editor-info"))})
      (is (= "Frank Roleless is editing"
             (btu/get-element-text {:id (keyword (str (get-form-field-id "Text field") "-other-editor-info"))}))
          "alice can see frank focused on the field"))

    (testing "alice can see what frank typed"
      (with-redefs [rems.config/env (assoc rems.config/env :member-created-permissions [:application.command/accept-licenses
                                                                                        :application.command/copy-as-new
                                                                                        :application.command/save-draft])]
        (test-helpers/fill-form-field-values! {:actor "frank"
                                               :application-id (btu/context-getx :application-id)
                                               :field-values [{:form (btu/context-getx :form-id)
                                                               :field "fld3"
                                                               :value "this is frank."}]}))
      (is (= "this is frank."
             (btu/get-element-value (keyword (get-form-field-id "Text field")))))
      (is (match? [{:value (btu/context-getx :application-title-field)}
                   {:value "this is frank."}]
                  (last-app-event-field-value "fld2" "fld3"))))

    (testing "alice can see when frank is done"
      (release-focus "frank")
      (btu/wait-invisible {:id (keyword (str (get-form-field-id "Text field") "-other-editor-info"))})
      (btu/wait-enabled (keyword (get-form-field-id "Text field")))
      (is (nil? (btu/get-element-attr (keyword (get-form-field-id "Text field")) :readonly)))))

  (testing "when alice's queue overflows"
    (let [text-field-id (keyword (get-form-field-id "Text field"))
          long-poll-for-real rems.subscriptions/long-poll
          alice-polls-paused (promise)
          alice-poll-results (atom [])]
      (with-redefs [rems.subscriptions/long-poll (fn [client-id user-id application-id]
                                                   ;; If it's alice, hold her up until frank has filled her queue
                                                   (when (= "alice" user-id)
                                                     (deref alice-polls-paused 60000 nil))
                                                   (let [result (long-poll-for-real client-id user-id application-id)]
                                                     ;; record what's sent back to alice's browser
                                                     (when (= "alice" user-id)
                                                       (swap! alice-poll-results conj result))
                                                     result))
                    rems.config/env (assoc rems.config/env :multi-user-editing-queue-capacity 10)]
        ;; Let alice's browser-initiated poll finish, so that her next poll gets delayed
        (Thread/sleep (* 1000 (inc (:multi-user-editing-poll-timeout-s rems.config/env))))

        (testing "alice has an unsaved edit"
          (clear-form-field "Application title field")
          (-> (fill-form-field "Application title field" "Alice's unsaved title") (btu/context-assoc-element-text! :title-field-id))
          (is (= (btu/context-getx :title-field-id)
                 (btu/get-element-value (keyword (get-form-field-id "Application title field"))))))

        (testing "frank saves more drafts than alice's queue can hold"
          (with-redefs [rems.config/env (assoc rems.config/env :member-created-permissions [:application.command/accept-licenses
                                                                                            :application.command/copy-as-new
                                                                                            :application.command/save-draft])]
            (dotimes [i 12] ; go two updates past queue capacity
              (test-helpers/fill-form-field-values! {:actor "frank"
                                                     :application-id (btu/context-getx :application-id)
                                                     :field-values [{:form (btu/context-getx :form-id)
                                                                     :field "fld2"
                                                                     :value "frank was here"}
                                                                    {:form (btu/context-getx :form-id)
                                                                     :field "fld3"
                                                                     :value (str "frank " (inc i))}]})))
          (is (match? [{:field "fld2" :value "frank was here"}
                       {:field "fld3" :value "frank 12"}]
                      (last-app-event-field-value "fld2" "fld3"))
              "last draft frank saved")
          (is (match? {(btu/context-getx :alice-client-id) [{:application-update {:full-reload true}}]}
                      (test-helpers/snapshot-subscription-queues))
              "alice's queue overflowed, and holds only the reload request")
          (deliver alice-polls-paused true) ; let alice's requests through again
          (btu/wait-predicate #(seq @alice-poll-results)) ; wait until alice gets the held-up response back from the server
          (is (match? {:status :updated
                       :application-update {:full-reload true}}
                      (first @alice-poll-results))
              "alice's browser is told to reload the application"))

        (testing "when alice's form gets reloaded"
          (btu/wait-predicate #(= "frank 12" (btu/get-element-value text-field-id))
                              (fn [] {:text-field (btu/get-element-value text-field-id)
                                      :alice-poll-results @alice-poll-results}))
          (is (= "frank 12" (btu/get-element-value text-field-id))
              "alice sees frank's latest update")
          (is (= (btu/context-getx :title-field-id) (btu/get-element-value (keyword (get-form-field-id "Application title field"))))
              "alice's unsaved edit is kept")))

      (testing "alice saves the merged form"
        (let [saved-values #(mapv (juxt :field :value) (last-app-event-field-value "fld2" "fld3"))
              expected [["fld2" (btu/context-getx :title-field-id)]
                        ["fld3" "frank 12"]]]
          (btu/scroll-and-click :save)
          ;; todo, test the rest of the fields so this can wait on the success message like in other tests
          (btu/wait-predicate #(= expected (saved-values))
                              (fn [] {:saved-values (saved-values)}))
          (is (= expected (saved-values))
              "saved draft has alice's title and frank's latest update"))))))

(comment
  (rems.subscriptions/get-application-subscribed-clients (btu/context-getx :application-id))

  ; expire clients
  (with-redefs [rems.config/env (assoc rems.config/env :multi-user-editing-client-timeout "PT1s")]
    (#'rems.subscriptions/application-subscribers-timeout!)))
