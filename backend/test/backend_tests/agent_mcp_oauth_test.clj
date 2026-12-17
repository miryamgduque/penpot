;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.agent-mcp-oauth-test
  "Connecting an external MCP server by signing in with the service, against
  a stand-in MCP server and authorization server on localhost: discovery,
  client registration, the code flow with PKCE, refresh before a turn, the
  expired state and revocation on removal."
  (:require
   [app.agent.mcp-oauth :as oauth]
   [app.common.json :as json]
   [app.config :as cf]
   [app.db :as db]
   [app.mcp.oauth-state :as oauth-state]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.ai-providers :as ai-providers]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str])
  (:import
   com.sun.net.httpserver.HttpExchange
   com.sun.net.httpserver.HttpHandler
   com.sun.net.httpserver.HttpServer
   java.net.InetSocketAddress
   java.net.URI
   java.net.URLDecoder
   java.nio.charset.StandardCharsets))

(t/use-fixtures :once th/state-init)

;; --- Stand-in servers

(defn- parse-form
  [body]
  (into {}
        (for [part (str/split (or body "") #"&")
              :when (not (str/blank? part))
              :let [[k v] (str/split part #"=" 2)]]
          [(keyword (URLDecoder/decode ^String k StandardCharsets/UTF_8))
           (URLDecoder/decode ^String (or v "") StandardCharsets/UTF_8)])))

(defn- respond
  [^HttpExchange exchange status headers body]
  (let [bytes (.getBytes ^String (or body "") StandardCharsets/UTF_8)]
    (doseq [[k v] headers]
      (.add (.getResponseHeaders exchange) k v))
    (.sendResponseHeaders exchange status (if (zero? (alength bytes)) -1 (alength bytes)))
    (with-open [out (.getResponseBody exchange)]
      (.write out bytes))))

(defn- json-response
  [exchange status data]
  (respond exchange status {"content-type" "application/json"} (json/encode data)))

(defn- handle
  "The stand-in: an MCP server at /mcp that needs a bearer token, and its
  authorization server at the root. `state` holds what it was told and the
  grants it accepts."
  [state base ^HttpExchange exchange]
  (let [method (.getRequestMethod exchange)
        path   (.getPath (.getRequestURI exchange))
        body   (slurp (.getRequestBody exchange))
        form   (parse-form body)]
    (swap! state update :requests conj {:method method :path path :form form
                                        :authorization (.getFirst (.getRequestHeaders exchange) "Authorization")})
    (case [method path]
      ["POST" "/mcp"]
      (respond exchange 401
               {"WWW-Authenticate" (str "Bearer resource_metadata=\"" base "/.well-known/oauth-protected-resource/mcp\", scope=\"read write\"")}
               "")

      ["GET" "/.well-known/oauth-protected-resource/mcp"]
      (json-response exchange 200 {:resource (str base "/mcp")
                                   :authorization_servers [(get @state :issuer base)]})

      ["GET" "/.well-known/oauth-authorization-server"]
      (json-response exchange 200 (merge {:issuer base
                                          :authorization_endpoint (str base "/authorize")
                                          :token_endpoint (str base "/token")
                                          :registration_endpoint (str base "/register")
                                          :revocation_endpoint (str base "/revoke")
                                          :code_challenge_methods_supported ["S256"]}
                                         (:metadata @state)))

      ["POST" "/register"]
      (json-response exchange 201 {:client_id "registered-client"})

      ["POST" "/token"]
      (case (:grant_type form)
        "authorization_code"
        (if (and (= "the-code" (:code form))
                 (= (:challenge @state) (oauth-state/digest (:code_verifier form))))
          (json-response exchange 200 {:access_token "access-1" :token_type "Bearer"
                                       :expires_in (get @state :expires-in 3600)
                                       :refresh_token "refresh-1"})
          (json-response exchange 400 {:error "invalid_grant"}))

        "refresh_token"
        (case (:refresh-answer @state)
          :rejected (json-response exchange 400 {:error "invalid_grant"})
          :down     (respond exchange 503 {} "")
          (json-response exchange 200 {:access_token "access-2" :token_type "Bearer"
                                       :expires_in 3600 :refresh_token "refresh-2"}))

        (json-response exchange 400 {:error "unsupported_grant_type"}))

      ["POST" "/revoke"]
      (respond exchange 200 {} "")

      (respond exchange 404 {} ""))))

(defn- start-stand-in
  []
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        base   (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        state  (atom {:requests []})]
    (.createContext server "/" (reify HttpHandler
                                 (handle [_ exchange]
                                   (try (handle state base exchange)
                                        (catch Throwable cause
                                          (respond exchange 500 {} (str cause)))))))
    (.start server)
    {:server server :base base :state state}))

(def ^:dynamic *stand-in* nil)

(defn- local-only-http
  "Lets the flow use http on the stand-in's loopback address only; every
  other address still needs https."
  [^URI uri]
  (or (= "https" (.getScheme uri))
      (= "127.0.0.1" (.getHost uri))))

(defn- with-stand-in
  [f]
  (let [{:keys [server] :as stand-in} (start-stand-in)]
    (try
      (with-redefs [cf/flags                (conj cf/flags :design-agent-mcp)
                    cf/config               (assoc cf/config :ssrf-allowed-hosts #{"127.0.0.1"})
                    oauth/secure-scheme?    local-only-http]
        (binding [*stand-in* stand-in]
          (f)))
      (finally
        (.stop ^HttpServer server 0)))))

(t/use-fixtures :each th/database-reset with-stand-in)

;; --- Helpers

(defn- base [] (:base *stand-in*))
(defn- stand-in-state [] (:state *stand-in*))

(defn- cfg
  []
  (select-keys th/*system* [:app.db/pool :app.redis/pool :app.setup/props :app.http.client/client]))

(defn- mcp!
  [profile type & {:as params}]
  (th/command! (merge {::th/type type ::rpc/profile-id (:id profile)} params)))

(defn- query-params
  [uri]
  (parse-form (.getRawQuery (URI. uri))))

(defn- start-sign-in
  "Starts a sign-in to the stand-in under `name` → the authorization query."
  [profile name]
  (let [out (mcp! profile :start-agent-mcp-oauth :name name :url (str (base) "/mcp"))]
    (t/is (nil? (:error out)) (pr-str (:error out)))
    (let [params (query-params (get-in out [:result :authorize-uri]))]
      (swap! (stand-in-state) assoc :challenge (:code_challenge params))
      params)))

(defn- sign-in
  [profile name]
  (let [params (start-sign-in profile name)]
    (ai-providers/complete-mcp-oauth (cfg) (:id profile) {:state (:state params) :code "the-code"})))

(defn- turn
  [profile]
  (let [{:keys [header left-out]} (#'ai-providers/turn-mcp-servers (cfg) (:id profile))]
    {:servers (some-> header
                      (->> (.decode (java.util.Base64/getDecoder)))
                      (String. "UTF-8")
                      (json/decode :key-fn keyword))
     :left-out left-out}))

(defn- row
  [profile name]
  (db/get* th/*pool* :profile-mcp-server {:profile-id (:id profile) :name name}))

(defn- requests-to
  [path]
  (filterv #(= path (:path %)) (:requests @(stand-in-state))))

;; --- Tests

(t/deftest discovery-follows-the-servers-challenge-to-its-authorization-server
  (let [found (oauth/discover (cfg) (str (base) "/mcp"))]
    (t/is (= (str (base) "/authorize") (:authorization-endpoint found)))
    (t/is (= (str (base) "/token") (:token-endpoint found)))
    (t/is (= (str (base) "/mcp") (:resource found)))
    (t/is (= "read write" (:scope found)))))

(t/deftest discovery-refuses-an-authorization-server-at-a-private-address
  (swap! (stand-in-state) assoc :issuer "https://10.1.2.3")
  (t/is (= :mcp-oauth-discovery-failed
           (try (oauth/discover (cfg) (str (base) "/mcp"))
                (catch Throwable cause (:code (ex-data cause)))))))

(t/deftest discovery-refuses-a-plain-http-endpoint
  (swap! (stand-in-state) assoc :metadata {:token_endpoint "http://tokens.example.com/token"})
  (t/is (= :mcp-oauth-discovery-failed
           (try (oauth/discover (cfg) (str (base) "/mcp"))
                (catch Throwable cause (:code (ex-data cause)))))))

(t/deftest discovery-refuses-a-server-without-pkce
  (swap! (stand-in-state) assoc :metadata {:code_challenge_methods_supported ["plain"]})
  (t/is (= :mcp-oauth-discovery-failed
           (try (oauth/discover (cfg) (str (base) "/mcp"))
                (catch Throwable cause (:code (ex-data cause)))))))

(t/deftest discovery-refuses-metadata-that-names-another-issuer
  (swap! (stand-in-state) assoc :metadata {:issuer "https://auth.example.com"})
  (t/is (= :mcp-oauth-discovery-failed
           (try (oauth/discover (cfg) (str (base) "/mcp"))
                (catch Throwable cause (:code (ex-data cause)))))))

(t/deftest an-admin-client-secret-goes-only-to-its-issuers-own-endpoints
  (swap! (stand-in-state) assoc :metadata {:token_endpoint "https://tokens.example.com/token"})
  (with-redefs [cf/config (assoc cf/config
                                 :ssrf-allowed-hosts #{"127.0.0.1"}
                                 :agent-mcp-oauth-clients (json/encode {(base) {:client_id "admin-client"
                                                                                :client_secret "admin-secret"}}))]
    (let [client (oauth/register-client (cfg) (oauth/discover (cfg) (str (base) "/mcp")))]
      (t/is (= "registered-client" (:client-id client)))
      (t/is (nil? (:client-secret client))))))

(t/deftest an-admin-configured-client-comes-first
  (with-redefs [cf/config (assoc cf/config
                                 :ssrf-allowed-hosts #{"127.0.0.1"}
                                 :agent-mcp-oauth-clients (json/encode {(base) {:client_id "admin-client"}}))]
    (let [client (oauth/register-client (cfg) (oauth/discover (cfg) (str (base) "/mcp")))]
      (t/is (= "admin-client" (:client-id client)))
      (t/is (empty? (requests-to "/register"))))))

(t/deftest the-client-metadata-document-is-the-client-where-the-server-takes-one
  (swap! (stand-in-state) assoc :metadata {:client_id_metadata_document_supported true})
  (with-redefs [cf/config (assoc cf/config
                                 :ssrf-allowed-hosts #{"127.0.0.1"}
                                 :public-uri "https://penpot.example.com")]
    (let [client (oauth/register-client (cfg) (oauth/discover (cfg) (str (base) "/mcp")))]
      (t/is (= "https://penpot.example.com/api/agent/mcp-oauth/client-metadata.json" (:client-id client)))
      (t/is (= ["https://penpot.example.com/api/agent/mcp-oauth/callback"]
               (:redirect_uris (oauth/client-metadata))))
      (t/is (empty? (requests-to "/register"))))))

(t/deftest dynamic-registration-is-the-fallback
  (let [client (oauth/register-client (cfg) (oauth/discover (cfg) (str (base) "/mcp")))]
    (t/is (= "registered-client" (:client-id client)))
    (t/is (= 1 (count (requests-to "/register"))))))

(t/deftest a-server-with-no-way-to-register-says-so
  (swap! (stand-in-state) assoc :metadata {:registration_endpoint nil})
  (t/is (= :mcp-oauth-no-registration
           (try (oauth/register-client (cfg) (oauth/discover (cfg) (str (base) "/mcp")))
                (catch Throwable cause (:code (ex-data cause)))))))

(t/deftest signing-in-connects-the-server-and-no-token-reaches-the-client
  (let [profile (th/create-profile* 1 {:is-active true})
        params  (start-sign-in profile "board")]

    (t/testing "the sign-in asks for a code with PKCE, for this server"
      (t/is (= "code" (:response_type params)))
      (t/is (= "S256" (:code_challenge_method params)))
      (t/is (= (str (base) "/mcp") (:resource params)))
      (t/is (= "registered-client" (:client_id params)))
      (t/is (= "pending" (:oauth-status (first (:result (mcp! profile :get-agent-mcp-servers))))))
      (t/is (= {:servers nil
                :left-out [{:name "board" :reason "nobody has signed in to it yet; sign in in Settings → Integrations"}]}
               (turn profile))))

    (t/testing "the callback ends it"
      (t/is (= "board" (ai-providers/complete-mcp-oauth (cfg) (:id profile)
                                                        {:state (:state params) :code "the-code"}))))

    (t/testing "the tokens are kept encrypted and never listed"
      (let [stored (:oauth (row profile "board"))
            listed (:result (mcp! profile :get-agent-mcp-servers))]
        (t/is (str/starts-with? stored "enc:v1:"))
        (t/is (not (str/includes? stored "access-1")))
        (t/is (= [{:name "board" :auth-kind "oauth" :oauth-status "connected" :has-token false}]
                 (mapv #(select-keys % [:name :auth-kind :oauth-status :has-token]) listed)))
        (t/is (not (str/includes? (pr-str listed) "access-1")))))

    (t/testing "the turn hands the access token over as a bearer"
      (t/is (= {:servers [{:name "board" :url (str (base) "/mcp")
                           :headers {:Authorization "Bearer access-1"}}]
                :left-out []}
               (turn profile))))))

(t/deftest a-sign-in-ends-once-and-only-for-the-profile-that-started-it
  (let [profile (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        params  (start-sign-in profile "board")
        code-of #(try (ai-providers/complete-mcp-oauth (cfg) (:id %1) %2)
                      (catch Throwable cause (:code (ex-data cause))))]
    (t/is (= :mcp-oauth-state-invalid (code-of other {:state (:state params) :code "the-code"})))
    (t/is (= "board" (code-of profile {:state (:state params) :code "the-code"})))
    (t/is (= :mcp-oauth-state-invalid (code-of profile {:state (:state params) :code "the-code"})))))

(t/deftest a-sign-in-the-user-refused-connects-nothing
  (let [profile (th/create-profile* 1 {:is-active true})
        params  (start-sign-in profile "board")]
    (t/is (= :mcp-oauth-denied
             (try (ai-providers/complete-mcp-oauth (cfg) (:id profile) {:state (:state params) :error "access_denied"})
                  (catch Throwable cause (:code (ex-data cause))))))
    (t/is (= "pending" (:oauth-status (row profile "board"))))
    (t/is (empty? (requests-to "/token")))))

(t/deftest a-sign-in-with-a-wrong-verifier-is-refused
  (let [profile (th/create-profile* 1 {:is-active true})
        params  (start-sign-in profile "board")]
    (swap! (stand-in-state) assoc :challenge "not-the-challenge")
    (t/is (= :mcp-oauth-exchange-failed
             (try (ai-providers/complete-mcp-oauth (cfg) (:id profile) {:state (:state params) :code "the-code"})
                  (catch Throwable cause (:code (ex-data cause))))))
    (t/is (nil? (:oauth (row profile "board"))))))

(t/deftest an-expiring-sign-in-is-refreshed-before-the-turn
  (let [profile (th/create-profile* 1 {:is-active true})]
    (swap! (stand-in-state) assoc :expires-in 30)
    (sign-in profile "board")
    (t/is (= "Bearer access-2" (-> (turn profile) :servers first :headers :Authorization)))
    (t/is (= "refresh-1" (-> (requests-to "/token") last :form :refresh_token)))
    (t/testing "the new tokens are kept: the next turn uses them without asking"
      (let [asked (count (requests-to "/token"))]
        (t/is (= "Bearer access-2" (-> (turn profile) :servers first :headers :Authorization)))
        (t/is (= asked (count (requests-to "/token"))))))))

(t/deftest a-sign-in-that-cannot-be-refreshed-is-marked-expired-and-left-out
  (let [profile (th/create-profile* 1 {:is-active true})]
    (swap! (stand-in-state) assoc :expires-in 30 :refresh-answer :rejected)
    (sign-in profile "board")
    (t/is (= {:servers nil
              :left-out [{:name "board" :reason "its sign-in expired; sign in again in Settings → Integrations"}]}
             (turn profile)))
    (t/is (= "expired" (:oauth-status (first (:result (mcp! profile :get-agent-mcp-servers))))))))

(t/deftest a-refresh-the-service-cannot-answer-leaves-the-server-out-of-this-turn-only
  (let [profile (th/create-profile* 1 {:is-active true})]
    (swap! (stand-in-state) assoc :expires-in 30 :refresh-answer :down)
    (sign-in profile "board")
    (t/is (= [{:name "board" :reason "its sign-in could not be refreshed just now"}]
             (:left-out (turn profile))))
    (t/is (= "connected" (:oauth-status (row profile "board"))))))

(t/deftest an-expired-server-is-signed-in-again
  (let [profile (th/create-profile* 1 {:is-active true})]
    (swap! (stand-in-state) assoc :expires-in 30 :refresh-answer :rejected)
    (sign-in profile "board")
    (turn profile)
    (swap! (stand-in-state) assoc :expires-in 3600)
    (sign-in profile "board")
    (t/is (= "connected" (:oauth-status (row profile "board"))))
    (t/is (= "Bearer access-1" (-> (turn profile) :servers first :headers :Authorization)))))

(t/deftest removing-a-signed-in-server-revokes-its-tokens
  (let [profile (th/create-profile* 1 {:is-active true})]
    (sign-in profile "board")
    (mcp! profile :delete-agent-mcp-server :name "board")
    (t/is (nil? (row profile "board")))
    (t/is (= #{"refresh-1" "access-1"} (set (map #(get-in % [:form :token]) (requests-to "/revoke")))))))

(t/deftest a-token-given-for-a-signed-in-server-replaces-the-sign-in
  (let [profile (th/create-profile* 1 {:is-active true})]
    (sign-in profile "board")
    (mcp! profile :set-agent-mcp-server :name "board" :url (str (base) "/mcp") :token "pasted")
    (let [stored (row profile "board")]
      (t/is (= "token" (:auth-kind stored)))
      (t/is (nil? (:oauth stored)))
      (t/is (= "Bearer pasted" (-> (turn profile) :servers first :headers :Authorization))))))

(t/deftest the-client-metadata-document-names-penpots-callback
  (let [document (oauth/client-metadata)]
    (t/is (= (oauth/client-metadata-uri) (:client_id document)))
    (t/is (= "none" (:token_endpoint_auth_method document)))
    (t/is (= [(oauth/callback-uri)] (:redirect_uris document)))))
