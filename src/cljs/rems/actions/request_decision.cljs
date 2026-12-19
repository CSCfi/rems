(ns rems.actions.request-decision
  (:require [re-frame.core :as rf]
            [rems.actions.components :refer [action-attachment action-button action-link comment-field action-form-view command! recipients-ready? user-selection perform-action-button]]
            [rems.text :refer [text]]))

(def ^:private action-form-id "request-decision")

(rf/reg-event-fx
 ::open-form
 (fn [_ [_ application-id]]
   {:dispatch-n [[:rems.actions.components/deciders {:application-id application-id}]
                 [:rems.actions.components/set-users action-form-id nil]
                 [:rems.actions.components/set-comment action-form-id ""]
                 [:rems.actions.components/set-attachments action-form-id []]]}))

(rf/reg-event-fx
 ::send-request-decision
 (fn [_ [_ {:keys [deciders application-id comment attachments on-finished]}]]
   (command! :application.command/request-decision
             {:application-id application-id
              :comment comment
              :attachments attachments
              :deciders (map :userid deciders)}
             {:description [text :t.actions/request-decision]
              :collapse action-form-id
              :on-finished on-finished})
   {}))

(defn request-decision-action-link [application-id]
  [action-link {:id action-form-id
                :text (text :t.actions/request-decision-dropdown-from-user)
                :on-click #(rf/dispatch [::open-form application-id])}])

(defn request-decision-action-button [application-id]
  [action-button {:id action-form-id
                  :text (text :t.actions/request-decision)
                  :on-click #(rf/dispatch [::open-form application-id])}])

(defn request-decision-view
  [{:keys [application-id disabled on-send recipients-ready?]}]
  [action-form-view action-form-id
   (text :t.actions/request-decision-from-user)
   [[perform-action-button {:id "request-decision"
                            :text (text :t.actions/request-decision)
                            :class "btn-primary"
                            :on-click on-send
                            :disabled disabled}]]
   [:div
    [user-selection {:field-key action-form-id
                     :application-id application-id
                     :ready? recipients-ready?
                     :subscription :rems.actions.components/deciders}]
    [comment-field {:field-key action-form-id
                    :label (text :t.form/add-comments-not-shown-to-applicant)}]
    [action-attachment {:field-key action-form-id
                        :application-id application-id}]]])

(defn request-decision-form [application-id on-finished]
  (let [ready? (recipients-ready? :rems.actions.components/deciders application-id)
        selected-deciders @(rf/subscribe [:rems.actions.components/users action-form-id])
        comment @(rf/subscribe [:rems.actions.components/comment action-form-id])
        attachments @(rf/subscribe [:rems.actions.components/attachments action-form-id])]
    [request-decision-view {:application-id application-id
                            :recipients-ready? ready?
                            :disabled (or (not ready?) (empty? selected-deciders))
                            :on-send #(rf/dispatch [::send-request-decision {:application-id application-id
                                                                             :deciders selected-deciders
                                                                             :comment comment
                                                                             :attachments attachments
                                                                             :on-finished on-finished}])}]))
