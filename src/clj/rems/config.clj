(ns rems.config
  (:require [clj-http.client :as http]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [cprop.core]
            [cprop.source :as source]
            [cprop.tools :refer [merge-maps]]
            [medley.core :refer [update-existing]]
            [mount.core :refer [defstate]]
            [rems.auth.dpop :as dpop]
            [rems.application.schema :as application-schema]
            [rems.application.events :as events]
            [rems.json :as json])
  (:import [java.io FileNotFoundException]
           [org.joda.time Period]))

(defn load-config [& args]
  (apply cprop.core/load-config args))

(defn- file-sibling [file sibling-name]
  (.getPath (io/file (.getParentFile (io/file file))
                     sibling-name)))

(defn- get-file [config key]
  (if-let [file (get config key)]
    (if (.isFile (io/file file))
      file
      (throw (FileNotFoundException. (str "the file specified in " key " does not exist: " file))))))

(defn load-external-theme [config]
  (if-let [file (get-file config :theme-path)]
    (merge-maps config
                {:theme (source/from-file file)
                 :theme-static-resources (file-sibling file "public")})
    config))

(defn load-keys [config]
  (merge config
         (when-let [key-file (get-file config :ga4gh-visa-private-key)]
           {:ga4gh-visa-private-key (json/parse-string (slurp key-file))})
         (when-let [key-file (get-file config :ga4gh-visa-public-key)]
           {:ga4gh-visa-public-key (json/parse-string (slurp key-file))})))

(defn- parse-config [config]
  (-> config
      (update :email-retry-period #(Period/parse %))
      (update-existing :extra-pages (partial mapv #(update-existing % :roles set)))
      (update-existing :oidc-dpop-private-jwk dpop/normalize-jwk)
      (update-existing :oidc-dpop-public-jwk dpop/normalize-jwk)
      (update :disable-commands (partial mapv keyword))))

(deftest test-parse-config
  (is (= {:foo 1
          :email-retry-period (Period/days 20)
          :disable-commands [:application.command/close :application.command/reject]}
         (parse-config
          {:foo 1
           :email-retry-period "P20d"
           :disable-commands ["application.command/close" "application.command/reject"]}))))

(defn known-config-keys []
  (set (keys (load-config :resource "config-defaults.edn"))))

(defn env-config-keys []
  (set (keys (source/from-env))))

(defn system-properties-keys []
  (set (keys (source/from-system-props))))

(defn validate-malware-scanner [malware-scanning]
  (when-let [path (:scanner-path malware-scanning)]
    (let [scanner (io/as-file path)]
      (assert (.exists scanner) (str "Malware scanner path was set, but no file was found at: " path))
      (assert (.canExecute scanner) "Malware scanner cannot be executed by REMS"))))

(defn- has-authorization-header? [headers]
  (some (fn [header-name]
          (= "authorization"
             (str/lower-case (if (keyword? header-name)
                               (name header-name)
                               (str header-name)))))
        (keys headers)))

(deftest test-malware-scanner-validation
  (testing "validation passes if malware scanner path is nil"
    (validate-malware-scanner {:scanner-path nil}))

  (testing "validation fails if path is pointing to a non-existing file"
    (is (thrown? java.lang.AssertionError (validate-malware-scanner {:scanner-path "/this/does/not/exist"}))))

  (testing "validation fails if path is pointing to a non-executable file"
    (is (thrown? java.lang.AssertionError (validate-malware-scanner {:scanner-path "/etc/passwd"}))))

  (testing "validation passes if path is pointing to an executable file"
    (validate-malware-scanner {:scanner-path "/bin/sh"})))

;; if we start doing more thorough validation, could use a schema instead
(defn- validate-config [config]
  (when-not (#{:fake :oidc :oidc+dpop} (:authentication config))
    (throw (ex-info ":authentication must be :fake, :oidc or :oidc+dpop"
                    {:authentication (:authentication config)})))
  (when-let [url (:public-url config)]
    (assert (.endsWith url "/")
            (str ":public-url should end with /:" (pr-str url))))
  (when-let [url (:external-frontend-url config)]
    (assert (.endsWith url "/")
            (str ":external-frontend-url should end with /:" (pr-str url))))
  (assert (contains? (set (:languages config)) (:default-language config))
          (str ":default-language should be one of :languages: "
               (pr-str (select-keys config [:default-language :languages]))))
  (let [private-jwk (:oidc-dpop-private-jwk config)
        public-jwk (:oidc-dpop-public-jwk config)]
    (when (= :oidc+dpop (:authentication config))
      (when-not (and private-jwk public-jwk)
        (throw (ex-info "OIDC DPoP requires both :oidc-dpop-private-jwk and :oidc-dpop-public-jwk"
                        {})))
      (dpop/keypair private-jwk public-jwk)))
  (when (:oidc-domain config)
    (log/warn ":oidc-domain is deprecated, prefer :oidc-metadata-url"))
  (when-let [invalid-commands (seq (remove (set application-schema/command-names) (:disable-commands config)))]
    (log/warn "Unrecognized values in :disable-commands :" (pr-str invalid-commands))
    (log/warn "Supported-values:" (pr-str application-schema/command-names)))
  (validate-malware-scanner (:malware-scanning config))
  (doseq [target (:event-notification-targets config)]
    (when-not (map? target)
      (throw (ex-info ":event-notification-targets entries must be maps"
                      {:target target})))
    (when (and (or (seq (:access-token-event-types target))
                   (and (not (contains? target :access-token-event-types))
                        (true? (:send-access-token? target))))
               (has-authorization-header? (:headers target)))
      (throw (ex-info "Event notification target cannot combine access token forwarding with an Authorization header"
                      {})))
    (doseq [[key event-types] [[:event-types (:event-types target)]
                               [:access-token-event-types (:access-token-event-types target)]]]
      (when-let [invalid-events (seq (remove (set events/event-types) event-types))]
        (log/warn "Unrecognized event types in event notification target"
                  (pr-str key)
                  (pr-str target)
                  ":"
                  (pr-str invalid-events))
        (log/warn "Supported event types:" (pr-str events/event-types)))))
  (when-let [unrecognized-keys (seq (->> (keys config)
                                         (remove (known-config-keys))
                                         (remove (system-properties-keys)) ; don't complain about system properties
                                         (remove (env-config-keys))))] ; don't complain about environment
    (log/warn "Unrecognized config keys: " (pr-str unrecognized-keys)))
  config)

(deftest test-validate-oidc-dpop-and-notification-token-config
  (let [base {:authentication :fake
              :languages [:en]
              :default-language :en
              :event-notification-targets []}
        {:keys [private-jwk public-jwk]} (dpop/generate-keypair)
        dpop-config {:authentication :oidc+dpop
                     :oidc-dpop-private-jwk private-jwk
                     :oidc-dpop-public-jwk public-jwk}]
    (is (= base (validate-config base)))
    (is (= (merge base dpop-config)
           (validate-config (merge base dpop-config))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #":authentication must be"
                          (validate-config (assoc base :authentication :oidc-dpop)))
        "invalid authentication modes are rejected")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"requires both"
                          (validate-config (assoc base :authentication :oidc+dpop)))
        "DPoP requires both keys")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"matching P-256"
                          (validate-config (assoc (merge base dpop-config)
                                                  :oidc-dpop-public-jwk (dissoc public-jwk :x))))
        "private and public keys must match")
    (is (= (assoc base
                  :authentication :oidc
                  :oidc-dpop-private-jwk private-jwk
                  :oidc-dpop-public-jwk public-jwk)
           (validate-config (assoc base
                                   :authentication :oidc
                                   :oidc-dpop-private-jwk private-jwk
                                   :oidc-dpop-public-jwk public-jwk)))
        "DPoP keys are inactive unless authentication is :oidc+dpop")
    (is (= (assoc base :event-notification-targets [{:send-access-token? true}])
           (validate-config (assoc base :event-notification-targets [{:send-access-token? true}])))
        "forwarding uses an ephemeral in-memory encryption key")
    (is (= (assoc base :event-notification-targets
                  [{:access-token-event-types [:application.event/submitted]}])
           (validate-config
            (assoc base :event-notification-targets
                   [{:access-token-event-types [:application.event/submitted]}])))
        "event types can be selected independently for access token forwarding")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"entries must be maps"
                          (validate-config
                           (assoc base :event-notification-targets [:event-types])))
        "notification targets must be maps")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"cannot combine access token forwarding"
                          (validate-config
                           (assoc base :event-notification-targets
                                  [{:send-access-token? true :headers {"aUtHoRiZaTiOn" "configured"}}])))
        "an Authorization header conflicts with token forwarding")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"cannot combine access token forwarding"
                          (validate-config
                           (assoc base :event-notification-targets
                                  [{:access-token-event-types [:application.event/submitted]
                                    :headers {"Authorization" "configured"}}])))
        "an Authorization header conflicts with selected access token forwarding")
    (is (thrown? clojure.lang.ExceptionInfo
                 (validate-config
                  (assoc base :event-notification-targets
                         [{:send-access-token? true :headers {:Authorization "configured"}}])))
        "keyword Authorization header keys also conflict")))

