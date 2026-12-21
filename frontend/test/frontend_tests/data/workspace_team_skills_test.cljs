;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.data.workspace-team-skills-test
  "US #12: promoting a personal skill to the team moves it, so the agent
  catalog must never hold the personal and the team copy at once (#219)."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.workspace.agent-skills :as ask]
   [app.main.data.workspace.team-skills :as dwts]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :refer [deftest is testing]]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private source-id (uuid/next))
(def ^:private team-id (uuid/next))

(def ^:private personal
  {:id source-id
   :name "tone-checker"
   :label "Tone checker"
   :category "Audits"
   :reactive "on-demand"
   :description "Checks the tone."
   :body "# Tone checker"
   :enabled true})

(def ^:private promoted
  {:id (uuid/next)
   :name "tone-checker"
   :label "Tone checker"
   :category "Audits"
   :reactive "on-demand"
   :description "Checks the tone."
   :body "# Tone checker"
   :promoted-by-name "Someone"
   :arrived false})

(def ^:private state
  {:permissions {:can-edit true}
   :user-skills [personal]
   :team-skills []})

(defn- catalog-entries
  "The catalog entries named `name`, across every category."
  [state name]
  (->> (ask/full-catalog state)
       (mapcat :skills)
       (filterv #(= name (:name %)))))

(defn- promote
  "Run `promote-skill` against a stubbed backend and return the states the
  emitted update events walk through, starting with `state`."
  []
  (let [events (atom [])]
    (with-redefs [rp/cmd! (mock/stub (fn [cmd _]
                                       (case cmd
                                         :promote-skill   (rx/of promoted)
                                         :get-team-skills (rx/of [promoted])
                                         :get-skills      (rx/of []))))]
      (rx/sub! (ptk/watch (dwts/promote-skill {:source-id source-id
                                               :team-id team-id
                                               :name "Tone checker"}
                                              {})
                          state
                          (rx/empty))
               #(swap! events conj %)))
    (reductions (fn [st ev]
                  (if (satisfies? ptk/UpdateEvent ev)
                    (ptk/update ev st)
                    st))
                state
                @events)))

(deftest promoting-never-lists-the-skill-twice
  (let [states (promote)]
    (testing "no state along the way holds both copies"
      (doseq [st states]
        (is (<= (count (catalog-entries st "tone-checker")) 1))))
    (testing "the skill ends up listed once, as the team copy"
      (let [entries (catalog-entries (last states) "tone-checker")]
        (is (= 1 (count entries)))
        (is (true? (:team? (first entries))))))))
