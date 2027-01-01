(ns ai.agents.quota-test
  (:require [ai.agents.proc :as proc]
            [ai.agents.quota :as quota]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))
(declare probe-result omp-report)
(deftest helper-behavior
  (doseq [[agent model expected]
          [["omp" "local-code" "llamacpp"] ["omp" "llamacpp/foo" "llamacpp"] ["omp" "openai-codex/gpt" "codex"]
           ["omp" "github-copilot/x" "copilot"] ["omp" "opencode-go/x" "omp"] ["omp" nil "omp"]
           ["agy" "opus" "agy-3p"] ["agy" "sonnet" "agy-3p"] ["agy" "gpt-oss" "agy-3p"]
           ["agy" "hydrogen" "agy"] ["opencode" "other" "opencode"] ["claude" nil "claude"]]]
    (is (= expected (quota/quota-row agent model)) (str agent ":" model)))
  (is (= ["0h0m" "0h0m" "1h1m" "2d4h"] (mapv quota/duration [0 -10 3661 190000])))
  (let [r (quota/row "omp" [["weekly" 0.25 190000] ["5h" 0.5 nil]] 10000) unknown (quota/row "omp" [] 10000)]
    (is (= ["ok" "normal" "used: weekly 75% (2d2h), 5h 50%"] (mapv r ["state" "route" "note"])))
    (is (= [{"label" "weekly" "used_percent" 75 "reset_epoch" 190000 "resets_in" "2d2h"}
            {"label" "5h" "used_percent" 50 "reset_epoch" nil "resets_in" nil}]
           (get r "windows")))
    (is (= ["unknown" "unknown" "no usage data; check login"] (mapv unknown ["state" "route" "note"])))))
(deftest quota-routing-respects-every-window-and-reset-boundaries
  (doseq [[why windows state route]
          [["exhausted session overrides healthy week" [["5h" 0 nil] ["7d" 1 110000]] "out" "wait"]
           ["low boundary suppresses preference" [["5h" 0.2 nil] ["7d" 0.9 110000]] "low" "normal"]
           ["exactly one day left and enough spare" [["5h" 0.21 nil] ["7d" 0.3 186400]] "ok" "prefer-now"]
           ["a week ends before its healthy month" [["7d" 0.44 110000] ["monthly" 0.68 1400000]] "ok" "prefer-now"]
           ["month is short" [["7d" 0.44 110000] ["monthly" 0.29 1400000]] "ok" "normal"]
           ["one second too early" [["7d" 0.9 186401]] "ok" "normal"] ["at reset" [["7d" 0.9 100000]] "ok" "prefer-now"]
           ["already reset" [["7d" 0.9 99999]] "ok" "normal"] ["short window" [["5h" 0.9 110000]] "ok" "normal"]
           ["malformed reset" [["7d" 0.9 "110000"]] "ok" "normal"] ["no readable quota" [["7d" "0.9" 110000]] "unknown" "unknown"]]]
    (is (= [state route] (mapv (quota/row "omp" windows 100000) ["state" "route"])) why))
  (is (= [{"label" "7d" "used_percent" 75 "reset_epoch" 280000 "resets_in" "2d2h"}]
         (get (quota/row "omp" [["7d" 0.25 280000] ["daily" true 110000]] 100000) "windows"))))
