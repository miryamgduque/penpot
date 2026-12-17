;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.agent.mcp-oauth
  "The OAuth client side of connecting an external MCP server to the design
  agent: Penpot signs the user in with the service and keeps the tokens.

  It follows the MCP authorization spec: the server names its authorization
  server in its protected-resource metadata (RFC 9728), whose own metadata
  (RFC 8414) gives the endpoints. Penpot identifies itself by a client id an
  instance admin configured for that authorization server, else by its client
  metadata document (CIMD), else by dynamic registration (RFC 7591). The code
  flow always uses PKCE (S256) and names the server as the resource
  (RFC 8707).

  Every address in the flow comes from a server the user chose, so each one
  the backend fetches is held to the rule the server address is: https, and
  a public host (`app.http.client/req` applies the SSRF check). Redirects are
  not followed."
  (:require
   [app.common.exceptions :as ex]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.config :as cf]
   [app.http.client :as http]
   [app.mcp.oauth-state :as state]
   [cuerdas.core :as str])
  (:import
   java.net.URI
   java.net.URLEncoder
   java.nio.charset.StandardCharsets
   java.util.Base64))

(def ^:private request-timeout 15000)

(defn callback-uri
  "Where the authorization server sends the browser back."
  []
  (str (cf/get-public-uri "api/agent/mcp-oauth/callback")))

(defn client-metadata-uri
  "The address of Penpot's client metadata document, which is its client id
  for authorization servers that take one (CIMD)."
  []
  (str (cf/get-public-uri "api/agent/mcp-oauth/client-metadata.json")))

(defn client-metadata
  "Penpot's client metadata document."
  []
  {:client_id (client-metadata-uri)
   :client_name "Penpot"
   :client_uri (str (cf/get-public-uri))
   :redirect_uris [(callback-uri)]
   :grant_types ["authorization_code" "refresh_token"]
   :response_types ["code"]
   :token_endpoint_auth_method "none"})

;; --- Addresses

(defn secure-scheme?
  "Whether an address may be used in the flow by its scheme: https only."
  [^URI uri]
  (= "https" (some-> (.getScheme uri) str/lower)))

(defn- fail
  [code hint]
  (ex/raise :type :validation :code code :hint hint))

(defn- parse-uri
  ^URI [value what]
  (let [uri (try (URI. (str value)) (catch Throwable _ nil))]
    (when-not (and (some? uri) (.isAbsolute uri) (some? (.getHost uri)) (secure-scheme? uri))
      (fail :mcp-oauth-discovery-failed (str "the " what " address is not an https address")))
    uri))

(defn- origin
  [^URI uri]
  (str (.getScheme uri) "://" (.getRawAuthority uri)))

(defn- trimmed-path
  "The path of an address without its trailing slash; empty for the root."
  [^URI uri]
  (str/rtrim (or (.getRawPath uri) "") "/"))

;; --- HTTP

(defn- form-encode
  [params]
  (str/join "&" (for [[k v] params :when (some? v)]
                  (str (URLEncoder/encode (name k) StandardCharsets/UTF_8) "="
                       (URLEncoder/encode (str v) StandardCharsets/UTF_8)))))

(defn- send-request
  "Sends one request of the flow; nil when the address is refused or the
  server cannot be reached, so discovery can try the next candidate."
  [cfg request]
  (try
    (http/req cfg (assoc request :timeout request-timeout))
    (catch Throwable cause
      (l/dbg :hint "mcp oauth request failed" :uri (str (:uri request)) :cause cause)
      nil)))

(defn- decode-json
  [body]
  (try
    (let [data (json/decode body :key-fn keyword)]
      (when (map? data) data))
    (catch Throwable _ nil)))

(defn- get-json
  "The JSON object at an https address, or nil."
  [cfg uri]
  (when-let [response (send-request cfg {:method :get
                                         :uri (str uri)
                                         :headers {"accept" "application/json"}})]
    (when (= 200 (:status response))
      (decode-json (:body response)))))

