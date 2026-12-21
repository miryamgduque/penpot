;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.dashboard.ai-resources
  "Team Dashboard → Sources → AI Resources (US #13): consult the skills promoted
  to this team. A list of team-promoted skills (name, description, category,
  behavior, who promoted it) that opens into a read-only detail. The
  dashboard has no open file, so the detail carries no file-dependent actions
  (no test/toggle). Promoting is US #12; editing is its own later story."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.workspace.team-skills :as dwts]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:team-skills
  (l/derived :team-skills st/state))

;; A promoted skill is always On-demand, whatever an older row stored: only the
;; built-in Observer skills feed the watcher (see
;; `agent-skills/person-skill-reactive`).
(def ^:private behavior-label "On-demand")

(mf/defc skill-tags*
  {::mf/private true}
  [{:keys [category promoted-by-name]}]
  [:div {:class (stl/css :skill-tags)}
   [:span {:class (stl/css :skill-tag)} category]
   [:span {:class (stl/css :skill-tag)} behavior-label]
   (when (seq promoted-by-name)
     [:span {:class (stl/css :skill-by)} (tr "dashboard.ai-resources.by" promoted-by-name)])])

(mf/defc skill-card*
  {::mf/private true}
  [{:keys [skill on-open]}]
  (let [{:keys [label description category promoted-by-name]} skill]
    [:button {:class (stl/css :skill-card) :type "button" :on-click on-open}
     [:span {:class (stl/css :skill-name)} label]
     (when (seq description)
       [:span {:class (stl/css :skill-desc)} description])
     [:> skill-tags* {:category category :promoted-by-name promoted-by-name}]]))

(mf/defc skill-detail*
  {::mf/private true}
  [{:keys [skill on-back]}]
  (let [{:keys [label category promoted-by-name trigger description]} skill]
    [:div {:class (stl/css :detail)}
     [:div {:class (stl/css :detail-head)}
      [:> icon-button* {:variant "ghost"
                        :aria-label (tr "labels.back")
                        :on-click on-back
                        :icon i/arrow-left}]
      [:h2 {:class (stl/css :detail-name)} label]]
     [:> skill-tags* {:category category :promoted-by-name promoted-by-name}]

     (when (seq trigger)
       [:*
        [:div {:class (stl/css :detail-label)} (tr "dashboard.ai-resources.trigger")]
        [:p {:class (stl/css :detail-trigger)} (dm/str "“" trigger "”")]])

     [:div {:class (stl/css :detail-label)} (tr "dashboard.ai-resources.what")]
     [:p {:class (stl/css :detail-what)} description]

     ;; the dashboard has no open file — say so instead of offering a Test action
     [:p {:class (stl/css :detail-note)} (tr "dashboard.ai-resources.no-test")]]))

(mf/defc ai-resources-page*
  [{:keys [team]}]
  (let [team-id   (:id team)
        skills    (mf/deref ref:team-skills)
        selected* (mf/use-state nil)
        selected  (deref selected*)
        skill     (when selected (some #(when (= selected (:id %)) %) skills))]

    (mf/with-effect [team]
      (dom/set-html-title (tr "title.ai-resources")))

    (mf/with-effect [team-id]
      (when team-id
        (st/emit! (dwts/fetch-team-skills team-id))))

    [:section {:class (stl/css :ai-resources-page)}
     (cond
       skill
       [:> skill-detail* {:skill skill :on-back #(reset! selected* nil)}]

       (seq skills)
       [:*
        [:div {:class (stl/css :hero)}
         [:h2 {:class (stl/css :hero-title)} (tr "labels.ai-resources")]
         [:p {:class (stl/css :hero-desc)} (tr "dashboard.ai-resources.description")]]
        [:ul {:class (stl/css :skill-list)}
         (for [s skills]
           [:li {:key (:id s)}
            [:> skill-card* {:skill s :on-open #(reset! selected* (:id s))}]])]]

       :else
       [:div {:class (stl/css :empty)}
        [:div {:class (stl/css :empty-icon)}
         [:> icon* {:icon-id i/bot-message-square :size "l"}]]
        [:div {:class (stl/css :empty-title)} (tr "dashboard.ai-resources.empty-title")]
        [:p {:class (stl/css :empty-desc)} (tr "dashboard.ai-resources.empty-desc")]])]))
