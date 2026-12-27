(ns agent.quota-test
  (:require [agent.proc :as proc]
            [agent.quota :as quota]
            [agent.state :as state]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]))

(deftest helper-behavior
  (testing "quota-row maps providers"
    (is (= "llamacpp" (quota/quota-row "omp" "local-code")))
    (is (= "codex" (quota/quota-row "omp" "openai-codex/gpt")))
    (is (= "copilot" (quota/quota-row "omp" "github-copilot/x")))
    (is (= "agy-3p" (quota/quota-row "agy" "opus")))
    (is (= "agy" (quota/quota-row "agy" "hydrogen")))
    (is (= "opencode" (quota/quota-row "opencode" "other")))
    (is (= "claude" (quota/quota-row "claude" nil))))
  (testing "duration"
    (is (= "0h0m" (quota/duration 0)))
    (is (= "0h0m" (quota/duration -10)))
    (is (= "1h1m" (quota/duration 3661)))
    (is (= "2d4h" (quota/duration 190000))))
  (testing "row state and route"
    (let [r (quota/row "omp" [["weekly" 0.25 190000] ["5h" 0.5 nil]] 10000)
          ws (get r "windows")]
      (is (= "ok" (get r "state")))
      (is (= "normal" (get r "route")))
      (is (= "used: weekly 75% (2d2h), 5h 50%" (get r "note")))
      (is (= 75 (get (first ws) "used_percent")))
      (is (= "2d2h" (get (first ws) "resets_in")))
      (is (nil? (get (second ws) "reset_epoch"))))
    (is (= "out" (get (quota/row "omp" [["5h" 0.0 nil]] 10000) "state")))
    (is (= "wait" (get (quota/row "omp" [["5h" 0.0 nil]] 10000) "route")))
    (is (= "low" (get (quota/row "omp" [["5h" 0.2 nil]] 10000) "state")))
    (is (= "prefer-now" (get (quota/row "agy" [["weekly" 0.85 58000] ["5h" 0.79 22000]] 10000) "route")))
    (is (= "prefer-now" (get (quota/row "omp" [["7d" 0.44 26000] ["monthly" 0.68 1400000]] 10000) "route"))
        "a week ends before its month")
    (doseq [[why windows] {"month is short" [["7d" 0.44 26000] ["monthly" 0.25 1400000]]
                           "only a 5h window" [["5h" 0.5 19000]]
                           "little left" [["weekly" 0.25 19000]]
                           "5h window low" [["weekly" 0.85 19000] ["5h" 0.1 12000]]
                           "far from reset" [["weekly" 0.85 100000]]}]
      (is (= "normal" (get (quota/row "agy" windows 10000) "route")) why))
    (let [row (quota/row "omp" [["5h" 0.5 "19000"] ["weekly" true 20000] ["daily" "0.0" false]] 10000)]
      (is (= "normal" (get row "route")))
      (is (= [{"label" "5h" "used_percent" 50 "reset_epoch" nil "resets_in" nil}]
             (get row "windows"))))
    (let [unknown (quota/row "omp" [] 10000)]
      (is (= "unknown" (get unknown "state")))
      (is (= "unknown" (get unknown "route")))
      (is (= "no usage data; check login" (get unknown "note"))))))

(deftest omp-pools-name-accounts
  (let [report (fn [email left]
                 {"provider" "openai-codex" "metadata" {"email" email "planType" "plus"}
                  "limits" [{"window" {"id" "7d"} "amount" {"remainingFraction" left}}]})
        rejected {"provider" "openai-codex" "email" "bo@x.com" "orgName" "pro"}]
    (testing "one account is only the pool"
      (is (= {"codex" [["7d" 0.5 nil]]} (quota/omp-pools {"reports" [(report "ana@x.com" 0.5)]}))))
    (testing "several accounts are named; the pool is the one with most left"
      (is (= {"codex" [["7d" 0.9 nil]] "codex:ana-plus" [["7d" 0.5 nil]]
              "codex:ana-plus-2" [["7d" 0.9 nil]] "codex:bo-pro" []}
             (quota/omp-pools {"reports" [(report "ana@x.com" 0.5) (report "ana@y.com" 0.9)]
                               "accountsWithoutUsage" [rejected]}))))
    (testing "metadata names the plan and account of each row, without bare UUIDs"
      (is (= {"codex" {"plan" "plus" "account" "ana@x.com"}
              "codex:ana-plus" {"plan" "plus" "account" "ana@x.com"}
              "codex:bo-pro" {"plan" "pro" "account" "bo@x.com"}}
             (:accounts (meta (quota/omp-pools {"reports" [(report "ana@x.com" 0.5)]
                                                "accountsWithoutUsage" [rejected]})))))
      (is (= {"codex" {"plan" "plus" "account" nil}}
             (:accounts (meta (quota/omp-pools
                               {"reports" [(assoc-in (report nil 0.5) ["metadata" "accountId"]
                                                     "91c26d5f-b253-4af1-b2c2-615a1695dbd7")]}))))))
    (testing "a rejected login alone gives no pool data"
      (is (= {} (quota/omp-pools {"accountsWithoutUsage" [rejected]}))))))

