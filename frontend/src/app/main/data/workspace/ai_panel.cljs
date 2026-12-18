;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.data.workspace.ai-panel
  "Open/closed state for the All-In Penpot (Agents) panel.

  The state is bound to the file and kept in root app state under
  `[:ai-panel <file-id> :open?]` — like `[:recent-colors <file-id>]`. It is
  in-memory only (never persisted): it survives in-app navigation between
  pages/boards and dashboard round-trips (`finalize-workspace` does not
  dissoc it, `initialize-workspace` does not reseed it), and a hard browser
  refresh resets it to closed. Chat content persistence is handled
  separately (phase 05; hard-refresh survival is story #5)."
  (:require
   [app.common.agent.read :as car]
   [app.common.data.macros :as dm]
   [app.common.uuid :as uuid]
   [app.main.data.agent-access :as agent-access]
   [app.main.data.ai-providers :as dai]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.session-actor :as sa]
   [app.main.data.workspace.agent :as agent]
   [app.main.data.workspace.agent-chats :as agent-chats]
   [app.main.data.workspace.agent-remote :as agent-remote]
   [app.main.data.workspace.agent-skills :as ask]
   [app.main.data.workspace.agent-tools :as at]
   [app.main.data.workspace.session-events :as se]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(defn- open?
  [state]
  (when-let [file-id (:current-file-id state)]
    (dm/get-in state [:ai-panel file-id :open?])))

(defn- set-open
  [state open?]
  (if-let [file-id (:current-file-id state)]
    ;; the panel never opens while the agent is off, whatever asks for it
    ;; (header button, shortcut, another event)
    (assoc-in state [:ai-panel file-id :open?]
              (and (boolean open?)
                   (agent-access/agent-enabled? state file-id)))
    state))

;; Every event here that calls a model checks this first, with file scope:
;; while the agent is off for the user in this file, none of them sends a
;; request (see `app.main.data.agent-access`).
(defn- agent-on?
  [state]
  (agent-access/agent-enabled? state (:current-file-id state)))

(declare start-watcher)
(declare stop-watcher)

(defn close-panel
  []
  (ptk/reify ::close-panel
    ptk/UpdateEvent
    (update [_ state]
      (set-open state false))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (stop-watcher)))))

(defn toggle-panel
  []
  (ptk/reify ::toggle-panel
    ptk/UpdateEvent
    (update [_ state]
      (set-open state (not (open? state))))

    ;; potok runs `update` before `watch` on the same event, so `state` here
    ;; already reflects the toggle: open → start the violations watcher,
    ;; closed → stop it. Toggle semantics guarantee we never start twice.
    ptk/WatchEvent
    (watch [_ state _]
      (if (open? state)
        (rx/of (start-watcher))
        (rx/of (stop-watcher))))))

;; --- Skills-tab list filter (US #30)
;;
;; In-memory only, on purpose: it persists within the session (survives tab
;; switches + panel close/reopen) but resets to :enabled on reload — deliberately
;; unlike the localStorage-backed prefs. `refs/skills-filter` reads it, defaulting
;; to :enabled when unset.

(defn set-skills-filter
  "Set the Skills-tab list filter for this session (`:all` | `:enabled`)."
  [filter]
  (ptk/reify ::set-skills-filter
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :skills-filter filter))))

;; --- Chat transcript
;;
;; Per-file, in-memory chat messages (`[:ai-panel <file-id> :messages]`, a
;; vector of `{:role :content}`). Persists across navigation like the open
;; state; hard-refresh survival is out of scope here (story #5). The live
;; agent turn that produces assistant replies is the native agent in
;; `app.main.data.workspace.agent` — a separate plan; this only stores/renders
;; messages.

(defn append-message
  "`images` (a vector of `{:mtype :data}`) is rendered in the user's own bubble.
  The transcript must not lie about what was sent: if the image left the
  browser, the user needs to see that it did."
  ([role content] (append-message role content nil))
  ([role content images]
   (ptk/reify ::append-message
     ptk/UpdateEvent
     (update [_ state]
       (if-let [file-id (:current-file-id state)]
         (update-in state [:ai-panel file-id :messages]
                    (fnil conj []) (cond-> {:role role :content content}
                                     (seq images) (assoc :images images)))
         state)))))

(defn append-delta
  "Appends streamed text to the open assistant bubble, opening one first if the
  round hasn't produced text yet.

  That fallback is the bubble's start signal — after a user message or a run of
  tool chips the last message isn't an assistant one, so the round's first
  delta opens a fresh bubble and the rest extend it. Updating the last message
  in place is O(1) on a vector, so text can arrive token by token without
  rebuilding the transcript."
  [text]
  (ptk/reify ::append-delta
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :messages]
                   (fn [messages]
                     (let [messages (vec messages)
                           idx      (dec (count messages))]
                       (if (and (>= idx 0) (= "assistant" (:role (nth messages idx))))
                         (update messages idx update :content str text)
                         (conj messages {:role "assistant" :content text})))))
        state))))