(deftest a-usage-boost-is-preferred-only-near-its-end
  (let [boost {"until" "2027-01-03" "days" 7}
        at #(.toEpochSecond (.atStartOfDay (java.time.LocalDate/parse %) (java.time.ZoneId/systemDefault)))
        route (fn [day left] (get (quota/row "claude" [["5h" left nil]] (at day) boost) "route"))]
    (is (= ["normal" "prefer-now" "prefer-now" "normal"]
           (mapv #(route % 0.5) ["2026-12-20" "2026-12-30" "2027-01-03" "2027-01-04"])))
    (is (= "prefer-now" (route "2027-01-02" 0.1)))
    (is (= "wait" (route "2027-01-02" 0)))))
(deftest omp-pool-chooses-by-the-account-bottleneck-and-keeps-logins-distinct
  (let [burst-limited [["7d" 0.9 210000000] ["5h" 0.1 0]]
        sustained [["7d" 0.5 210000000] ["5h" 0.6 0] ["bad" "0.2" 0]]
        rejected {"provider" "openai-codex" "email" "bo@x.com" "orgName" "pro"}
        lone (assoc (omp-report nil [["daily" 0.7 0]]) "provider" "github-copilot"
                    "metadata" {"planType" "plus" "accountId" "91c26d5f-b253-4af1-b2c2-615a1695dbd7"})
        found (with-redefs [proc/run-process (constantly (probe-result
                                                          {"reports" [(omp-report "ana@x.com" burst-limited)
                                                                      (omp-report "ana@y.com" sustained) lone
                                                                      (assoc lone "provider" "opencode-go")]
                                                           "accountsWithoutUsage" [rejected]}))]
                (quota/omp-windows {}))]
    (is (= {"codex" [["7d" 0.5 210000.0] ["5h" 0.6 nil]]
            "codex:ana-plus" [["7d" 0.9 210000.0] ["5h" 0.1 nil]]
            "codex:ana-plus-2" [["7d" 0.5 210000.0] ["5h" 0.6 nil]]
            "codex:bo-pro" [] "copilot" [["daily" 0.7 nil]] "omp" [["daily" 0.7 nil]]} found))
    (is (= {"plan" "plus" "account" "ana@y.com"} (get-in (meta found) [:accounts "codex"])))
    (is (= {"plan" "pro" "account" "bo@x.com"} (get-in (meta found) [:accounts "codex:bo-pro"])))
    (is (nil? (get-in (meta found) [:accounts "copilot" "account"])))
    (is (= {} (quota/omp-pools {"accountsWithoutUsage" [rejected]})))))
(deftest quota-refresh-keeps-only-unexpired-fallback-pools
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)}
          cache (state/quota-path env)
          now (atom 200000)
          agy-exit (atom 1)
          prev {"codex" [["7d" 0.1 230000]] "codex:retired" [["7d" 0.8 nil]]
                "agy" [["5h" 0.43217 200002]] "agy-3p" [["7d" 0.8 nil]]
                "copilot" [["5h" 0.8 200000]] "claude" [["5h" 0.9 200001]]}
          codex [["7d" 0.7 220000.0]]
          agy {"command" {"data" {"groups" [{"name" "Gemini"
                                             "buckets" [{"window" "5h" "remaining_fraction" 0.88
                                                         "reset_time" "1970-01-03T13:00:00+01:00"}
                                                        {"window" "7d" "remaining_fraction" 0 "disabled" true}
                                                        {"window" "monthly" "remaining_fraction" "0"}
                                                        {"remaining_fraction" 0}]}]}}}]
      (state/write-json! cache prev) (fs/set-last-modified-time cache (* 1000 (- @now 119)))
      (with-redefs [proc/now-seconds (fn [] @now)
                    proc/run-process (fn [{:keys [cmd]} _]
                                       (case cmd
                                         ["omp" "usage" "--json"] (probe-result
                                                                   {"reports" [(omp-report "ana@x.com" [["7d" 0.7 220000000]])]})
                                         ["agy" "usage" "--json"] (assoc (probe-result agy) :exit @agy-exit)
                                         ["claude" "-p" "/usage" "--output-format" "json" "--no-session-persistence"]
                                         {:exit 0 :out "{malformed"}))]
        (is (= prev (quota/collect env false)) "a fresh cache is reused")
        (swap! now inc)
        (let [expected {"codex" codex "agy" (prev "agy") "agy-3p" (prev "agy-3p")}]
          (is (= expected (quota/collect env false)) "TTL refresh keeps only unexpired failed pools")
          (is (= expected (state/read-json cache)))
          (is (= [{"at" @now "windows" expected}] (state/read-journal (state/quota-history-path env))))
          (is (= {"5h" 0.4322} (quota/quota-snapshot {:env env} "agy"))))
        (fs/set-last-modified-time cache (* 1000 (- @now 3600)))
        (reset! agy-exit 0)
        (is (= {"codex" codex "agy" [["5h" 0.88 216000.0]]} (quota/collect env true))
            "an hour-old snapshot cannot supply quota; malformed and disabled buckets do not block valid ones")))))
