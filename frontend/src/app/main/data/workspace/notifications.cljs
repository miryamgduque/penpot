;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.notifications
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dc]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.persistence :as dps]
   [app.main.data.plugins :as dpl]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.common :as dwc]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.texts :as dwt]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.globals :refer [global]]
   [app.util.mouse :as mse]
   [app.util.object :as obj]
   [app.util.rxops :as rxs]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [potok.v2.core :as ptk]))

;; FIXME: this ns should be renamed to something different

(declare process-message)
(declare handle-presence)
(declare handle-pointer-update)
(declare handle-file-change)
(declare handle-file-deleted)
(declare handle-file-restored)
(declare handle-library-change)
(declare handle-pointer-send)
(declare handle-recording-update)
(declare handle-join-file)
(declare reannounce-recording)
(declare handle-export-update)
(declare refresh-team-permissions)

(defn- resubscribed?
  "True when `event` is a new subscription to `file-id`, which a reload of
  the open file starts."
  [file-id event]
  (and (ptk/type? ::initialize event)
       (= file-id (:file-id (deref event)))))

(defn initialize
  "Subscribes to the notifications of `file-id` and its team until the file
  is left or a new subscription starts. A new subscription to the same file
  replaces this one, so a reload never doubles the handled messages."
  [team-id file-id]
  (ptk/reify ::initialize
    IDeref
    (-deref [_] {:file-id file-id})

    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopped-by  (volatile! nil)
            stopper     (->> stream
                             (rx/filter #(or (ptk/type? ::finalize %)
                                             (ptk/type? ::initialize %)))
                             (rx/tap #(vreset! stopped-by %)))
            profile-id (:profile-id state)
            organization-id (dm/get-in state [:teams team-id :organization :id])

            initmsg    [{:type :subscribe-file
                         :file-id file-id
                         :version (obj/get global "penpotVersion")}
                        {:type :subscribe-team
                         :team-id team-id}]

            endmsg     {:type :unsubscribe-file
                        :file-id file-id}

            stream     (->> (rx/merge
                             ;; Send the subscription message
                             (->> (rx/from initmsg)
                                  (rx/map dws/send))

                             ;; Subscribe to notifications of the subscription
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/message))
                                  (rx/map deref)
                                  (rx/filter (fn [{:keys [topic] :as msg}]
                                               (or (= topic uuid/zero)
                                                   (= topic profile-id)
                                                   (= topic team-id)
                                                   (= topic file-id)
                                                   (when (some? organization-id)
                                                     (= topic organization-id)))))
                                  (rx/map process-message))

                             ;; On reconnect, send again the subscription messages
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/opened))
                                  (rx/mapcat #(->> (rx/from initmsg)
                                                   (rx/map dws/send))))

                             ;; ...and say again that we are recording. Our
                             ;; disconnect made every peer clear us, and the
                             ;; re-subscription above does not carry it back.
                             ;; No ordering constraint: `handle-recording-update`
                             ;; accepts an id it has not met yet.
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/opened))
                                  (rx/map (fn [_] (reannounce-recording))))

                             ;; A permissions message sent while the socket
                             ;; was down is lost: read them again
                             (->> stream
                                  (rx/filter (ptk/type? ::dws/opened))
                                  (rx/map #(refresh-team-permissions team-id)))

                             ;; Emit presence event for current user;
                             ;; this is because websocket server don't
                             ;; emits this for the same user.
                             (rx/of (handle-presence {:type :connect
                                                      :session-id (:session-id state)
                                                      :profile-id (:profile-id state)}))

                             ;; Emit to all other connected users the current pointer
                             ;; position changes.
                             (->> stream
                                  (rx/filter mse/pointer-event?)
                                  (rx/filter #(= :viewport (mse/get-pointer-source %)))
                                  (rx/pipe (rxs/throttle 50))
                                  (rx/map #(handle-pointer-send file-id (:pt %)))))

                            (rx/take-until stopper))]

        (rx/concat
         stream
         ;; The server keeps one file subscription per connection: an
         ;; unsubscribe sent after the new subscribe would end it
         (rx/defer #(if (resubscribed? file-id @stopped-by)
                      (rx/empty)
                      (rx/of (dws/send endmsg)))))))))