(defn append-thinking-delta
  "Appends streamed thinking to the open `thinking` row, opening one first if
  this round hasn't thought yet — the same tail-update dance as `append-delta`.
  A `thinking` row renders collapsed behind a summary (like a tool group), so
  the process is readable without dominating the transcript."
  [text]
  (ptk/reify ::append-thinking-delta
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :messages]
                   (fn [messages]
                     (let [messages (vec messages)
                           idx      (dec (count messages))]
                       (if (and (>= idx 0) (= "thinking" (:role (nth messages idx))))
                         (update messages idx update :content str text)
                         (conj messages {:role "thinking" :content text})))))
        state))))

(defn append-tool
  "Appends a tool-call marker to the rendered transcript (a chip).

  Takes the turn event itself (minus `:kind`) rather than positional args —
  it already carries everything the chip shows, and new fields come for free."
  [{:keys [status rule detail input result] tool-name :name}]
  (ptk/reify ::append-tool
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :messages]
                   (fnil conj []) {:role "tool"
                                   :name tool-name
                                   :status (some-> status name)
                                   :rule rule
                                   :detail detail
                                   :input input
                                   :result result})
        state))))

(defn- store-history
  "Persists the canonical turn history (with tool_use/tool_result blocks) so
  the next turn carries full context — the rendered transcript can't
  reconstruct it."
  [history]
  (ptk/reify ::store-history
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :history] history)
        state))))

(defn set-busy
  [busy?]
  (ptk/reify ::set-busy
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :busy?] busy?)
        state))))

(declare accumulate-usage)

(defn accumulate-review-usage
  "Meter a session review's spend on the panel's existing spend meter. A review
  is a real model call on the user's key, so it belongs in the same total as
  everything else rather than being invisible."
  [usage]
  (accumulate-usage usage))

(defn- accumulate-usage
  "Adds one round's token usage into the file's running spend meter total."
  [usage]
  (ptk/reify ::accumulate-usage
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :usage] agent/add-usage usage)
        state))))

;; Starting fresh is `agent-chats/new-chat` — non-destructive now that
;; conversations persist (the old one stays in the file's saved list). The
;; destructive clear-chat this replaced is gone with it.

(defn dismiss-observer
  "Wave off the Observer notification for `skill` (issue #37) until its findings
  change: remembers `signature` — a stable hash of the skill's current violation
  set — so the card stays hidden while the exact same set holds, and re-appears
  on its own the moment new violations arrive (a different signature). Per-file,
  in-memory, like the transcript."
  [skill signature]
  (ptk/reify ::dismiss-observer
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :observer-dismissed skill] signature)
        state))))

;; --- Live violations watcher (auto-fix)
;;
;; Keeps `[:ai-panel <file-id> :violations]` current while the panel is open:
;; every mutation flows through `dch/commit` (an IDeref event carrying
;; `:redo-changes`), so the watcher filters those off the global stream,
;; debounces, and re-runs the deterministic scan (`at/audit-violations`).
;; The scan is over CURRENT state, so deletions and user corrections prune
;; themselves — there is no ledger to invalidate. Deliberately re-scans the
;; whole page (≤1000 shapes, pure in-memory) rather than scoping to touched
;; ids; the `:dirty-ids` set exists only to keep the semantic tick's LLM
;; payload small (phase 05), never for correctness.
;;
;; Consent = panel open: `toggle-panel`/`close-panel` start and stop the
;; subscription, and the update events additionally no-op while the panel is
;; closed so a stray subscription can never churn state for a file whose
;; panel the user is not looking at.

(def ^:private watcher-debounce-ms 500)

;; the semantic tick's idle window and per-request shape cap (see the
;; "Semantic audit tick" section below)
(def ^:private tick-idle-ms 4000)
(def ^:private max-tick-shapes 50)

(defn refresh-violations
  "Recompute the deterministic violations for the current file. Prunes ids
  from `:dirty-ids` that no longer exist (deleted shapes must not ride into
  a semantic tick) and semantic verdicts whose shape is gone."
  []
  (ptk/reify ::refresh-violations
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)]
        (if (and file-id (open? state))
          (update-in state [:ai-panel file-id]
                     (fn [panel]
                       (let [objects (dsh/lookup-page-objects state)]
                         (-> panel
                             (assoc :violations (at/audit-violations state))
                             (update :dirty-ids
                                     (fn [ids]
                                       (into #{} (filter #(contains? objects %)) ids)))
                             (update :semantic-violations
                                     (fn [old]
                                       (filterv #(contains? objects (uuid/parse* (:shapeId %)))
                                                (or old []))))))))
          state)))))

(defn- track-dirty
  "Accumulate touched shape ids for the semantic tick (phase 05)."
  [ids]
  (ptk/reify ::track-dirty
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)]
        (if (and file-id (agent-access/panel-open? state) (seq ids))
          (update-in state [:ai-panel file-id :dirty-ids] (fnil into #{}) ids)
          state)))))

(defn- stop-watcher
  []
  (ptk/reify ::stop-watcher))