(deftest carry-over-drops-stale-accounts
  (let [prev {"codex" [["7d" 1 200]] "codex:a" [["7d" 1 200]] "codex:b" [["7d" 1 200]]
              "agy" [["5h" 0.5 200]] "claude" [["5h" 0.5 50]]}]
    (testing "a pool with fresh data drops its old account rows; a failed probe keeps its pool"
      (is (= {"codex" [["7d" 0.8 200]] "agy" [["5h" 0.5 200]]}
             (quota/carry-over {"codex" [["7d" 0.8 200]]} prev 100))))
    (testing "account rows survive while their whole pool is missing"
      (is (= #{"codex" "codex:a" "codex:b" "agy"}
             (set (keys (quota/carry-over {} prev 100))))))))

(deftest quota-snapshot-and-age
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root) "XDG_STATE_HOME" (str (fs/path root "state"))}
          path (state/quota-path env)
          ctx {:env env}]
      (state/write-json! path {"omp" [["5h" 0.12567] ["weekly" "0.5"] ["burst" true] ["daily" 0]]})
      (is (= {"5h" 0.1257 "daily" 0.0} (quota/quota-snapshot ctx "omp")))
      (let [mtime-ms (.toMillis (fs/last-modified-time path))
            ctx (assoc ctx :now-fn (constantly (+ (/ (double mtime-ms) 1000.0) 10.0)))]
        (is (= 10 (quota/quota-age ctx)))))))

(deftest claude-window-reset-parsing
  (fs/with-temp-dir [root {}]
    (let [windows (fn [session-reset week-reset]
                    (with-redefs [proc/run-process
                                  (fn [_ _]
                                    {:exit 0
                                     :out (json/generate-string
                                           {"result" (str "Current session: 25% used · resets " session-reset "\n"
                                                          "Current week (all models): 50% used · resets " week-reset)})})]
                      (get (quota/claude-windows {"HOME" (str root)}) "claude")))
          zdt (fn [epoch]
                (java.time.ZonedDateTime/ofInstant
                 (java.time.Instant/ofEpochSecond (long epoch))
                 (java.time.ZoneId/of "UTC")))
          [[label left session] [week-label week-left week]] (windows "Dec 4, 12:50am (UTC)" "Dec 4, 9pm (UTC)")
          midnight (zdt session)
          evening (zdt week)]
      (is (= ["5h" 0.75 "7d" 0.5] [label left week-label week-left]))
      (is (= [12 4 0 50] [(.getMonthValue midnight) (.getDayOfMonth midnight) (.getHour midnight) (.getMinute midnight)]))
      (is (= 21 (.getHour evening)))
      (let [out (str "Current session: 22% used · 3h 38m of 5h · resets Dec 26, 3:50pm (UTC)\n"
                     "Current week (all models): 8% used · day 1 of 7 · resets Jan 1, 2027, 9pm (UTC)")
            found (with-redefs [proc/run-process (fn [_ _] {:exit 0 :out (json/generate-string {"result" out})})]
                    (get (quota/claude-windows {"HOME" (str root)}) "claude"))]
        (is (every? number? (map last found)))
        (is (= [15 21] (map #(.getHour (zdt (last %))) found))))
      (is (nil? (get-in (windows "nonsense" "Dec 4, 9pm (UTC)") [0 2]))))))