(defn- switch-team-edition
  "Applies `change-event`, a change of the session permissions in
  `team-id`. When the open file belongs to that team, the workspace
  switches to view and comment, or back to edition when `can-edit`."
  [state team-id change-event can-edit]
  ;; A change to another team must not touch the open file: only
  ;; the team that owns it changes what can be done here
  (if (not= team-id (:current-team-id state))
    (rx/of change-event)
    (rx/concat
     (rx/of :interrupt
            (dwe/clear-edition-mode)
            (dwc/set-workspace-read-only false))
     (->> (rx/of change-event
                 ::dwt/update-editor-state)
          ;; Delay so anything that launched :interrupt can finish
          (rx/delay 100))
     (if can-edit
       (rx/of (dwly/set-options-mode :design))
       (rx/of (modal/hide)
              (dwly/set-options-mode :inspect)
              (dpl/close-current-plugin {:close-only-edition-plugins? true}))))))

(defn- handle-change-team-role
  [{:keys [team-id role] :as msg}]
  (ptk/reify ::handle-change-team-role
    ptk/WatchEvent
    (watch [_ state _]
      (switch-team-edition state team-id (dc/change-team-role msg) (not= :viewer role)))))

(defn- handle-change-team-permissions
  [{:keys [team-id permissions] :as msg}]
  (ptk/reify ::handle-change-team-permissions
    ptk/WatchEvent
    (watch [_ state _]
      (switch-team-edition state team-id
                           (dc/change-team-permissions msg)
                           (true? (:can-edit permissions))))))

(def ^:private permission-flags
  [:is-owner :is-admin :can-edit])

(defn apply-fetched-team-permissions
  "Applies `permissions`, the current ones of `team-id` read from the
  backend, when they differ from the session's. The open file switches
  between view and edition as if the change had been pushed."
  [team-id permissions]
  (ptk/reify ::apply-fetched-team-permissions
    ptk/WatchEvent
    (watch [_ state _]
      (let [permissions (select-keys permissions permission-flags)
            current     (select-keys (if (= team-id (:current-team-id state))
                                       (:permissions state)
                                       (dm/get-in state [:teams team-id :permissions]))
                                     permission-flags)
            change      (dc/change-team-permissions {:team-id team-id
                                                     :permissions permissions})]
        (cond
          (= permissions current)
          (rx/empty)

          (not= (true? (:can-edit permissions)) (true? (:can-edit current)))
          (switch-team-edition state team-id change (true? (:can-edit permissions)))

          :else
          (rx/of change))))))

(defn refresh-team-permissions
  "Reads the session's permissions in `team-id` again, after a reconnect
  that may have lost a permissions message, and applies them."
  [team-id]
  (ptk/reify ::refresh-team-permissions
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-team {:id team-id})
           (rx/map #(apply-fetched-team-permissions team-id (:permissions %)))
           ;; The membership messages handle a team the session lost
           (rx/catch (fn [cause]
                       (log/warn :hint "unable to refresh the team permissions"
                                 :team-id (str team-id)
                                 :cause cause)
                       (rx/empty)))))))

(defn process-message
  ;; public only so the routing itself is testable: a regression here (a branch
  ;; pointed back at the wrong handler) is invisible to a test that calls the
  ;; handlers directly
  [{:keys [type] :as msg}]
  (case type
    :join-file               (handle-join-file msg)
    :leave-file              (handle-presence msg)
    :presence                (handle-presence msg)
    :disconnect              (handle-presence msg)
    :pointer-update          (handle-pointer-update msg)
    :recording-update        (handle-recording-update msg)
    :file-change             (handle-file-change msg)
    :file-deleted            (handle-file-deleted msg)
    :file-restored           (handle-file-restored msg)
    :library-change          (handle-library-change msg)
    :notification            (dc/handle-notification msg)
    :team-role-change        (handle-change-team-role msg)
    :team-permissions-change (handle-change-team-permissions msg)
    :team-membership-change  (dc/team-membership-change msg)
    :team-organization-change         (dc/handle-change-team-organization msg)
    :organization-change-sso (dc/handle-organization-change-sso msg)
    nil))

(defn- handle-pointer-send
  [file-id point]
  (ptk/reify ::handle-pointer-send
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (:current-page-id state)
            local   (:workspace-local state)

            message {:type :pointer-update
                     :file-id file-id
                     :page-id page-id
                     :zoom (:zoom local)
                     :zoom-inverse (:zoom-inverse local)
                     :vbox (:vbox local)
                     :vport (:vport local)
                     :position point}]
        (rx/of (dws/send message))))))

;; --- Design session recording presence
;;
;; Recording state is its OWN set of session ids, not a key on the presence
;; entry. Riding presence looked tidier — cleanup came for free — but it made
;; disclosure depend on message ordering: an update had to be dropped when its
;; session was not yet known, or it would conjure a presence entry with no
;; profile behind it and break the avatar list. That drop is unacceptable here.
;; A `:recording-update` that loses a race against its own `:join-file` would
;; be discarded, and on a two-person file nothing would ever re-send it, so
;; someone would be recorded for the rest of their session with no indication.
;;
;; A separate set has no such constraint: it can hold an id we have not met
;; yet, and it is cleaned up alongside presence on disconnect / leave-file.