(defn- seed-enforced-rules
  "Populate the file's `:enforced-rules` from the enabled skills' declared
  `:rule`s — but only when nothing has set them yet (a test, or a future
  real per-file resolution wins over the seed)."
  []
  (ptk/reify ::seed-enforced-rules
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :enforced-rules]
                   (fn [rules] (or rules (ask/watched-rules state))))
        state))))

(declare run-semantic-tick)

(defn- start-watcher
  "Subscribe to commits until `::stop-watcher`. Seeds the enforced rules and
  emits an immediate initial scan (a file can already be messy when the panel
  opens), tracks dirty ids per commit, and re-scans debounced. A longer idle
  debounce drives the semantic tick — its own guards decide whether a request
  actually goes out."
  []
  (ptk/reify ::start-watcher
    ptk/WatchEvent
    (watch [_ state stream]
      ;; never starts while the agent is off for the user in this file, and
      ;; stops when it is switched off (account or file)
      (if-not (agent-on? state)
        (rx/empty)
        (let [stopper (rx/filter #(or (ptk/type? ::stop-watcher %)
                                      (ptk/type? agent-access/turned-off %))
                                 stream)
              commits (->> stream
                           (rx/filter (ptk/type? ::dch/commit))
                           (rx/map deref))]
          (->> (rx/merge
                (rx/of (seed-enforced-rules) (refresh-violations))
                (->> commits
                     (rx/map (fn [{:keys [redo-changes]}]
                               (track-dirty (se/touched-shape-ids redo-changes)))))
                (->> commits
                     (rx/debounce watcher-debounce-ms)
                     (rx/map (fn [_] (refresh-violations))))
                (->> commits
                     (rx/debounce tick-idle-ms)
                     (rx/map (fn [_] (run-semantic-tick)))))
               (rx/take-until stopper)))))))

;; --- Semantic audit tick (model-backed detection)
;;
;; Judgement the deterministic scan cannot make — "is `final-v2-copy` a good
;; layer name?" — under a hard request budget: AT MOST ONE detection request
;; in flight, ever. When the file has been idle `tick-idle-ms` and nothing is
;; outstanding, one buffered call on the skill's declared cheap model carries
;; ALL dirty shapes × ALL `detect: \"model\"` skills; edits that land
;; mid-flight simply rejoin the dirty set for the next tick. Request rate is
;; bounded by quiet periods, never by edit volume — if this ever feels
;; chatty, lengthen the idle window; never parallelize ticks.
;;
;; The tick asks for a verdict on EVERY dirty shape (passes included), so a
;; previously-flagged shape the user fixed is cleared by the same response
;; that judged it — evaluation is the invalidation path; there is no second
;; bookkeeping mechanism.
;;
;; Only shapes a fixed rule cannot settle go out: `model-check-filters`
;; names, per rule, the shapes worth a model's verdict (a rule absent here
;; sends them all). Asked about a text layer, a component copy or `card-grid`,
;; the model flagged valid names; its verdict on such a shape is dropped too.

(def ^:private model-check-filters
  {"layer-naming" car/layer-name-needs-model?})

(defn- wanted-by?
  "Whether `skill`'s model check judges `shape`."
  [objects skill shape]
  ((get model-check-filters (:rule skill) (constantly true)) objects shape))

(defn- model-detect-skills
  [state]
  (->> (ask/enabled-skills state)
       (filter #(and (= "observer" (:reactive %))
                     (= "model" (:detect %))))
       (vec)))

(defn- state-pool
  "The enabled provider models as `{:provider :model}` entries — the
  data-side twin of the panel's `provider-pool`."
  [state]
  (vec (for [[_ status] (:ai-providers state)
             model (:enabled-models status)
             :when (dai/selectable? (:provider status) model)]
         {:provider (:provider status) :model model})))

(defn- helper-entry
  "The user's helper model as a pool entry, or nil when they chose none."
  [state]
  (some (fn [[_ {:keys [provider helper-model]}]]
          (when (string? helper-model) {:provider provider :model helper-model}))
        (:ai-providers state)))

