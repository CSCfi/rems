(ns rems.common.application-intro
  "Resolves the intro text shown at the top of the application page from the
  `:application-intro` config.

  Two config shapes are supported.

  One intro for every application, keyed by language:

    {:en [:div.intro [:p \"...\"]]}

  An intro per resource, with a default and named intros that resources can share:

    {:default   {:en [:div.intro [:p \"Used for resources without their own intro.\"]]}
     :intros    {:restricted {:en [:div.intro [:p \"Shared by several resources.\"]]}}
     :resources {\"urn:example:1\" :restricted                ; reference to a named intro
                 \"urn:example:2\" :restricted
                 \"urn:example:3\" {:en \"Intro for one resource only.\"}}}

  `:resources` is keyed by resource external id (resid). Each value is either
  a keyword naming an entry in `:intros`, or an inline language map."
  (:require [clojure.test :refer [deftest is testing]]))

(def ^:private per-resource-keys #{:default :intros :resources})

(defn- per-resource? [config]
  (boolean (some per-resource-keys (keys config))))

(defn- resource-intro
  "Language map configured for the resource, or nil."
  [config resource]
  (let [v (get-in config [:resources (:resource/ext-id resource)])]
    (if (keyword? v)
      (get-in config [:intros v])
      v)))

(defn application-intros
  "Returns a seq of distinct intro contents (strings or hiccup) to render for an
  application with `resources` in `language`, or nil when nothing is configured
  and the `:t.applications/intro` translation should be used instead.

  Each resource uses its own intro, falling back to `:default` when it has none
  (or none in `language`). Resources sharing an intro render it only once."
  [config resources language]
  (when (map? config)
    (if-not (per-resource? config)
      (some-> (get config language) list)
      (let [default (get-in config [:default language])]
        (->> (if (seq resources)
               (for [resource resources]
                 (or (get (resource-intro config resource) language)
                     default))
               [default])
             (remove nil?)
             distinct
             seq)))))

(defn config-problems
  "Returns human-readable problems with an `:application-intro` config, for
  logging at startup."
  [config]
  (when (and (map? config) (per-resource? config))
    (let [intros (:intros config)]
      (concat
       (for [[resid v] (:resources config)
             :when (and (keyword? v) (not (contains? intros v)))]
         (str "resource " (pr-str resid) " refers to unknown intro " (pr-str v)
              ", known intros: " (pr-str (sort (keys intros)))))
       (for [[resid v] (:resources config)
             :when (not (or (keyword? v) (map? v)))]
         (str "resource " (pr-str resid) " should map to an intro keyword or a language map, got " (pr-str v)))))))

(deftest test-application-intros
  (let [res-a {:resource/ext-id "urn:a"}
        res-b {:resource/ext-id "urn:b"}
        res-c {:resource/ext-id "urn:c"}
        res-d {:resource/ext-id "urn:d"}
        config {:default {:en "default-en" :fi "default-fi"}
                :intros {:shared {:en "shared-en"}}
                :resources {"urn:a" :shared
                            "urn:b" :shared
                            "urn:d" {:en "inline-en"}}}]
    (testing "nothing configured falls back to translation"
      (is (nil? (application-intros nil [res-a] :en)))
      (is (nil? (application-intros {} [res-a] :en))))
    (testing "language map applies to every resource"
      (is (= ["intro"] (application-intros {:en "intro"} [res-a] :en)))
      (is (nil? (application-intros {:en "intro"} [res-a] :fi))))
    (testing "named intro"
      (is (= ["shared-en"] (application-intros config [res-a] :en))))
    (testing "inline intro"
      (is (= ["inline-en"] (application-intros config [res-d] :en))))
    (testing "resource without intro uses default"
      (is (= ["default-en"] (application-intros config [res-c] :en))))
    (testing "resource intro missing the language uses default"
      (is (= ["default-fi"] (application-intros config [res-a] :fi))))
    (testing "shared intro is rendered once"
      (is (= ["shared-en"] (application-intros config [res-a res-b] :en))))
    (testing "multiple resources render each distinct intro in resource order"
      (is (= ["shared-en" "default-en" "inline-en"]
             (application-intros config [res-a res-c res-b res-d] :en))))
    (testing "no default and no match falls back to translation"
      (is (nil? (application-intros (dissoc config :default) [res-c] :en))))
    (testing "no resources uses default"
      (is (= ["default-en"] (application-intros config [] :en))))))

(deftest test-config-problems
  (is (empty? (config-problems nil)))
  (is (empty? (config-problems {:en "intro"})))
  (is (empty? (config-problems {:intros {:a {:en "a"}}
                                :resources {"urn:x" :a "urn:y" {:en "y"}}})))
  (is (= 2 (count (config-problems {:intros {:a {:en "a"}}
                                    :resources {"urn:x" :typo "urn:y" "not-a-map"}})))))
