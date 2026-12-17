;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.http.agent-mcp-oauth
  "The two addresses of signing in to an external MCP server for the design
  agent: the callback the authorization server sends the browser back to,
  and Penpot's client metadata document (its client id where the server
  takes one).

  The callback is a top-level navigation, so it carries the Penpot session
  cookie; the sign-in it ends must have been started by that session's
  profile. It always answers by sending the browser back to the settings,
  saying whether the server connected."
  (:require
   [app.agent.mcp-oauth :as oauth]
   [app.common.logging :as l]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.http.middleware :as mw]
   [app.http.session :as session]
   [app.rpc.commands.ai-providers :as ai-providers]
   [app.util.json :as json]
   [clojure.string :as str]
   [integrant.core :as ig]
   [yetti.request :as yreq]
   [yetti.response :as yres])
  (:import
   java.net.URLDecoder
   java.nio.charset.StandardCharsets))

(defn- parse-query
  "The query's parameters by keyword; the first value wins. Malformed
  encodings read as absent."
  [query]
  (reduce (fn [result part]
            (let [[k v] (str/split part #"=" 2)
                  k     (try (URLDecoder/decode ^String k StandardCharsets/UTF_8) (catch Throwable _ nil))
                  v     (try (URLDecoder/decode ^String (or v "") StandardCharsets/UTF_8) (catch Throwable _ nil))]
              (if (or (nil? k) (nil? v) (contains? result (keyword k)))
                result
                (assoc result (keyword k) v))))
          {}
          (remove str/blank? (str/split (or query "") #"&"))))

(defn- settings-redirect
  "Back to Settings → Integrations, with what became of the sign-in."
  [params]
  {::yres/status 303
   ::yres/headers {"location" (-> (u/ensure-path-slash (u/uri (cf/get :public-uri)))
                                  (assoc :query (u/map->query-string
                                                 (into {:screen "settings-integrations"}
                                                       (filter (comp some? val))
                                                       params)))
                                  (str))
                   "cache-control" "no-store"
                   "referrer-policy" "no-referrer"}
   ::yres/body ""})

(defn- callback-with-session
  [cfg profile-id params]
  (try
    (when (nil? profile-id)
      (throw (ex-info "no session" {:code :mcp-oauth-login-required})))
    (let [name (ai-providers/complete-mcp-oauth cfg profile-id (select-keys params [:state :code :error :iss]))]
      (settings-redirect {:mcp-oauth "connected" :mcp-server name}))
    (catch Throwable cause
      (let [{:keys [code name]} (ex-data cause)]
        (if (some? code)
          (l/inf :hint "mcp sign-in failed" :code (clojure.core/name code))
          (l/wrn :hint "mcp sign-in failed unexpectedly" :cause cause))
        (settings-redirect {:mcp-oauth "failed"
                            :mcp-server name
                            :mcp-error (some-> code clojure.core/name)})))))

(defn- same-site-retry
  "A page that opens the callback again from Penpot's own origin. With
  strict session cookies the browser does not send the session on the
  navigation from the authorization server; it does on this one."
  [query]
  (let [target (str (oauth/callback-uri) "?" query "&retry=1")]
    {::yres/status 200
     ::yres/headers {"content-type" "text/html; charset=utf-8"
                     "cache-control" "no-store"
                     "referrer-policy" "no-referrer"}
     ::yres/body (str "<!DOCTYPE html><meta http-equiv=\"refresh\" content=\"0;url="
                      (-> target
                          (str/replace "&" "&amp;")
                          (str/replace "\"" "&quot;")
                          (str/replace "<" "&lt;"))
                      "\">")}))

(defn- callback
  [cfg request]
  (let [params     (parse-query (yreq/query request))
        profile-id (:profile-id (session/get-session request))]
    (if (and (nil? profile-id) (nil? (:retry params)))
      (same-site-retry (yreq/query request))
      (callback-with-session cfg profile-id params))))

(defn- client-metadata
  [_ _]
  {::yres/status 200
   ::yres/headers {"content-type" "application/json"
                   "cache-control" "public, max-age=3600"
                   "access-control-allow-origin" "*"}
   ::yres/body (json/encode-str (oauth/client-metadata))})

(defmethod ig/init-key ::routes
  [_ cfg]
  ["/api/agent/mcp-oauth"
   ["/client-metadata.json" {:handler (partial client-metadata cfg)
                             :middleware [[mw/restrict-methods]]
                             :allowed-methods #{:get}}]
   ["/callback" {:handler (partial callback cfg)
                 :middleware [[mw/auth {:cookie (partial session/decode-token cfg)}]
                              [session/authz cfg]
                              [mw/restrict-methods]]
                 :allowed-methods #{:get}}]])