(defn- tick-settings
  "The model the watcher's tick runs on: the user's helper when they chose
  one, else the pool entry for the first model a model-detect skill declares.
  Nil when there is neither — and then no tick fires at all: the semantic
  tier never silently falls back to an expensive chat model."
  [state skills]
  (or (helper-entry state)
      (->> skills
           (keep :model)
           (distinct)
           (keep (fn [m] (some #(when (= m (:model %)) %) (state-pool state))))
           (first))))

(def ^:private tick-system
  (str "You audit design-file shapes against rules. Judge only; never chat. "
       "Reply with a raw JSON array and nothing else — no prose, no code fences."))

(defn- tick-user-text
  [skills shapes]
  (str "Evaluate every shape against every skill below. Return a JSON array "
       "with one entry PER shape PER skill: "
       "[{\"shapeId\": \"…\", \"skill\": \"<skill name>\", \"ok\": true|false, "
       "\"reason\": \"…\"}]. `ok` is true when the shape passes; keep reasons "
       "under 12 words.\n\nSkills:\n"
       (str/join "\n" (map (fn [s] (str "- " (:name s) ": " (:what s))) skills))
       "\n\nShapes:\n"
       (js/JSON.stringify (clj->js shapes))))

(defn- parse-verdicts
  "The model's reply → verdict maps; nil when it is not the JSON we asked
  for. Tolerates code fences (models add them under protest)."
  [text]
  (try
    (let [text (-> (or text "")
                   (str/replace #"^\s*```(json)?" "")
                   (str/replace #"```\s*$" "")
                   (str/trim))
          data (js->clj (js/JSON.parse text) :keywordize-keys true)]
      (when (sequential? data)
        (vec data)))
    (catch :default _ nil)))

(defn- set-tick-busy
  [busy?]
  (ptk/reify ::set-tick-busy
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :tick-busy?] (boolean busy?))
        state))))

(defn- consume-dirty
  [ids]
  (ptk/reify ::consume-dirty
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :dirty-ids]
                   (fn [dirty] (reduce disj (or dirty #{}) ids)))
        state))))

(defn- apply-semantic-verdicts
  "Replace the semantic violations for the evaluated ids with what the tick
  found: failing verdicts become violations (tagged `:semantic`), passing
  ones clear any previous flag on that shape."
  [evaluated-ids verdicts skills]
  (ptk/reify ::apply-semantic-verdicts
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)]
        (if-not file-id
          state
          (let [objects   (dsh/lookup-page-objects state)
                skill-of  (into {} (map (juxt :name identity)) skills)
                evaluated (into #{} (map str) evaluated-ids)
                fresh     (->> verdicts
                               (keep (fn [{:keys [shapeId skill ok reason]}]
                                       (when (and (false? ok)
                                                  (contains? evaluated shapeId))
                                         (when-let [skill (get skill-of skill)]
                                           (when-let [shape (get objects (uuid/parse* shapeId))]
                                             (when (and (:rule skill)
                                                        (wanted-by? objects skill shape))
                                               {:rule (:rule skill)
                                                :shapeId shapeId
                                                :shapeName (:name shape)
                                                :reason (or reason "flagged by semantic check")
                                                :semantic true}))))))
                               (vec))]
            (update-in state [:ai-panel file-id :semantic-violations]
                       (fn [old]
                         (-> (remove #(contains? evaluated (:shapeId %)) (or old []))
                             (concat fresh)
                             (vec))))))))))

(defn- run-semantic-tick
  "Fire ONE batched detection request if — and only if — there is something
  to judge and nothing already in flight. Re-arms itself after a response so
  overflow (>`max-tick-shapes`) and mid-flight edits drain without waiting
  for another idle window; the guards end the loop when the set runs dry."
  []
  (ptk/reify ::run-semantic-tick
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id  (:current-file-id state)
            panel    (dm/get-in state [:ai-panel file-id])
            skills   (model-detect-skills state)
            settings (tick-settings state skills)]
        (if-not (and file-id (agent-access/panel-open? state) (seq (:dirty-ids panel))
                     (seq skills) settings (not (:tick-busy? panel)))
          (rx/empty)
          (let [objects (dsh/lookup-page-objects state)
                ids     (vec (take max-tick-shapes (:dirty-ids panel)))
                shapes  (->> ids
                             (keep (fn [id]
                                     (when-let [shape (get objects id)]
                                       (when (some #(wanted-by? objects % shape) skills)
                                         {:shapeId (str id)
                                          :name (:name shape)
                                          :type (name (:type shape))}))))
                             (vec))]
            (if-not (seq shapes)
              ;; nothing left for the model (deleted, or settled by a fixed
              ;; rule): consume, clear the old flags of what was taken, and
              ;; go on with any overflow
              (rx/of (consume-dirty ids)
                     (apply-semantic-verdicts ids [] skills)
                     (run-semantic-tick))
              (rx/concat
               (rx/of (set-tick-busy true) (consume-dirty ids))
               (->> (agent/detect-round settings tick-system (tick-user-text skills shapes))
                    (rx/mapcat
                     (fn [{:keys [text usage]}]
                       (let [verdicts (parse-verdicts text)]
                         (rx/from
                          (cond-> [(accumulate-usage usage)]
                            verdicts (conj (apply-semantic-verdicts ids verdicts skills)))))))
                    ;; a background tick must never toast: log and move on —
                    ;; the shapes stay judged-by-regex-only until the next one
                    (rx/catch (fn [cause]
                                (.warn js/console "semantic tick failed" cause)
                                (rx/empty))))
               (rx/of (set-tick-busy false) (run-semantic-tick))))))))))

;; --- Fix it now
;;
;; The strip's action: a VISIBLE user-style message into the current
;; conversation (user decision 2026-07-16 — the transcript stays honest about
;; what ran and where the spend went; never a second session, never a hidden
;; turn). Shape ids are resolved at click time so the agent fixes the listed
;; shapes instead of spending a tool round re-discovering them. If a turn is
;; already running the composed message parks in a one-slot pending queue
;; that the panel drains when the turn ends.

(def ^:private max-fix-ids 20)

