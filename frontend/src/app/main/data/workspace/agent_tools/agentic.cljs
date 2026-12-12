;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.data.workspace.agent-tools.agentic
  "Agentic tools: skills, audit, ask_user, foundations and the web tools
  that run in the workspace (get_page_meta, screenshot_page)."
  (:require
   [app.common.agent.read :as car]
   [app.common.data.macros :as dm]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.agent-skills :as ask]
   [app.main.data.workspace.agent-tools.common :as atc]
   [app.main.data.workspace.design-doc :as dd]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; --- Skills

(defn get-design-skills
  [{:keys [name reference]}]
  (let [state @st/state]
    (rx/of (cond
             ;; second disclosure level: one reference document of one skill
             (and name reference)
             (if (nil? (ask/catalog-manifest state name))
               {:error (dm/str "No skill named \"" name "\". Use one of the names below "
                               "(the `name` field, not the label).")
                :available (mapv :name (ask/catalog-manifest state))}
               (or (when-let [text (ask/skill-reference name reference)]
                     {:skill name :reference reference :body text})
                   {:error (dm/str "No reference \"" reference "\" on skill \"" name "\".")
                    :available (vec (sort (keys (ask/skill-references name))))}))

             name
             (or (ask/catalog-manifest state name)
                 ;; A miss is usually the human label ("Accessibility audit")
                 ;; rather than the key ("penpot-audit-accessibility"). Hand back
                 ;; the valid names so the retry is one round, not a guess.
                 {:error (dm/str "No skill named \"" name "\". Use one of the names below "
                                 "(the `name` field, not the label).")
                  :available (mapv :name (ask/catalog-manifest state))})

             :else
             (ask/catalog-manifest state)))))

;; --- audit_file
;;
;; On-demand scan of the current page for the active rules' violations (a fresh
;; scan, no persistent ledger — that watcher is a later story). A rule is
;; checked only when it is active (`enforced-rules`), so a file with no active
;; rules audits clean. Reuses the Phase 06 allowed-colors logic.

(defn audit-violations
  [state]
  (let [check-colors? (atc/rule-enforced? state "token-only-colors")]
    (car/audit-violations
     (dsh/lookup-page-objects state)
     {:enforced (into #{} (filter #(atc/rule-enforced? state %)) ["token-only-colors" "layer-naming"])
      :allowed (when check-colors? (atc/allowed-colors state))
      :normalize atc/normalize-hex})))

(defn audit-file
  []
  (rx/of (car/audit-result (audit-violations @st/state))))

;; --- ask_user (the elicitation tool)
;;
;; The turn pauses on an ordinary tool call: the observable stores the
;; renderable questions where the panel can see them and completes only when
;; the user submits, so `run-turn` needs no notion of "waiting on a human".
;; The resolver callback is process state, not data — it lives in a module
;; atom; app-db holds only what the form renders. A cancelled turn
;; unsubscribes the tool observable, and the teardown clears the form: the
;; form must never outlive the call it belongs to.

(defonce ^:private pending-form-resolve* (atom nil))

(defn- set-pending-form
  "Publishes (or, with nil, clears) the open ask_user form for the current
  file under [:ai-panel <file-id> :pending-form]. Defined here rather than in
  data.workspace.ai-panel to keep this ns free of a require cycle (ai-panel →
  agent → agent-tools)."
  [form]
  (ptk/reify ::set-pending-form
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (if (some? form)
          (assoc-in state [:ai-panel file-id :pending-form] form)
          (update-in state [:ai-panel file-id] dissoc :pending-form))
        state))))

(defn submit-pending-form!
  "Resolves the open ask_user call with `payload` — the full tool result:
  {:answers {id value}}, plus :attachments/:images/:note when the user
  attached references (`run-tool` lifts :images into image blocks, exactly
  as for render_board). Called by the panel's form UI; a no-op when nothing
  is pending."
  [payload]
  (when-let [resolve @pending-form-resolve*]
    (reset! pending-form-resolve* nil)
    (resolve payload)))

