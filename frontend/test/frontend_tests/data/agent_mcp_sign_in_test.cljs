;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.data.agent-mcp-sign-in-test
  "Connecting an MCP server by signing in with the service: the browser is
  sent to the address the backend answers, and on its way back the settings
  say what became of the sign-in."
  (:require
   [app.main.data.ai-providers :as dai]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.ui.settings.integrations :as integrations]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- watched
  "Every event `event` emits, once its stream completes."
  [event]
  (js/Promise.
   (fn [resolve reject]
     (let [out (atom [])]
       (->> (ptk/watch event {} (rx/subject))
            (rx/subs! #(swap! out conj %) reject #(resolve @out)))))))

(t/deftest ^:async signing-in-sends-the-browser-to-the-services-sign-in-page
  (let [calls (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj [command params])
                   (rx/of {:authorize-uri "https://auth.example.com/authorize?state=abc"})))}
       (let [events (await (watched (dai/start-agent-mcp-oauth {:name "board" :url "https://mcp.example.com/mcp"})))]
         (t/is (= [[:start-agent-mcp-oauth {:name "board" :url "https://mcp.example.com/mcp"}]] @calls))
         (t/is (= [::rt/nav-raw] (mapv ptk/type events)))
         (t/is (= "https://auth.example.com/authorize?state=abc" (:href @(first events)))))))))

(t/deftest ^:async a-sign-in-that-cannot-start-goes-to-the-error-handler
  (let [errors (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [_ _]
                   (rx/throw (ex-info "no" {:code :mcp-oauth-no-registration}))))}
       (let [params (with-meta {:name "board" :url "https://mcp.example.com/mcp"}
                      {:on-error (fn [cause] (swap! errors conj (:code (ex-data cause))) (rx/empty))})
             events (await (watched (dai/start-agent-mcp-oauth params)))]
         (t/is (= [] events))
         (t/is (= [:mcp-oauth-no-registration] @errors)))))))

(defn- notification
  [query]
  (some-> (integrations/sign-in-result-notification query)
          (ptk/update {})
          :notification
          (select-keys [:level :content])))

(t/deftest a-server-that-connected-is-named-in-a-success-notification
  (let [shown (notification {:mcp-oauth "connected" :mcp-server "board"})]
    (t/is (= :success (:level shown)))
    (t/is (= (tr "integrations.agent-mcp.notification.connected" "board") (:content shown)))))

(t/deftest a-refused-sign-in-says-it-was-refused
  (t/is (= {:level :error :content (tr "integrations.agent-mcp.error.sign-in-refused")}
           (notification {:mcp-oauth "failed" :mcp-error "mcp-oauth-denied"}))))

(t/deftest a-failed-sign-in-says-it-failed
  (t/is (= {:level :error :content (tr "integrations.agent-mcp.error.sign-in-failed")}
           (notification {:mcp-oauth "failed" :mcp-error "mcp-oauth-exchange-failed"}))))

(t/deftest a-visit-without-a-sign-in-shows-nothing
  (t/is (nil? (notification {}))))