(defn handle-recording-update
  "A collaborator started or stopped recording this file.

  Deliberately unconditional — see the note above. Order of arrival relative to
  the sender's `:join-file` does not matter."
  [{:keys [session-id recording?] :as _msg}]
  (ptk/reify ::handle-recording-update
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-recording
              (fn [ids]
                (let [ids (or ids #{})]
                  (if recording?
                    (conj ids session-id)
                    (disj ids session-id))))))))

(defn broadcast-recording
  "Tell everyone on the file that this session started or stopped recording."
  [file-id recording?]
  (ptk/reify ::broadcast-recording
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dws/send {:type :recording-update
                        :file-id file-id
                        :recording? (boolean recording?)})))))

(defn- local-recording?
  "Whether THIS session has a recording running on `file-id`.

  Reads the state path directly instead of going through `session-recorder`,
  which already depends on this namespace for `broadcast-recording` — requiring
  it back would be a cycle."
  [state file-id]
  (boolean (get-in state [:session-recorder file-id :active?])))

(defn reannounce-recording
  "Say again that we are recording, for the benefit of someone who was not
  listening the first time.

  `:recording-update` is fire-and-forget pub/sub: the server keeps no record of
  which files are being recorded, so the single announcement at start only ever
  reaches the sessions connected at that instant. Two gaps follow, and both
  leave a person unwarned while their activity is captured — the exact failure
  the indicator exists to prevent:

  - someone who OPENS the file mid-recording is never told, ever;
  - a dropped websocket makes every peer `dissoc` our presence entry (and with
    it the recording flag), and nothing puts it back on reconnect.

  So we re-announce whenever a new session joins and whenever our own socket
  comes back. Announcing more than necessary is harmless — the receiver just
  re-asserts a boolean it already held."
  []
  (ptk/reify ::reannounce-recording
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (when (local-recording? state file-id)
          (rx/of (broadcast-recording file-id true)))))))

(defn handle-join-file
  "A session joined the file: track its presence, and if we are recording, tell
  it so — it missed the original announcement."
  [msg]
  (ptk/reify ::handle-join-file
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (handle-presence msg)
             (reannounce-recording)))))

;; --- Finalize Websocket

(defn finalize
  [_]
  (ptk/reify ::finalize))

;; --- Handle: Presence

(def ^:private presence-palette
  #{"#f49ef7" ; pink
    "#75cafc" ; blue
    "#fdcf79" ; gold
    "#a9bdfa" ; indigo
    "#faa6b7" ; red
    "#cbaaff" ; purple
    "#f9b489" ; orange
    "#dee563" ; yellow -> default presence color
    "#b1e96f" ; lemon
    })

(defn handle-presence
  [{:keys [type session-id profile-id version] :as message}]
  (letfn [(get-next-color [presence]
            (let [xfm   (comp (map second)
                              (map :color)
                              (remove nil?))
                  used  (into #{} xfm presence)
                  avail (set/difference presence-palette used)]
              ;; If all colores are used we select the default one
              (or (first avail) "#dee563")))

          (update-color [color presence]
            (if (some? color)
              color
              (get-next-color presence)))

          (update-session [session presence]
            (-> session
                (assoc :id session-id)
                (assoc :profile-id profile-id)
                (assoc :updated-at (ct/now))
                (assoc :version version)
                (update :color update-color presence)
                (assoc :text-color "#000000")))

          (update-presence [presence]
            (-> presence
                (update session-id update-session presence)
                (d/without-nils)))]

    (ptk/reify ::handle-presence
      ptk/UpdateEvent
      (update [_ state]
        (if (or (= :disconnect type) (= :leave-file type))
          (-> state
              (update :workspace-presence dissoc session-id)
              ;; recording state is tracked separately (see
              ;; `handle-recording-update`) but shares this cleanup: a session
              ;; that leaves is no longer recording anything here
              (update :workspace-recording disj session-id))
          (update state :workspace-presence update-presence))))))


(defn handle-pointer-update
  [{:keys [page-id session-id position zoom zoom-inverse vbox vport] :as msg}]
  (ptk/reify ::handle-pointer-update
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-presence session-id]
                 (fn [session]
                   (assoc session
                          :zoom zoom
                          :zoom-inverse zoom-inverse
                          :vbox vbox
                          :vport vport
                          :point position
                          :updated-at (ct/now)
                          :page-id page-id))))))