;; --- Discovery

(defn- challenge-param
  "A parameter of a `WWW-Authenticate: Bearer …` challenge, or nil."
  [header param]
  (when (string? header)
    (some-> (re-find (re-pattern (str "(?i)\\b" param "=\"([^\"]*)\"")) header)
            second)))

(defn- probe-server
  "Asks the server, without credentials, to start a session: a server that
  needs OAuth answers 401 and may name its resource metadata and scope."
  [cfg ^URI server]
  (let [response (send-request cfg {:method :post
                                    :uri (str server)
                                    :headers {"content-type" "application/json"
                                              "accept" "application/json, text/event-stream"}
                                    :body (json/encode {:jsonrpc "2.0"
                                                        :id 1
                                                        :method "initialize"
                                                        :params {:protocolVersion "2025-06-18"
                                                                 :capabilities {}
                                                                 :clientInfo {:name "penpot" :version "1.0.0"}}})})
        header   (get-in response [:headers "www-authenticate"])
        header   (if (sequential? header) (str/join ", " header) header)]
    {:resource-metadata (challenge-param header "resource_metadata")
     :scope (challenge-param header "scope")}))

(defn- resource-metadata-candidates
  [^URI server]
  (let [path (trimmed-path server)]
    (cond-> []
      (not= "" path) (conj (str (origin server) "/.well-known/oauth-protected-resource" path))
      :always (conj (str (origin server) "/.well-known/oauth-protected-resource")))))

(defn- authorization-metadata-candidates
  [^URI issuer]
  (let [base (origin issuer)
        path (trimmed-path issuer)]
    (if (= "" path)
      [(str base "/.well-known/oauth-authorization-server")
       (str base "/.well-known/openid-configuration")]
      [(str base "/.well-known/oauth-authorization-server" path)
       (str base "/.well-known/openid-configuration" path)
       (str base path "/.well-known/openid-configuration")])))

(defn- first-json
  [cfg candidates]
  (some (fn [candidate] (get-json cfg (parse-uri candidate "metadata"))) candidates))

