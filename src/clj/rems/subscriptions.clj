(ns rems.subscriptions
  (:require [clj-time.core :as time]
            [clojure.set]
            [clojure.tools.logging :as log]
            [medley.core :refer [remove-vals]]
            [rems.common.util :refer [getx getx-in]]
            [rems.config :refer [env]]
            [rems.context :as context]
            [rems.db.applications :as applications]
            [rems.db.users :as users]
            [rems.util])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]
           [org.joda.time Period]
           [rems NotImplementedException]))

(def subscribers-a (atom {}))

(defn check-enabled!
  "Throw HTTP 501 when multi-user editing is not enabled."
  []
  (when-not (:enable-multi-user-editing env)
    (throw (NotImplementedException. "Multi-user editing is not enabled."))))

(defn- application-subscribers-timeout!
  "Check which subscriptions have timed out and remove them."
  []
  (let [too-old (time/minus (time/now) (Period/parse (:multi-user-editing-client-timeout env)))]
    (swap! subscribers-a
           update
           :clients
           #(remove-vals (fn [{:keys [last-seen]}]
                           (or (not last-seen)
                               (time/before? last-seen too-old))) %))))

(defn get-client-state [client-id]
  (get-in @subscribers-a [:clients client-id]))

(defn client-id-belongs-to-user? [client-id userid]
  (when-let [client-state (get-client-state client-id)]
    (= userid (getx-in client-state [:user :userid]))))

(defn notify-update
  "Notifies any possibly listening clients the application state has changed."
  [message]
  (when (:enable-multi-user-editing env)
    (when-let [application-id (get-in message [:application-update :application :application/id])]
      (let [{:keys [clients]} @subscribers-a]
        (doseq [[client-id {{userid :userid} :user
                            ^ArrayBlockingQueue q :queue
                            :as client-state}] clients
                :when (= (:application-id client-state) application-id)
                :when (not (and (= client-id context/*client-id*)
                                (= userid (:userid context/*user*))))
                :when q]
          (locking q
            (when-not (some (comp :full-reload :application-update) q)
            ;; we only `offer` a value so that we don't block
              (when-not (.offer q message)
              ;; `.offer` returns false if the queue has become full.
              ;; Clear the queue and tell the client to issue a full reload to get
              ;; the current application state.
                (log/info "Queue capacity exceeded." {:userid userid :client-id client-id :queue-size (.size q)})
                (.clear q)
                (.offer q {:application-update {:full-reload true}})))))))))

(defn get-application-subscribed-clients
  "Calculate visible `subscribers` for given `application-id`."
  [application-id]
  (vec (for [[client-id client-state] (:clients @subscribers-a)
             :when (= (:application-id client-state) application-id)]
         (remove-vals nil? {:client-id client-id
                            :user (:user client-state)
                            :form-id (:form-id client-state)
                            :field-id (:field-id client-state)}))))

(defn update-subscriber! [client]
  (swap! subscribers-a
         (fn [subscribers]
           (-> subscribers
               (update-in [:clients (:client-id client)]
                          (fn [old-client]
                            (-> old-client
                                (merge {:last-seen (time/now)})
                                (merge client)
                                (->> (remove-vals nil?)))))))))

(defn- poll
  "Waits for the next message, or returns nil on timeout. An interrupt,
  for example from Jetty while the server is stopping, counts as a timeout."
  [^ArrayBlockingQueue queue]
  (try
    (.poll queue (:multi-user-editing-poll-timeout-s env) TimeUnit/SECONDS)
    ;; NB: catch this particular exception just to not pollute the logs when the program ends, like when running tests
    (catch InterruptedException _
      (log/info "long-poll thread was interrupted")
      (.interrupt (Thread/currentThread)) ; keep the thread's interrupted status
      nil)))

(defn long-poll [client-id user-id application-id]
  ;; fetch existing client data
  (let [existing-client-state (get-client-state client-id)
        ^ArrayBlockingQueue queue
        (if existing-client-state
          (do (assert (= user-id (getx-in existing-client-state [:user :userid]))) ; don't let other users in even with right client-id
              (getx existing-client-state :queue))
          ;; no existing state, a new subscription
          ;; the first poll creates the queue
          (new ArrayBlockingQueue (:multi-user-editing-queue-capacity env)))]
    ;; refresh server state about client
    (swap! subscribers-a
           (fn [subscribers]
             (-> subscribers
                 (update-in [:clients client-id]
                            merge
                            {:last-seen (time/now)
                             :user (users/get-user user-id)
                             :application-id application-id
                             :queue queue}))))
    ;; cleanup
    (application-subscribers-timeout!)
    ;; return results or wait
    (let [ret
          (merge
           ;; constant data
           {:status :all-quiet
            :client-id client-id
            :user-id user-id}
           ;; command data
           (if existing-client-state ; NB: this means the first request returns immediately, the next polls the queue until timeout
             (when-some [message (poll queue)]
               ;; subscribed application has been updated
               (when (:application-update message)
                 (let [{:keys [application command full-reload]} (:application-update message)]
                   {:status :updated
                    :application-update (merge
                                          ;; always provide id and update clients
                                         {:application-id application-id
                                          :clients (get-application-subscribed-clients application-id)}
                                         ;; if command happened
                                         (cond
                                           (and application command)
                                           (if (= :application.command/save-draft (:type command))
                                             (let [personalized-application (applications/personalize-application-for-user user-id application)]
                                               (merge {:field-values (mapv #(select-keys % [:form :field :value]) (:field-values command))}
                                                      (when-let [attachments (:application/attachments personalized-application)]
                                                        {:application/attachments attachments})))
                                             {:full-reload false})
                                           full-reload
                                           {:full-reload true}))})))
             ;; initial request to an application returns base info
             (when application-id
               {:status :updated
                :application-update {:application-id application-id
                                     :clients (get-application-subscribed-clients application-id)}})))]
      (when (:enable-extended-logging env)
        (log/info ret))
      ret)))
