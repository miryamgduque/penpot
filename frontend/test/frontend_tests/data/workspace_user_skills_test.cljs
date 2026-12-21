;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.data.workspace-user-skills-test
  "US #9: a user's created skills merge into the agent catalog and flow through
  the same resolve/router/body paths as built-ins."
  (:require
   [app.main.data.workspace.agent-skills :as ask]
   [cljs.test :refer [deftest is testing]]))

(def a-user-skill
  {:name "tone-of-voice-checker"
   :label "Tone of voice checker"
   :category "Audits"
   :mode "suggest"
   :trigger "Check the tone of voice on this screen."
   :description "Reviews copy against a described tone."
   :body "# Tone of voice checker\n\nFlag copy that doesn't match."
   :enabled true})

;; The catalog depends on who is looking: someone who may only view the file
;; is listed only the skills that read (see `ask/viewer-skills`). These tests
;; are about an editor's catalog.
(def ^:private editor {:permissions {:can-edit true}})

(def state {:permissions {:can-edit true} :user-skills [a-user-skill]})

(deftest merges-into-full-catalog
  (testing "the user skill lands in its category group alongside built-ins"
    (let [audits (some #(when (= "Audits" (:category %)) %) (ask/full-catalog state))
          names  (set (map :name (:skills audits)))]
      (is (contains? names "tone-of-voice-checker"))
      (is (contains? names "penpot-audit-tokens"))))

  (testing "an unknown category becomes its own appended group"
    (let [odd   {:name "x" :label "X" :category "Zzz" :mode "suggest" :body "b" :enabled true}
          cats  (map :category (ask/full-catalog (assoc editor :user-skills [odd])))]
      (is (some #{"Zzz"} cats)))))

(deftest flows-through-router-and-resolution
  (testing "appears in enabled-skills + resolved-enabled-map (default on)"
    (is (contains? (set (map :name (ask/enabled-skills state))) "tone-of-voice-checker"))
    (is (true? (get (ask/resolved-enabled-map state) "tone-of-voice-checker"))))

  (testing "appears in the get_design_skills listing"
    (is (contains? (set (map :name (ask/catalog-manifest state))) "tone-of-voice-checker")))

  (testing "a US #8 per-account 'off' override drops it from the router"
    (let [off (assoc editor
                     :user-skills [a-user-skill]
                     :skill-state {:account {"tone-of-voice-checker" false}})]
      (is (not (contains? (set (map :name (ask/enabled-skills off))) "tone-of-voice-checker"))))))

(deftest body-and-detail
  (testing "skill-body returns the stored body verbatim (no built-in preamble)"
    (is (= (:body a-user-skill) (ask/skill-body state "tone-of-voice-checker"))))

  (testing "a built-in body still gets the reframing preamble"
    (let [b (ask/skill-body state "penpot-audit-tokens")]
      (is (string? b))
      (is (re-find #"written for a different tool surface" b))))

  (testing "named catalog-manifest fetch carries the user skill's body"
    (is (= (:body a-user-skill)
           (:body (ask/catalog-manifest state "tone-of-voice-checker")))))

  (testing "find-skill locates the user skill, category-tagged"
    (let [found (ask/find-skill state "tone-of-voice-checker")]
      (is (= "Audits" (:category found)))
      (is (= "Tone of voice checker" (:label found))))))

;; --- Skills people make are On-demand (action plan task 7)
;;
;; The watcher only enforces the `:rule`s the built-in Observer skills declare,
;; so a person's skill never watched anything. Rows saved as "observer" before
;; the creation flow stopped offering it read as On-demand.

(def ^:private stored-observer
  (assoc a-user-skill :name "copy-watch" :reactive "observer"))

(def ^:private promoted-observer
  {:id "t1" :name "team-watch" :label "Team watch" :category "Audits"
   :reactive "observer" :description "Watches copy." :body "b"})

(deftest a-stored-observer-user-skill-reads-as-on-demand
  (let [st (assoc editor :user-skills [stored-observer])]
    (is (= "on-demand" (:reactive (ask/find-skill st "copy-watch"))))
    (is (= "on-demand" (:reactive (ask/catalog-manifest st "copy-watch"))))))

(deftest a-stored-observer-team-skill-reads-as-on-demand
  (let [st (assoc editor :team-skills [promoted-observer])]
    (is (= "on-demand" (:reactive (ask/find-skill st "team-watch"))))))

(deftest built-in-observer-skills-stay-observers
  (let [st (assoc editor :user-skills [stored-observer] :team-skills [promoted-observer])]
    (is (= "observer" (:reactive (ask/find-skill st "penpot-rename-layers"))))
    (is (= "observer" (:reactive (ask/find-skill st "penpot-audit-tokens"))))
    (is (= #{"layer-naming" "token-only-colors"} (ask/watched-rules st)))))

;; --- penpot-import-brand (external-content plan, phase 08): a native-born
;; built-in like vibes — body served verbatim, listed in the router.

(deftest import-brand-is-a-native-setup-skill
  (let [entry (ask/find-skill editor "penpot-import-brand")]
    (is (= "Setup" (:category entry)))
    (is (= "on-demand" (:reactive entry)))
    (is (true? (:enabled entry)))))

(deftest import-brand-body-is-served-verbatim
  (testing "native-born: no aikit 'written for another surface' preamble"
    (let [b (ask/skill-body editor "penpot-import-brand")]
      (is (string? b))
      (is (not (re-find #"How to read this playbook" b)))
      (is (re-find #"THE STOP IS HARD" b))
      (is (re-find #"get_page_meta" b))
      (is (re-find #"screenshot_page" b))
      (is (re-find #"insert_image" b)))))

(deftest import-brand-flows-through-the-router
  (is (contains? (set (map :name (ask/catalog-manifest editor)))
                 "penpot-import-brand")))

;; --- References (second disclosure level, 2026-07-16 re-import)

(deftest kit-references-are-served-with-the-translation-preamble
  (testing "an imported reference exists and is reframed for the native tools"
    (let [text (ask/skill-reference "penpot-build-screen" "03-layout-composition")]
      (is (some? text))
      (is (.startsWith text ">"))
      (is (.includes text "Layout")))))

(deftest native-references-are-served-verbatim
  (testing "the taxonomy is native-born: no translation preamble"
    (let [text (ask/skill-reference "penpot-build-screen" "ui-element-taxonomy")]
      (is (some? text))
      (is (.startsWith text "# UI element taxonomy")))))

(deftest the-taxonomy-rides-every-build-family-skill
  (doseq [skill ["penpot-build-screen" "penpot-build-from-code" "penpot-migrate"]]
    (is (contains? (ask/skill-references skill) "ui-element-taxonomy") skill)))

(deftest an-unknown-reference-returns-nil
  (is (nil? (ask/skill-reference "penpot-build-screen" "99-nope")))
  (is (nil? (ask/skill-reference "no-such-skill" "01-discovery"))))

(deftest the-manifest-lists-references
  (testing "a named fetch names its references so the second fetch is not a guess"
    (let [entry (ask/catalog-manifest editor "penpot-build-screen")]
      (is (some #{"03-layout-composition"} (:references entry)))
      (is (some #{"ui-element-taxonomy"} (:references entry))))))