(def ^:private
  schema:handle-file-change
  [:map {:title "handle-file-change"}
   [:type :keyword]
   [:profile-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn :int]
   [:vern :int]
   [:changes cpc/schema:changes]
   [:repaired {:optional true} :boolean]])

(def ^:private check-file-change-params!
  (sm/check-fn schema:handle-file-change))

(defn handle-file-change
  ;; `profile-id`/`session-id` name the collaborator whose edit this is. The
  ;; schema above has always required them; they used to be dropped here, which
  ;; left every remote change anonymous by the time it reached the commit
  ;; stream. Note the backend never sends us our own session's changes
  ;; (`:subscribe-file` filters them, backend/src/app/http/websocket.clj:153-155),
  ;; so this is always somebody else — though possibly the same person in
  ;; another tab, since session-id is per tab.
  [{:keys [file-id changes revn vern profile-id session-id] :as msg}]

  (dm/assert!
   "expected valid parameters"
   (check-file-change-params! msg))

  (ptk/reify ::handle-file-change
    IDeref
    (-deref [_] {:changes changes})

    ptk/WatchEvent
    (watch [_ _ _]
      ;; The commit event is responsible to apply the data localy
      ;; and update the persistence internal state with the updated
      ;; file-revn

      (rx/concat
       (rx/of (dch/commit {:file-id file-id
                           :file-revn revn
                           :file-vern vern
                           :save-undo? false
                           :source :remote
                           :profile-id profile-id
                           :session-id session-id
                           :redo-changes (vec changes)
                           :undo-changes []}))
       (if (:repaired msg)
         (rx/of (dps/notify-repaired))
         (rx/empty))))))

(defn handle-file-deleted
  [{:keys [file-id] :as msg}]
  (ptk/reify ::handle-file-deleted
    ptk/WatchEvent
    (watch [_ state _]
      (let [curr-file-id (:current-file-id state)
            team-id      (:current-team-id state)]
        ;; If the deleted file is the currently open one
        (when (= file-id curr-file-id)
          (rx/of
           (rt/nav :dashboard-recent {:team-id team-id})))))))

(def ^:private
  schema:handle-file-restored
  [:map {:title "handle-file-restored"}
   [:type :keyword]
   [:file-id ::sm/uuid]
   [:vern :int]
   [:profile-id {:optional true} ::sm/uuid]
   [:label {:optional true} :string]
   [:created-at {:optional true} ::ct/inst]])

(def ^:private check-file-restored-params
  (sm/check-fn schema:handle-file-restored))

(defn- restorer-fullname
  "Name of the user who restored the file, when known: by `profile-id`, or
  else by the presence of the session that restored it."
  [state profile-id session-id]
  (when-let [profile-id (or profile-id
                            (dm/get-in state [:workspace-presence session-id :profile-id]))]
    (dm/get-in state [:profiles profile-id :fullname])))

(defn handle-file-restored
  "Reloads the file a peer restored to an earlier version and tells the
  user who restored which version, and whether their edits not saved yet
  were dropped with the replaced version."
  [{:keys [file-id vern session-id profile-id label created-at] :as msg}]

  (assert (check-file-restored-params msg)
          "expected valid parameters")

  (ptk/reify ::handle-file-restored
    ptk/WatchEvent
    (watch [_ state _]
      (let [curr-file-id    (:current-file-id state)
            file            (dsh/lookup-file state curr-file-id)
            curr-vern       (:vern file)]

        (if (and (= file-id curr-file-id)
                 (not= vern curr-vern))
          (rx/of (ptk/event ::dw/reload-current-file)
                 (modal/show :file-restored
                             {:fullname   (restorer-fullname state profile-id session-id)
                              :label      label
                              :date       created-at
                              ;; Made on the replaced version, so the reload drops them
                              :unsaved    (boolean (seq (dps/pending-file-changes state file)))}))
          (rx/empty))))))

(def ^:private schema:handle-library-change
  [:map {:title "handle-library-change"}
   [:type :keyword]
   [:profile-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn :int]
   [:modified-at ::ct/inst]
   [:changes cpc/schema:changes]])

(def ^:private check-library-change-params
  (sm/check-fn schema:handle-library-change))

(defn handle-library-change
  [{:keys [file-id modified-at changes revn] :as msg}]
  (assert (check-library-change-params msg)
          "expected valid arguments")

  (ptk/reify ::handle-library-change
    ptk/WatchEvent
    (watch [_ state _]
      (when (contains? (:files state) file-id)
        (rx/of (dwl/ext-library-changed file-id modified-at revn changes)
               (dwl/notify-sync-file))))))
