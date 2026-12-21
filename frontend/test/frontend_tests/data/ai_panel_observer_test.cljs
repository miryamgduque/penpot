;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.ai-panel-observer-test
  "The observer's layer-name check: the model only judges names a fixed
  rule cannot settle, and Fix it now never renames on a model's word alone."
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.agent :as agent]
   [app.main.data.workspace.ai-panel :as ai-panel]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.agent-opt-out :as opt-out]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private file-id (uuid/next))
(def ^:private screen-id (uuid/next))
(def ^:private made-up-id (uuid/next))
(def ^:private role-id (uuid/next))
(def ^:private text-id (uuid/next))

(def ^:private objects
  {uuid/zero  {:id uuid/zero :type :frame :name "Root Frame" :parent-id uuid/zero}
   screen-id  {:id screen-id :type :frame :name "Login screen"
               :parent-id uuid/zero :frame-id uuid/zero}
   made-up-id {:id made-up-id :type :frame :name "Hero copy v2"
               :parent-id screen-id :frame-id screen-id}
   role-id    {:id role-id :type :frame :name "card-grid"
               :parent-id screen-id :frame-id screen-id}
   text-id    {:id text-id :type :text :name "Sign in to your account"
               :parent-id screen-id :frame-id screen-id}})

(defn- open-panel
  "An editor in `file-id` with the panel open, the model the rename skill
  declares connected, and `dirty` waiting for the semantic tick."
  [dirty flags]
  (let [model (some :model (#'ai-panel/model-detect-skills
                            {:permissions {:can-edit true}}))]
    {:profile {:id (uuid/next) :props {}}
     :current-file-id file-id
     :agent-file-state {file-id :account}
     :permissions {:can-edit true}
     :ai-providers {:anthropic {:provider "anthropic" :enabled-models [model]}}
     :ai-panel {file-id {:open? true
                         :dirty-ids dirty
                         :semantic-violations flags}}}))

(defn- run-tick
  "Run one semantic tick on `state`; the model answers `answer`. Returns
  `{:prompts [user-text …] :state state-after}`."
  [state answer]
  (let [prompts (atom [])
        out     (atom [])]
    (with-redefs [cf/flags (conj cf/flags :design-agent)
                  dsh/lookup-page-objects (mock/stub (fn [_] objects))
                  agent/detect-round (mock/stub (fn [_ _ text]
                                                  (swap! prompts conj text)
                                                  (rx/of {:text answer :usage {}})))]
      (opt-out/with-store-state
        state
        (fn []
          (rx/sub! (ptk/watch (#'ai-panel/run-semantic-tick) state (rx/empty))
                   (fn [e] (swap! out conj e)))))
      ;; inside the redefs: the verdicts look the shapes up
      {:prompts @prompts
       :state   (reduce (fn [s e]
                          (if (satisfies? ptk/UpdateEvent e) (ptk/update e s) s))
                        state
                        @out)})))

(t/deftest the-tick-asks-only-about-names-a-rule-cannot-settle
  (let [{:keys [prompts]} (run-tick (open-panel #{made-up-id role-id text-id screen-id} [])
                                    "[]")]
    (t/is (= 1 (count prompts)))
    (t/is (str/includes? (first prompts) "Hero copy v2"))
    (t/is (not (str/includes? (first prompts) "card-grid")))
    (t/is (not (str/includes? (first prompts) "Sign in to your account")))
    (t/is (not (str/includes? (first prompts) "Login screen")))))

(t/deftest a-model-verdict-on-a-settled-name-is-dropped
  (let [answer (str "[{\"shapeId\": \"" role-id "\", \"skill\": \"penpot-rename-layers\","
                    " \"ok\": false, \"reason\": \"not semantic\"},"
                    " {\"shapeId\": \"" made-up-id "\", \"skill\": \"penpot-rename-layers\","
                    " \"ok\": false, \"reason\": \"draft name\"}]")
        {:keys [state]} (run-tick (open-panel #{made-up-id role-id} []) answer)]
    (t/is (= [(str made-up-id)]
             (mapv :shapeId (get-in state [:ai-panel file-id :semantic-violations]))))))

(t/deftest an-edit-to-a-settled-name-clears-its-old-flag-without-a-request
  (let [old {:rule "layer-naming" :shapeId (str role-id) :shapeName "card-grid"
             :reason "not semantic" :semantic true}
        {:keys [prompts state]} (run-tick (open-panel #{role-id} [old]) "[]")]
    (t/is (empty? prompts))
    (t/is (empty? (get-in state [:ai-panel file-id :semantic-violations])))
    (t/is (empty? (get-in state [:ai-panel file-id :dirty-ids])))))

(t/deftest fix-it-now-renames-only-default-names-directly
  (let [text (ai-panel/compose-fix-message
              [{:rule "layer-naming" :shapeId "det-1"}
               {:rule "layer-naming" :shapeId "sem-1" :semantic true}])
        [direct review] (str/split text #"\n\n")]
    (t/is (str/includes? direct "det-1"))
    (t/is (not (str/includes? direct "sem-1")))
    (t/is (str/includes? direct "apply directly"))
    (t/is (str/includes? review "sem-1"))
    (t/is (not (str/includes? review "det-1")))
    (t/is (str/includes? review "wait for approval"))
    (t/is (not (str/includes? review "apply directly")))))