(def ^:private max-questions 10)

(defn- questions-problem
  "Why `input` is not a usable ask_user payload, or nil when it is. Validated
  up front so the model gets an error naming the fix, not a broken form."
  [{:keys [questions]}]
  (cond
    (or (not (vector? questions)) (empty? questions))
    "ask_user needs a non-empty `questions` array"

    (> (count questions) max-questions)
    (str "ask_user allows at most " max-questions " questions per call — split the interview")

    :else
    (let [ids (map :id questions)]
      (cond
        (some #(or (not (string? %)) (str/blank? %)) ids)
        "every question needs a non-empty string `id`"

        (not= (count ids) (count (distinct ids)))
        "question `id`s must be unique"

        (some #(not (contains? #{"single" "multi" "text"} (:type %))) questions)
        "every question `type` must be \"single\", \"multi\" or \"text\""

        (some #(and (not= "text" (:type %)) (empty? (:options %))) questions)
        "single/multi questions need a non-empty `options` array"

        :else nil))))

(defn ask-user
  [input]
  (cond
    (questions-problem input)
    (rx/throw (ex-info (questions-problem input) {}))

    ;; one form at a time: a second concurrent call is a model error, and
    ;; failing it beats silently clobbering the form the user is filling in
    (some? (deref pending-form-resolve*))
    (rx/throw (ex-info "an ask_user form is already open — wait for its answers" {}))

    :else
    (rx/create
     (fn [subs]
       (reset! pending-form-resolve*
               (fn [payload]
                 (rx/push! subs payload)
                 (rx/end! subs)))
       (st/emit! (set-pending-form (select-keys input [:title :questions])))
       (fn []
         (reset! pending-form-resolve* nil)
         (st/emit! (set-pending-form nil)))))))

;; --- set_foundation (any named standing-context doc; US #38 — the vibes
;;     doc is the foundation named "Vibes"; the old set_design_doc tool is
;;     retired, this one covers it)

(defn set-foundation
  [{:keys [name doc]}]
  (let [file-id (:current-file-id @st/state)
        slug    (dd/slugify name)
        doc     (when (string? doc) (str/trim doc))]
    (cond
      (str/blank? slug)
      (rx/throw (ex-info (str "'" name "' does not make a usable foundation "
                              "name — use letters or digits")
                         {}))

      (nil? file-id)
      (rx/throw (ex-info "no file is open" {}))

      ;; empty means remove — the schema makes `doc` required, so an empty
      ;; string is the explicit "remove it" spelling, not an accident
      (str/blank? doc)
      (do (st/emit! (dd/clear-foundation file-id slug))
          (rx/of {:ok true :note (str "foundation '" (dd/display-name slug)
                                      "' removed")}))

      :else
      (if-let [problem (dd/doc-problem doc)]
        (rx/throw (ex-info problem {}))
        (do (st/emit! (dd/set-foundation file-id slug doc))
            (rx/of {:ok true
                    :chars (count doc)
                    :note (str "foundation '" (dd/display-name slug) "' saved "
                               "— in your instructions from the next turn on")}))))))

;; --- Page-fetch errors
;;
;; `explore_design`, `fetch_page` and `critique_design` run in the agent
;; service; the workspace keeps the two web tools that read no page text
;; through a model, `get_page_meta` and `screenshot_page`.

(def ^:private fetch-page-error-hints
  {:ssrf-blocked-target
   "the host is private or blocked by this Penpot instance"
   :unable-to-fetch-page
   "the page could not be fetched (unreachable host, timeout, or error status)"
   :content-type-not-allowed
   "the url is not an html or plain-text page"})

(defn fetch-page-error-message
  "One-line agent-facing message for a page-fetch failure, prefixed with the
  tool that surfaced it. Public for tests."
  [tool code]
  (str tool ": "
       (or (get fetch-page-error-hints code)
           (str "the fetch failed" (when code (str " (" (name code) ")"))))
       "."))

;; --- get_page_meta
;;
;; The structured slice of the phase-04 RPC, without a model in between:
;; metadata is parsed fields (URLs, a hex, a title), not free-running prose,
;; so it doesn't warrant the digest containment fetch_page pays for. The page
;; TEXT still never enters the main conversation through this tool — it is
;; dropped server-side of the result map.

(defn get-page-meta
  [{:keys [url]}]
  (if-not (and (string? url) (re-matches atc/http-url-re url))
    (rx/throw (ex-info (str "get_page_meta: url must be an absolute http(s) "
                            "URL, e.g. https://example.com")
                       {}))
    (->> (rp/cmd! :fetch-web-page {:url url})
         (rx/map
          (fn [{:keys [title meta]}]
            {:title title
             :meta meta
             :note (str "metadata only — fetch_page answers content "
                        "questions, screenshot_page shows the visual")}))
         (rx/catch
          (fn [cause]
            (rx/throw (ex-info (fetch-page-error-message
                                "get_page_meta" (:code (ex-data cause)))
                               {:cause-hint (ex-message cause)})))))))

;; --- screenshot_page
;;
;; Rides the exporter's :screenshot-url cmd (phase 06 — pooled Chromium with
;; its own private-network guard) through the same `/api/export` door the
;; export flow uses. The PNG returns as a real image block on the `:images`
;; key (the render_board path), which agent.cljs drops after one round.

(def ^:private max-screenshot-b64-chars
  "Budget for one screenshot inside the 4M-char RPC payload cap — leaves room
  for history alongside (a viewport shot is ~100-500k; a photographic
  full-page capture is what trips this)."
  1600000)

(defn data-url->b64
  "The base64 payload of a data: URL. Public for tests."
  [durl]
  (subs durl (inc (str/index-of durl ","))))

(defn screenshot-size-problem
  "Message when an encoded screenshot exceeds the payload budget, else nil.
  Public for tests."
  [b64]
  (when (> (count b64) max-screenshot-b64-chars)
    (str "screenshot_page: the capture is too large to attach — retry "
         "without fullPage: true, or screenshot a more specific url")))

(def ^:private screenshot-error-hints
  {:blocked-host "the host is private or blocked by this Penpot instance"
   :authentication-required "your session was not accepted by the screenshot service"
   :invalid-url "the url must be absolute http(s)"
   :unable-to-load-page "the page could not be loaded"
   :timeout "the screenshot service is busy — try again shortly"
   :browser-not-ready "the screenshot service is busy — try again shortly"
   ;; a screenshot is admitted by the same scheduler as an export, so a busy
   ;; exporter turns it away rather than queueing it behind every export
   :queue-full "the export service is saturated — try again shortly"})

(defn screenshot-error-message
  "One-line agent-facing message for a screenshot failure. Public for tests."
  [code]
  (str "screenshot_page: "
       (or (get screenshot-error-hints code)
           (str "the capture failed" (when code (str " (" (name code) ")"))))
       "."))

(defn screenshot-page
  [{:keys [url] :as input}]
  (if-not (and (string? url) (re-matches atc/http-url-re url))
    (rx/throw (ex-info (str "screenshot_page: url must be an absolute http(s) "
                            "URL, e.g. https://example.com")
                       {}))
    (->> (rp/cmd! :export {:cmd :screenshot-url
                           :url url
                           :full-page (boolean (:fullPage input))
                           :wait true
                           :blob? true})
         (rx/mapcat wapi/read-file-as-data-url)
         (rx/map
          (fn [durl]
            (let [b64 (data-url->b64 durl)]
              (when-let [problem (screenshot-size-problem b64)]
                (throw (ex-info problem {})))
              {:images [{:mtype "image/png" :data b64}]
               :url url
               :fullPage (boolean (:fullPage input))
               :note (str "screenshot attached — visible this round only; "
                          "call again to look again")})))
         (rx/catch
          (fn [cause]
            (let [code (:code (ex-data cause))]
              (rx/throw
               (if (some? code)
                 (ex-info (screenshot-error-message code)
                          {:cause-hint (ex-message cause)})
                 cause))))))))
