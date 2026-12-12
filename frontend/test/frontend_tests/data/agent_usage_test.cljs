;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.data.agent-usage-test
  (:require
   [app.main.data.workspace.agent-usage :as au]
   [cljs.test :as t :include-macros true]))

(def ^:private round
  {:input-tokens 100 :output-tokens 10 :cache-read-tokens 0 :cache-write-tokens 0 :requests 1})

(t/deftest spend-on-each-model-is-kept-apart-however-it-is-added
  (let [main  (au/attributed round "anthropic" "claude-sonnet-5-5")
        scout (au/attributed round "anthropic" "claude-haiku-5-5")
        plain round
        total (reduce au/add-usage nil [main scout plain main])]
    (t/is (= 400 (:input-tokens total)))
    (t/is (map? (:by-model total)))
    (t/is (= 200 (get-in total [:by-model "anthropic:claude-sonnet-5-5" :input-tokens])))
    (t/is (= 100 (get-in total [:by-model "anthropic:claude-haiku-5-5" :input-tokens])))
    (t/is (= "claude-haiku-5-5" (get-in total [:by-model "anthropic:claude-haiku-5-5" :model])))))
