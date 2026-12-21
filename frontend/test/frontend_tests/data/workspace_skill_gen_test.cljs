;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.data.workspace-skill-gen-test
  "US #9 Phase 03: parse/normalize the model's generation reply into a skill map."
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.workspace.skill-gen :as sg]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :refer [deftest is testing]]
   [cuerdas.core :as str]
   [frontend-tests.helpers.agent-opt-out :as opt-out]
   [frontend-tests.helpers.mock :as mock]))

(def answers
  {:what "Check all copy against a tone"
   :trigger "Check the tone on this screen."})

(deftest extract-json-tolerates-fences-and-prose
  (is (= "{\"a\":1}" (sg/extract-json "```json\n{\"a\":1}\n```")))
  (is (= "{\"a\":1}" (sg/extract-json "Here you go: {\"a\":1} — thanks")))
  (is (= "{\"a\":1}" (sg/extract-json "{\"a\":1}")))
  (is (nil? (sg/extract-json "no json here")))
  (is (nil? (sg/extract-json nil))))

(deftest clamp-category-maps-to-an-existing-one
  (is (= "Audits" (sg/clamp-category "Audits")))
  (is (= "Audits" (sg/clamp-category "audit")))
  (is (= "Build" (sg/clamp-category "build")))
  ;; US #14 dropped the "Auto-fix" category — the list is now ["Audits" "Build"],
  ;; so an unrecognised value falls back to Audits.
  (is (= "Audits" (sg/clamp-category "auto")))
  (is (= "Audits" (sg/clamp-category "Something else"))))

(deftest parse-generation-builds-a-skill
  (testing "model supplies name/label/category/body; user's trigger/what win"
    (let [text  "```json\n{\"name\":\"Tone Checker!\",\"label\":\"Tone checker\",\"category\":\"audits\",\"body\":\"# Playbook\\nDo things.\"}\n```"
          skill (sg/parse-generation answers text)]
      (is (= "tone-checker" (:name skill)))
      (is (= "Tone checker" (:label skill)))
      (is (= "Audits" (:category skill)))
      (is (= "on-demand" (:reactive skill)))
      (is (= "Check the tone on this screen." (:trigger skill)))
      (is (= "Check all copy against a tone" (:description skill)))
      (is (str/includes? (:body skill) "Playbook")))))

(deftest a-generated-skill-is-always-on-demand
  (testing "an Observer answer from an older caller still makes an On-demand skill"
    (let [skill (sg/parse-generation (assoc answers :reactive "observer")
                                     "{\"name\":\"x\",\"body\":\"b\"}")]
      (is (= "on-demand" (:reactive skill))))))

(deftest parse-generation-nil-when-unusable
  (testing "missing body → nil (retryable)"
    (is (nil? (sg/parse-generation answers "{\"name\":\"x\",\"label\":\"X\",\"category\":\"Build\"}"))))
  (testing "no JSON at all → nil"
    (is (nil? (sg/parse-generation answers "sorry, I can't")))))

(deftest parse-generation-name-fallbacks
  (testing "no name → slug of label"
    (is (= "just-a-label"
           (:name (sg/parse-generation answers "{\"label\":\"Just A Label\",\"body\":\"b\"}")))))
  (testing "no name/label → slug of the 'what'"
    (is (= "check-all-copy-against-a-tone"
           (:name (sg/parse-generation answers "{\"body\":\"b\"}"))))))

;; --- The transport: one helper round in the agent service

(def ^:private file-id (uuid/next))

(def ^:private agent-on-state
  {:profile {:id (uuid/next) :props {:agent-disabled false}}
   :current-file-id file-id
   :agent-file-state {file-id :account}})

(defn- generate
  "Run `generate-skill` against a stubbed backend whose helper round answers
  `text`. Returns `{:sent [[cmd params] …] :skill … :error …}`."
  [settings text]
  (let [sent (atom [])
        out  (atom {})]
    (with-redefs [cf/flags (conj cf/flags :design-agent)
                  rp/cmd!  (mock/stub (fn [cmd params]
                                        (swap! sent conj [cmd params])
                                        (rx/of {:provider "openai" :model "gpt-helper" :text text
                                                :usage {:input 10 :output 20 :requests 1}})))]
      (opt-out/with-store-state
        agent-on-state
        #(rx/sub! (sg/generate-skill settings answers)
                  (fn [skill] (swap! out assoc :skill skill))
                  (fn [cause] (swap! out assoc :error cause)))))
    (assoc @out :sent @sent)))

(def ^:private usable
  "{\"name\":\"tone-checker\",\"label\":\"Tone checker\",\"category\":\"Audits\",\"body\":\"# Playbook\"}")

(deftest generation-goes-through-the-helper-round
  (let [{:keys [sent skill]} (generate {:provider "anthropic" :model "claude-main"} usable)
        [cmd params]         (first sent)]
    (is (= [:agent-helper-round] (mapv first sent)))
    (testing "the generator instructions are the system prompt"
      (is (str/includes? (:system params) "Reply with ONLY a JSON object")))
    (testing "the user's answers are the text"
      (is (str/includes? (:text params) "Check all copy against a tone"))
      (is (str/includes? (:text params) "Check the tone on this screen."))
      (is (str/includes? (:text params) "only when the user asks"))
      (is (not (str/includes? (:text params) "Reactive behavior"))))
    (testing "the panel's model rides along, for when no helper is chosen"
      (is (= "anthropic" (:provider params)))
      (is (= "claude-main" (:model params))))
    (is (= #{:provider :model :system :text} (set (keys params))))
    (is (= :agent-helper-round cmd))
    (is (= (sg/parse-generation answers usable) skill)
        "a usable reply makes the same skill as before")))

(deftest an-unusable-reply-is-the-retryable-error
  (let [{:keys [skill error]} (generate {:provider "anthropic" :model "claude-main"}
                                        "Sorry, I can't help with that.")]
    (is (nil? skill))
    (is (= :skill-generation-failed (:code (ex-data error))))
    (is (str/includes? (ex-message error) "try again"))))
