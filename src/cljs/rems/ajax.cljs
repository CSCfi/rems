(ns rems.ajax
  (:require [ajax.core :as ajax]
            [ajax.protocols :refer [-get-response-header]]
            [clojure.string :as str]
            [rems.globals]))

(defn local-uri? [{:keys [uri]}]
  (not (re-find #"^\w+?://" uri)))

(defn default-headers [request]
  (if (local-uri? request)
    (let [client-id @rems.globals/client-id] ; only when multi-user editing is enabled
      (cond-> request
        true (update :headers #(merge {"x-csrf-token" js/csrfToken} %))
        client-id (assoc-in [:headers "x-rems-client-id"] (str client-id))))
    request))

(defn- split-words [str]
  (if (empty? str)
    nil
    (str/split str " ")))

(defn save-roles [response]
  (when-let [roles (-get-response-header response "x-rems-roles")]
    (reset! rems.globals/roles (set (map keyword (split-words roles)))))
  response)

(defn load-interceptors! []
  (swap! ajax/default-interceptors
         conj
         (ajax/to-interceptor {:name "default headers"
                               :request default-headers})
         (ajax/to-interceptor {:name "save roles"
                               :response save-roles})))