;; A semantic (✦) flag is a model's opinion about a name someone may have
;; chosen on purpose: the agent proposes and waits, never applies.
(def ^:private review-instructions
  {"layer-naming"
   (str "These names were flagged by a model check, not by the default-name "
        "rule, and may be deliberate: propose a semantic name for each and "
        "wait for approval before renaming.")})

(def ^:private default-review-instruction
  "These were flagged by a model check and may be deliberate: propose each change and wait for approval.")

(def ^:private fix-instructions
  {"layer-naming"
   "Rename each to a semantic layer name (auto-fix safe set) and apply directly."
   "token-only-colors"
   (str "Where a raw color exactly equals an existing token's resolved value, "
        "swap it for that token and apply directly (loss-less); anything that "
        "needs a judgement call, propose it and wait for approval.")})

(defn compose-fix-message
  "The Fix-it-now message for a violations subset, grouped per rule, with a
  rule's semantic (model) flags in a group of their own that asks for review
  instead of a direct fix. The id
  list is capped — overflow is named explicitly so truncation never reads as
  \"that was everything\"; `audit_file` at the end is verification, not
  discovery."
  [violations]
  (let [body (->> violations
                  (group-by (juxt :rule #(if (:semantic %) 1 0)))
                  (sort-by key)
                  (map (fn [[[rule semantic] vs]]
                         (let [n    (count vs)
                               ids  (map :shapeId (take max-fix-ids vs))
                               more (- n max-fix-ids)]
                           (str (if (pos? semantic) "Review the " "Fix the ")
                                n " " rule (if (pos? semantic) " flag" " violation")
                                (when (> n 1) "s")
                                " on these shapes: " (str/join ", " ids)
                                (when (pos? more)
                                  (if (pos? semantic)
                                    (str " (+" more " more, listed in the panel)")
                                    (str " (+" more " more — find them with audit_file)")))
                                ". "
                                (if (pos? semantic)
                                  (get review-instructions rule default-review-instruction)
                                  (get fix-instructions rule "Fix them according to the rule."))))))
                  (str/join "\n\n"))]
    (str body "\n\nWhen done, run audit_file to confirm the set is clear.")))

(defn fix-settings
  "Settings for a Fix-it-now turn: the first violated rule whose auto-fix
  skill declares a `:model` present in the user's pool wins — so ambient
  fixes run on the cheap model the skill asked for — otherwise the panel's
  current settings. Pure; nil pool entries never match."
  [violations pool panel-settings]
  (or (->> violations
           (map :rule)
           (distinct)
           (keep ask/rule-fix-model)
           (keep (fn [model] (some #(when (= model (:model %)) %) pool)))
           (first))
      panel-settings))

(defn set-pending-fix
  "Park a Fix-it-now message composed while a turn is running; the panel
  drains it when the turn ends. One slot — a newer fix replaces the queued
  one rather than stacking. `settings` are resolved at compose time so the
  queued fix still runs on the skill's declared model."
  [text settings]
  (ptk/reify ::set-pending-fix
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :pending-fix] {:text text :settings settings})
        state))))

(defn clear-pending-fix
  []
  (ptk/reify ::clear-pending-fix
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id] dissoc :pending-fix)
        state))))

(defn seed-composer
  "Prefills the chat composer with `text` (nil clears the seed) — how the
  vibes view's \"set the vibes\" / \"re-run interview\" buttons hand the chat
  a ready-to-send trigger. The user still sends it themselves; nothing fires
  behind their back."
  [text]
  (ptk/reify ::seed-composer
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (if (some? text)
          (assoc-in state [:ai-panel file-id :composer-seed] text)
          (update-in state [:ai-panel file-id] dissoc :composer-seed))
        state))))

(defn cancel-turn
  "Stops the running turn. `send-message` watches the event stream for this."
  []
  (ptk/reify ::cancel-turn))

(defn decide-comment
  "Settles the comment the agent offered someone who may only view the file
  (#154): `decision` is :post, :copy or :cancel. Leaves `summary`, what
  became of it, in the transcript as a note. The offer itself is cleared by
  the tool observable's own completion path."
  [decision summary]
  (ptk/reify ::decide-comment
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :messages]
                   (fnil conj []) {:role "note" :content summary})
        state))

    ptk/EffectEvent
    (effect [_ _ _]
      (at/decide-pending-comment! decision))))

(defn submit-form
  "Resolves the open ask_user form with `payload` — the full tool result the
  form UI assembled ({:answers …}, plus :attachments/:images/:note when
  references were attached) — and leaves `summary`, its compact human
  rendering, in the transcript as the user's bubble (with the attached
  thumbnails: the transcript must not hide what was sent). The pending turn
  resumes with the payload as the tool result; the form state itself is
  cleared by the tool observable's own completion path."
  [payload summary]
  (ptk/reify ::submit-form
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (update-in state [:ai-panel file-id :messages]
                   (fnil conj []) (cond-> {:role "user" :content summary}
                                    (seq (:images payload))
                                    (assoc :images (:images payload))))
        state))

    ptk/EffectEvent
    (effect [_ _ _]
      (at/submit-pending-form! payload))))