(defstate env :start (-> (load-config :resource "config-defaults.edn"
                                      ;; If the "rems.config" system property is not defined, the :file parameter will
                                      ;; fall back to using the "conf" system property (hard-coded in cprop).
                                      ;; If neither system property is defined, the :file parameter is silently ignored.
                                      :file (System/getProperty "rems.config")
                                      :merge [(source/from-system-props) ; load all properties and env (otherwise we can only override keys present already)
                                              (source/from-env)])
                         (load-external-theme)
                         (load-keys)
                         (parse-config)
                         (validate-config)))

(defn- oidc-metadata-url []
  (or (:oidc-metadata-url env)
      (when-let [domain (env :oidc-domain)]
        (str "https://"
             domain
             "/.well-known/openid-configuration"))))

(defn fetch-and-check-oidc-config [url]
  (try
    (let [resp (http/get url {:accept :json})
          body (:body resp)
          content-type (get-in resp [:headers "Content-Type"] "")]
      (assert (.startsWith content-type "application/json")
              (str "Expected application/json content type, got " content-type))
      (let [configuration (json/parse-string body)]
        (assert (contains? configuration :authorization_endpoint)
                "OIDC configuration did not contain \"authorization_endpoint\"")
        (assert (contains? configuration :token_endpoint)
                "OIDC configuration did not contain \"token_endpoint\"")
        (assert (contains? configuration :issuer)
                "OIDC configuration did not contain \"issuer\"")
        configuration))
    (catch Throwable t
      (throw (Error. (str "Failed to fetch valid OIDC configuration from " url) t)))))

(defstate oidc-configuration :start (when-let [url (oidc-metadata-url)]
                                      (fetch-and-check-oidc-config url)))