(deftest quota-age-and-economy-cli-use-observed-state
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)}
          cache (state/quota-path env)
          run (fn [args]
                (let [out (java.io.StringWriter.) err (java.io.StringWriter.)]
                  (binding [*out* out *err* err]
                    {:exit (quota/run-cli args env) :out (str out) :err (str err)})))
          with-board (fn [board f]
                       (with-redefs [quota/collect (fn [_ refresh?]
                                                     (when refresh? (throw (ex-info "unexpected refresh" {})))
                                                     board)]
                         (f)))]
      (state/write-json! cache {"omp" [["5h" 0.5 nil]]})
      (let [mtime (/ (double (.toMillis (fs/last-modified-time cache))) 1000.0)]
        (is (= [10 -5] (mapv #(quota/quota-age {:env env :now-fn (constantly %)})
                             [(+ mtime 10) (- mtime 5)]))))
      (is (= [0 "" ""] (let [{:keys [exit out err]} (run ["economy" "on"])] [exit out err])))
      (is (= "on\n" (slurp (state/economy-path env))))
      (let [bad (run ["economy" "maybe"])]
        (is (= 1 (:exit bad)))
        (is (re-find #"usage: agent-quota economy" (:err bad)))
        (is (= "on\n" (slurp (state/economy-path env)))))
      (is (= "on (forced)\n" (:out (with-board {} #(run ["economy"])))))
      (fs/delete (state/economy-path env))
      (is (= "off (auto: 2 healthy)\n"
             (:out (with-board {"omp" [["5h" 0.5 nil]] "codex" [["7d" 0.5 nil]]} #(run ["economy"])))))
      (is (= "on (auto: 1 healthy; tight: omp low)\n"
             (:out (with-board {"omp" [["5h" 0.2 nil]] "codex" [["7d" 0.5 nil]]} #(run ["economy"])))))
      (is (= 1 (:exit (run ["bogus"]))))
      (is (= 0 (:exit (run ["economy" "auto"])))))))
(deftest claude-reset-times-survive-usage-formatting
  (fs/with-temp-dir [root {}]
    (doseq [[session-reset expected] [["Dec 4, 12:50am (UTC)" [12 4 0 50]] ["nonsense" nil]]]
      (let [out (str "Current session: 25% used · 3h 38m of 5h · resets " session-reset "\n"
                     "Current week (all models): 50% used · day 1 of 7 · resets Jan 1, 2027, 9pm (UTC)")
            windows (with-redefs [proc/run-process (fn [{:keys [cmd]} _]
                                                     (case cmd
                                                       ["claude" "-p" "/usage" "--output-format" "json" "--no-session-persistence"]
                                                       (probe-result {"result" out})
                                                       ["claude" "auth" "status" "--json"] {:exit 1}))]
                      (get (quota/claude-windows {"HOME" (str root)}) "claude"))
            local-time (fn [epoch]
                         (when epoch
                           (let [utc (.atZone (java.time.Instant/ofEpochSecond (long epoch)) (java.time.ZoneId/of "UTC"))]
                             [(.getMonthValue utc) (.getDayOfMonth utc) (.getHour utc) (.getMinute utc)])))]
        (is (= [["5h" 0.75 expected] ["7d" 0.5 [1 1 21 0]]]
               (mapv (fn [[label left reset]] [label left (local-time reset)]) windows)))))))
(deftest llamacpp-note-names-only-failed-models
  (is (= "cannot load model-b, model-c (see agent-doctor); other models ready"
         (quota/llamacpp-note (json/generate-string
                               {"data" [{"id" "model-a" "status" {"failed" false}}
                                        {"id" "model-b" "status" {"failed" true}}
                                        {"id" "model-c" "status" {"failed" true}}]}))))
  (is (= "llama.cpp models ready" (quota/llamacpp-note "{\"data\":[]}"))))
(defn- probe-result [data] {:exit 0 :out (json/generate-string data)})
(defn- omp-report [email windows]
  {"provider" "openai-codex" "metadata" {"email" email "planType" "plus"}
   "limits" (mapv (fn [[id left ms]] {"window" {"id" id "resetsAt" ms} "amount" {"remainingFraction" left}}) windows)})