(defn- set-checkpoint
  "Sets (or, with nil, clears) the pending runaway checkpoint for this file:
  `{:rounds :usage :history :settings}` — everything a resume needs, stashed
  at pause time so the turn continues on the settings it was running with."
  [cp]
  (ptk/reify ::set-checkpoint
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (if (some? cp)
          (assoc-in state [:ai-panel file-id :checkpoint] cp)
          (update-in state [:ai-panel file-id] dissoc :checkpoint))
        state))))

;; --- Taking the agent's last turn back
;;
;; What the agent changes on the server is not in the user's undo history: it
;; arrives like another collaborator's edit. So a turn that changed the file
;; ends with an offer to revert it. `[:ai-panel <file-id> :revert]` holds the
;; offer: `{:turn-id :count :state}`, where `:state` is `:offered`,
;; `:conflict` (something the turn touched was edited since — `:shapes` names
;; it, `:unknown` says it could not be told), or `:reverted` (and `:turn-id` is
;; then the revert itself, so it can be taken back the same way).

(defn- set-revert
  [offer]
  (ptk/reify ::set-revert
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (if (some? offer)
          (assoc-in state [:ai-panel file-id :revert] offer)
          (update-in state [:ai-panel file-id] dissoc :revert))
        state))))

(defn- offer-revert
  "After a turn: offers to revert it when it changed the file and can be
  taken back."
  []
  (ptk/reify ::offer-revert
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            turn-id (some-> @agent-remote/last-turn-ref* parse-uuid)]
        (if (or (nil? file-id) (nil? turn-id))
          (rx/empty)
          (->> (rp/cmd! :get-agent-changes {:file-id file-id :turn-id turn-id})
               (rx/map (fn [rows]
                         (set-revert
                          (when (and (seq rows)
                                     (every? :can-revert rows)
                                     (every? (comp nil? :reverted-at) rows))
                            {:turn-id turn-id :count (count rows) :state :offered}))))
               ;; an offer that cannot be made is no reason to disturb the turn
               (rx/catch (fn [_] (rx/empty)))))))))

(defn dismiss-revert
  []
  (set-revert nil))

(defn revert-turn
  "Reverts the offered turn. `force?` goes ahead although something the turn
  touched was edited since."
  ([] (revert-turn false))
  ([force?]
   (ptk/reify ::revert-turn
     ptk/WatchEvent
     (watch [_ state _]
       (let [file-id (:current-file-id state)
             offer   (dm/get-in state [:ai-panel file-id :revert])]
         (if (nil? offer)
           (rx/empty)
           ;; the user's own last edits are saved first: the revert has to
           ;; see them to say what it would overwrite
           (->> (agent-remote/save-pending)
                (rx/mapcat (fn [_]
                             (rp/cmd! :revert-agent-turn (cond-> {:file-id file-id :turn-id (:turn-id offer)}
                                                           force? (assoc :force true)))))
                (rx/map (fn [out]
                          (cond
                            (:conflict out)
                            (set-revert (assoc offer
                                               :state :conflict
                                               :shapes (mapv :name (:shapes out))
                                               :unknown (boolean (:unknown out))))

                            ;; taking a revert back leaves nothing to offer
                            (= :reverted (:state offer))
                            (set-revert nil)

                            :else
                            (set-revert {:turn-id (:turn-id out)
                                         :count (:count offer)
                                         :state :reverted}))))
                (rx/catch (fn [cause]
                            (rx/of (set-revert nil)
                                   (append-message "assistant"
                                                   (dm/str "⚠️ " (or (:hint (ex-data cause))
                                                                     (ex-message cause)
                                                                     "the turn could not be reverted")))))))))))))

