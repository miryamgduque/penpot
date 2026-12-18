;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.data.workspace.team-recipes
  "The current team's own recipes for the design agent (see
  app.rpc.commands.team-recipes). Fetched into app-db under `[:team-recipes]`,
  where the agent's instructions name the ones in use. The agent saves new
  ones itself (`save_recipe`); no page lists or edits them for now."
  (:require
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- team-recipes-fetched
  [recipes]
  (ptk/reify ::team-recipes-fetched
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :team-recipes (vec recipes)))))

(defn fetch-team-recipes
  "Loads the team's recipes into app-db. A nil `team-id` is a no-op."
  [team-id]
  (ptk/reify ::fetch-team-recipes
    ptk/WatchEvent
    (watch [_ _ _]
      (if team-id
        (->> (rp/cmd! :get-team-recipes {:team-id team-id})
             (rx/map team-recipes-fetched)
             ;; an instance without the feature, or a team that cannot be
             ;; read: the agent goes on with the built-in recipes
             (rx/catch (fn [_] (rx/of (team-recipes-fetched [])))))
        (rx/empty)))))