(defn discover
  "What it takes to sign in to the MCP server at `server-url`: its resource,
  the authorization server's endpoints and the scope to ask for. Raises
  `:mcp-oauth-discovery-failed` when the server does not describe an
  authorization server Penpot can use."
  [cfg server-url]
  (let [server    (parse-uri server-url "server")
        probe     (probe-server cfg server)
        resource  (or (some->> (:resource-metadata probe) (#(parse-uri % "metadata")) (get-json cfg))
                      (first-json cfg (resource-metadata-candidates server)))
        ;; servers from before RFC 9728 act as their own authorization server
        issuer    (or (first (:authorization_servers resource)) (origin server))
        issuer    (parse-uri issuer "authorization server")
        metadata  (first-json cfg (authorization-metadata-candidates issuer))]
    (when-not (map? metadata)
      (fail :mcp-oauth-discovery-failed "the server does not say how to sign in to it"))
    (when-not (and (string? (:authorization_endpoint metadata))
                   (string? (:token_endpoint metadata)))
      (fail :mcp-oauth-discovery-failed "the authorization server has no authorization or token endpoint"))
    (when-not (some #{"S256"} (:code_challenge_methods_supported metadata))
      (fail :mcp-oauth-discovery-failed "the authorization server does not support PKCE"))
    ;; RFC 8414 §3.3: the metadata must name the issuer it was fetched for.
    ;; Without this check a server could claim the issuer of a client an
    ;; admin configured and receive that client's secret.
    (when-not (= (str/rtrim (str (:issuer metadata)) "/") (str/rtrim (str issuer) "/"))
      (fail :mcp-oauth-discovery-failed "the authorization server metadata names another issuer"))
    (let [scope (or (:scope probe)
                    (some->> (:scopes_supported resource) (filter string?) seq (str/join " ")))]
      {:issuer (str/rtrim (str issuer) "/")
       ;; the metadata names the resource; one on another origin is not this
       ;; server's, and tokens for it would not be accepted here
       :resource (let [named (some-> (:resource resource) str)]
                   (if (and (some? named)
                            (= (origin server) (some-> (try (URI. named) (catch Throwable _ nil)) origin)))
                     named
                     (str server)))
       :scope scope
       :authorization-endpoint (str (parse-uri (:authorization_endpoint metadata) "authorization"))
       :token-endpoint (str (parse-uri (:token_endpoint metadata) "token"))
       :registration-endpoint (some-> (:registration_endpoint metadata) (parse-uri "registration") str)
       :revocation-endpoint (some-> (:revocation_endpoint metadata) (parse-uri "revocation") str)
       :cimd-supported (true? (:client_id_metadata_document_supported metadata))
       :iss-supported (true? (:authorization_response_iss_parameter_supported metadata))
       :auth-methods (or (seq (:token_endpoint_auth_methods_supported metadata))
                         ["client_secret_basic"])})))

;; --- Client registration

(defn- configured-clients
  "The clients an instance admin registered with authorization servers, by
  issuer: `PENPOT_AGENT_MCP_OAUTH_CLIENTS` as a JSON object
  `{\"<issuer>\": {\"client_id\": …, \"client_secret\": …}}`."
  []
  (or (some-> (cf/get :agent-mcp-oauth-clients) decode-json) {}))

(defn- configured-client
  "The admin's client for the issuer of `discovery`, used only when the
  endpoints that would receive its secret are on the issuer's own origin."
  [{:keys [issuer token-endpoint revocation-endpoint]}]
  (let [clients (configured-clients)
        client  (or (get clients (keyword issuer))
                    (get clients (keyword (str issuer "/"))))
        home    (origin (URI. issuer))
        own?    (fn [endpoint] (or (nil? endpoint) (= home (origin (URI. endpoint)))))]
    (when (and (string? (:client_id client))
               (own? token-endpoint)
               (own? revocation-endpoint))
      {:client-id (:client_id client)
       :client-secret (:client_secret client)
       :auth-method (if (string? (:client_secret client)) "client_secret_basic" "none")
       :registration "configured"})))

(defn- register-dynamically
  [cfg endpoint]
  (let [response (send-request cfg {:method :post
                                    :uri endpoint
                                    :headers {"content-type" "application/json"
                                              "accept" "application/json"}
                                    :body (json/encode (dissoc (client-metadata) :client_id))})
        answer   (when (contains? #{200 201} (:status response))
                   (decode-json (:body response)))]
    (when-not (string? (:client_id answer))
      (fail :mcp-oauth-registration-failed "the authorization server did not register Penpot"))
    {:client-id (:client_id answer)
     :client-secret (:client_secret answer)
     :auth-method (or (:token_endpoint_auth_method answer)
                      (if (string? (:client_secret answer)) "client_secret_basic" "none"))
     :registration "dynamic"}))

(defn register-client
  "The client Penpot is to the authorization server of `discovery`: one an
  admin configured for it, else its client metadata document when the server
  takes one and this instance has a public https address, else one the server
  registers now. Raises `:mcp-oauth-no-registration` when none is possible."
  [cfg discovery]
  (or (configured-client discovery)
      (when (and (:cimd-supported discovery)
                 (secure-scheme? (URI. (client-metadata-uri))))
        {:client-id (client-metadata-uri)
         :auth-method "none"
         :registration "metadata-document"})
      (when-let [endpoint (:registration-endpoint discovery)]
        (register-dynamically cfg endpoint))
      (fail :mcp-oauth-no-registration
            "the authorization server takes no client Penpot can be; an admin can configure one")))

;; --- Authorization request

(defn pkce-pair
  "A new PKCE verifier and its S256 challenge."
  []
  (let [verifier (state/random-secret)]
    {:verifier verifier
     :challenge (state/digest verifier)}))

(defn authorization-uri
  "The address the browser opens to sign in."
  [{:keys [authorization-endpoint resource scope client-id]} {:keys [challenge]} handle]
  (str authorization-endpoint
       (if (str/includes? authorization-endpoint "?") "&" "?")
       (form-encode (cond-> {:response_type "code"
                             :client_id client-id
                             :redirect_uri (callback-uri)
                             :code_challenge challenge
                             :code_challenge_method "S256"
                             :state handle
                             :resource resource}
                      (some? scope) (assoc :scope scope)))))

;; --- Token endpoint

(defn- client-auth
  "The headers and form fields that authenticate the client."
  [{:keys [client-id client-secret auth-method]}]
  (cond
    (and (string? client-secret) (= auth-method "client_secret_post"))
    {:headers {} :params {:client_id client-id :client_secret client-secret}}

    (string? client-secret)
    {:headers {"authorization"
               (str "Basic "
                    (.encodeToString (Base64/getEncoder)
                                     (.getBytes (str (URLEncoder/encode ^String client-id StandardCharsets/UTF_8) ":"
                                                     (URLEncoder/encode ^String client-secret StandardCharsets/UTF_8))
                                                StandardCharsets/UTF_8)))}
     :params {}}

    :else
    {:headers {} :params {:client_id client-id}}))

(defn- token-request
  "Posts a grant to the token endpoint → `{:tokens …}` on success, or
  `{:rejected error}` when the server refuses it (the grant is no good), or
  `{:unreachable true}` when it could not be asked."
  [cfg {:keys [token-endpoint] :as flow} params]
  (let [{:keys [headers] :as auth} (client-auth flow)
        response (send-request cfg {:method :post
                                    :uri token-endpoint
                                    :headers (merge {"content-type" "application/x-www-form-urlencoded"
                                                     "accept" "application/json"}
                                                    headers)
                                    :body (form-encode (merge params (:params auth)))})
        answer   (some-> response :body decode-json)]
    (cond
      (nil? response)
      {:unreachable true}

      (and (= 200 (:status response)) (string? (:access_token answer)))
      {:tokens {:access-token (:access_token answer)
                :refresh-token (:refresh_token answer)
                :expires-in (when (number? (:expires_in answer)) (long (:expires_in answer)))
                :scope (:scope answer)}}

      (<= 400 (:status response) 499)
      {:rejected (or (:error answer) (str "status " (:status response)))}

      :else
      {:unreachable true})))

(defn exchange-code
  "Trades an authorization code for tokens; see `token-request`."
  [cfg flow code verifier]
  (token-request cfg flow {:grant_type "authorization_code"
                           :code code
                           :redirect_uri (callback-uri)
                           :code_verifier verifier
                           :resource (:resource flow)}))

(defn refresh-tokens
  "Asks for new tokens with the refresh token; see `token-request`. The
  server may send a new refresh token; when it does not, the old one stays."
  [cfg flow refresh-token]
  (let [result (token-request cfg flow {:grant_type "refresh_token"
                                        :refresh_token refresh-token
                                        :resource (:resource flow)})]
    (cond-> result
      (and (:tokens result) (nil? (get-in result [:tokens :refresh-token])))
      (assoc-in [:tokens :refresh-token] refresh-token))))

(defn revoke-tokens
  "Tells the authorization server to forget the tokens (RFC 7009), when it
  offers that. Best effort: the server is being disconnected either way."
  [cfg {:keys [revocation-endpoint access-token refresh-token] :as flow}]
  (when (string? revocation-endpoint)
    (let [{:keys [headers params]} (client-auth flow)]
      (doseq [[token hint] [[refresh-token "refresh_token"] [access-token "access_token"]]
              :when (string? token)]
        (send-request cfg {:method :post
                           :uri revocation-endpoint
                           :headers (merge {"content-type" "application/x-www-form-urlencoded"} headers)
                           :body (form-encode (merge {:token token :token_type_hint hint} params))})))))