(defn- turn-stream
  "The shared run→panel pipeline behind a fresh turn (`send-message`) and a
  checkpoint resume (`continue-turn`): maps agent turn events onto transcript
  events, stores the history when the turn ends or pauses, and closes a
  cancelled turn's history off. `seed` is a resume's cumulative
  `{:rounds :usage}` so the next checkpoint reports whole-turn figures."
  [settings history system stream _seed]
  ;; switching the agent off stops the turn like a cancel: no more rounds
  (let [stopper (rx/filter #(or (ptk/type? ::cancel-turn %)
                                (ptk/type? agent-access/turned-off %))
                           stream)
        ;; the turn's history as it grows, so a cancel can close it off;
        ;; seeded so it survives an early stop
        latest* (atom history)
        ;; tells "ran to completion / paused / errored" apart from "cancelled"
        ;; — `take-until` completes the stream either way
        ended?* (atom false)]
    (rx/concat
     ;; `take-until` wraps the pipeline, errors included; `set-busy false`
     ;; must stay outside it or a cancel leaves the panel stuck busy
     (->> (agent-remote/run-turn settings history system)
          (rx/mapcat (fn [ev]
                       (case (:kind ev)
                         :assistant       (rx/of (append-message "assistant" (:text ev)))
                         :assistant-delta (rx/of (append-delta (:text ev)))
                         :thinking-delta  (rx/of (append-thinking-delta (:text ev)))
                         :tool         (rx/of (append-tool (dissoc ev :kind)))
                         :note         (rx/of (append-message "note" (:text ev)))
                         :usage        (rx/of (accumulate-usage (:usage ev)))
                         :turn-history (do (reset! latest* (:history ev))
                                           (rx/empty))
                         ;; a checkpoint history ends in tool-results — already
                         ;; closed, so it is stored as-is and resumable as-is
                         :checkpoint   (do (reset! ended?* true)
                                           (rx/of (store-history (:history ev))
                                                  (set-checkpoint
                                                   (-> (select-keys ev [:rounds :usage :history])
                                                       (assoc :settings settings)))))
                         :done         (do (reset! ended?* true)
                                           (rx/of (store-history (:history ev))
                                                  (offer-revert)))
                         (rx/empty))))
          (rx/catch (fn [cause]
                      (reset! ended?* true)
                      (let [data (ex-data cause)
                            msg  (or (:hint data)
                                     (some-> (:code data) name)
                                     (ex-message cause)
                                     "request failed")]
                        (rx/of (append-message "assistant" (dm/str "⚠️ " msg))))))
          (rx/take-until stopper))

     ;; deferred: `concat` subscribes here only once the turn is over, so
     ;; the atoms have settled by the time this decides what happened.
     ;; `persist-chat` runs on every path — the turn boundary is the save
     ;; point, and a cancelled or checkpoint-paused turn is part of the
     ;; conversation too.
     (->> (rx/of ::end)
          (rx/mapcat (fn [_]
                       ;; the turn is over on every path (done / checkpoint /
                       ;; cancel / error): release the acting-agent marker so a
                       ;; human edit right after the turn is recorded as theirs.
                       ;; Belt to session-actor's own expiry braces — a cancel
                       ;; mid-tool never reaches `end-agent-action!`.
                       ;;
                       ;; `release-actor!`, not `reset-actor!`: on the cancel
                       ;; path the agent's trailing reflow commit is already
                       ;; queued and is not cancelled with the turn, so a hard
                       ;; wipe here would stamp it `:who :user`. Release starts
                       ;; the same grace countdown a normal tool end would.
                       (sa/release-actor!)
                       (if @ended?*
                         (rx/of (set-busy false)
                                (agent-chats/persist-chat))
                         (rx/of (append-message "assistant" "⏹ Stopped.")
                                (store-history (agent/cancel-history @latest*))
                                (set-busy false)
                                (agent-chats/persist-chat)))))))))

(defn send-message
  "Runs one user turn: appends the user message, runs the agent turn through
  the backend proxy (executing native tools between rounds), and streams the
  assistant reply + tool chips into the transcript. `context` is the current
  page + selection; it rides on the user message (the volatile slot) rather than
  the system prompt, which is the cached prefix — see `agent/user-content`. The
  full canonical history (with tool_use/tool_result blocks) is threaded across
  turns via `:history`.

  Cancellable via `cancel-turn`. A cancelled turn is still committed to the
  history — closed off by `agent/cancel-history` — because dropping it would
  leave the agent with no memory of an exchange the transcript still shows.

  `images` are base64 in memory and are never uploaded anywhere: they ride the
  turn and live only in this file's in-memory history, so a reload drops them."
  ([settings text context] (send-message settings text context nil))
  ([settings text context images]
   (ptk/reify ::send-message
     ptk/WatchEvent
     (watch [_ state stream]
       (if-not (agent-on? state)
         (rx/empty)
         (let [file-id (:current-file-id state)
               ;; the conversation the model sees lives in the agent service,
               ;; which condenses it itself; what is kept here is the readable
               ;; shadow the panel stores, held to a size
               prior   (agent/trim-history (vec (dm/get-in state [:ai-panel file-id :history])))
               ;; context rides on the user message (the volatile slot), while the
               ;; system prompt stays a stable, cacheable prefix built from `state`
               user-msg (cond-> {:role :user :text text :context context}
                          (seq images) (assoc :images images))
               ;; the loop and the real history live in the agent service,
               ;; keyed by the conversation id — so the id has to exist before
               ;; the first turn, not at the first save
               system   (agent/build-system-prompt state {:harness-skills? true})
               chat-id  (dm/get-in state [:ai-panel file-id :chat-id])
               session  (or chat-id (uuid/next))
               settings (assoc settings :service {:session-id session
                                                  :file-id file-id
                                                  :skills (ask/harness-skills state)})]
           (rx/concat
            (if (nil? chat-id)
              (rx/of (agent-chats/chat-id-allocated file-id session))
              (rx/empty))
            (rx/of (append-message "user" text images)
                   ;; a new message while a checkpoint is pending supersedes it —
                   ;; the stored history already contains the paused turn
                   (set-checkpoint nil)
                   ;; a new turn: the offer to revert the last one is gone
                   (set-revert nil)
                   (set-busy true))
            ;; first message of a conversation: one cheap tool-less round names
            ;; the matching playbook and injects it INTO the user message — the
            ;; method arrives with the task instead of gambling on a fetch (the
            ;; NYT session ran 133 rounds without one). Any failure degrades to
            ;; no injection.
            (->> (if (seq prior) (rx/of {}) (agent/match-playbook state text settings))
                 (rx/mapcat
                  (fn [{:keys [skill body usage]}]
                    ;; a matched BUILD playbook on a file with no standing
                    ;; direction also gets the anti-generic nudge — same
                    ;; volatile slot, zero extra rounds
                    (let [nudge    (when skill (agent/direction-nudge state skill))
                          user-msg (cond-> user-msg
                                     skill (assoc :playbook {:skill skill :body body})
                                     nudge (assoc :direction-nudge nudge))]
                      (when skill (at/note-playbook-loaded!))
                      (rx/concat
                       (if usage (rx/of (accumulate-usage usage)) (rx/empty))
                       (if skill
                         (rx/of (append-message "note" (dm/str "✦ Playbook loaded: " skill)))
                         (rx/empty))
                       (if nudge
                         (rx/of (append-message "note" "✦ Direction nudge: this file has no foundations yet"))
                         (rx/empty))
                       (turn-stream settings (conj prior user-msg) system stream nil)))))))))))))

(defn continue-turn
  "Resumes the turn paused at the runaway checkpoint (see
  `agent/checkpoint-due?`). The stored checkpoint history ends in tool-results,
  so the loop simply picks up where it stopped — no synthetic user message, the
  wire history must not grow. Counters carry over so the NEXT checkpoint
  reports whole-turn figures while earning a fresh allowance."
  []
  (ptk/reify ::continue-turn
    ptk/WatchEvent
    (watch [_ state stream]
      (if-not (agent-on? state)
        (rx/empty)
        (let [file-id (:current-file-id state)
              cp      (dm/get-in state [:ai-panel file-id :checkpoint])]
          (if-not cp
            (rx/empty)
            (rx/concat
             (rx/of (set-checkpoint nil)
                    (set-busy true))
             (turn-stream (:settings cp) (:history cp)
                          (agent/build-system-prompt state {:harness-skills? true})
                          stream
                          (select-keys cp [:rounds :usage])))))))))

(defn dismiss-checkpoint
  "Declines to continue past the checkpoint. The paused turn's history was
  stored (and the chat persisted) when it paused, so this only clears the
  pending state and seals the transcript with a visible stop — then persists
  again so the saved conversation carries the stop marker."
  []
  (ptk/reify ::dismiss-checkpoint
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (set-checkpoint nil)
             (append-message "assistant" "⏹ Stopped at the checkpoint.")
             (agent-chats/persist-chat)))))

;; --- Fresh-chat handoff
;;
;; Past `agent/handoff-notice-chars` the panel suggests summarizing into a NEW
;; chat: unlike auto-compaction (silent, in place, a backstop) this is the
;; user's call and leans on per-file chat management — the old conversation
;; stays whole in the saved list, and the new one starts from a working-memory
;; summary of ALL of it.

(defn dismiss-handoff-notice
  "Waves the suggestion off for this conversation. Cleared with the rest of
  the conversation-scoped state on new-chat/load-chat, so another long
  conversation gets its own notice."
  []
  (ptk/reify ::dismiss-handoff-notice
    ptk/UpdateEvent
    (update [_ state]
      (if-let [file-id (:current-file-id state)]
        (assoc-in state [:ai-panel file-id :handoff-dismissed] true)
        state))))

(defn summarize-into-new-chat
  "The notice's action: persist the current conversation as it stands, run one
  cheap summarizer round over ALL of it, and start a fresh chat seeded with
  the summary (`agent/handoff-seed`). Guarded by the UI against running turns.
  On failure nothing changes but a note — the user must never lose the working
  conversation to a failed optimization."
  []
  (ptk/reify ::summarize-into-new-chat
    ptk/WatchEvent
    (watch [_ state _]
      (if-not (agent-on? state)
        (rx/empty)
        (let [file-id (:current-file-id state)
              history (vec (dm/get-in state [:ai-panel file-id :history]))]
          (if (empty? history)
            (rx/of (agent-chats/new-chat))
            (rx/concat
             (rx/of (set-busy true)
                    ;; the old conversation's last word may be a note appended
                    ;; after its last turn-boundary save — persist before leaving
                    (agent-chats/persist-chat))
             (->> (agent/summarize-history history (first (state-pool state)))
                  (rx/mapcat
                   (fn [{:keys [text usage]}]
                     (rx/of (agent-chats/new-chat)
                            ;; after new-chat: the seed belongs to the NEW
                            ;; conversation, as does the summary round's spend
                            (store-history (agent/handoff-seed text))
                            (append-message "note" "✦ Fresh chat — carrying a summary of the previous conversation (the full version stays in your history)")
                            (accumulate-usage usage)
                            (set-busy false))))
                  (rx/catch
                   (fn [_]
                     (rx/of (append-message "note" "✦ Couldn't summarize — this conversation was left untouched")
                            (set-busy false))))))))))))
