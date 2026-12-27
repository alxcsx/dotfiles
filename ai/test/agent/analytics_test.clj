(ns agent.analytics-test
  (:require [agent.analytics :as analytics]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest helper-behavior
  (testing "percentile"
    (is (nil? (analytics/percentile [] 0.5)))
    (is (= 1 (analytics/percentile [1] 0.5)))
    (is (= 3 (analytics/percentile [1 2 3 4] 0.5)))
    (is (= 4 (analytics/percentile [1 2 3 4] 0.95)))
    (is (= 2 (analytics/percentile [1 2 3 4] 0.4))))
  (testing "load events"
    (fs/with-temp-dir [root {}]
      (let [path (str (fs/path root "h.jsonl"))
            env {"AGENT_ANALYTICS_HISTORY" path}]
        (spit path (str "not json\n"
                        (json/generate-string {"at" 1 "event" "start"}) "\n"
                        (json/generate-string {"at" 2 "event" "report"}) "\n")
              :encoding "UTF-8")
        (is (= [{"at" 1 "event" "start"} {"at" 2 "event" "report"}]
               (mapv #(into {} %) (analytics/load-events env))))
        (is (empty? (analytics/load-events env 1))))))
  (testing "quota burn history"
    (fs/with-temp-dir [root {}]
      (let [history (str (fs/path root "custom/history.jsonl"))
            quota-file (str (fs/path root "custom/quota-history.jsonl"))
            env {"AGENT_ANALYTICS_HISTORY" history}]
        (fs/create-dirs (fs/parent quota-file))
        (spit quota-file
              (str (str/join "\n"
                             [(json/generate-string {"at" 10 "windows" {"omp" [["5h" 0.8] ["weekly" 0.5]]}})
                              (json/generate-string {"at" 15 "windows" {"omp" [["5h" true] ["weekly" "0.1"]]}})
                              (json/generate-string {"at" 20 "windows" {"omp" [["5h" 0.75] ["weekly" 0.5]]}})
                              (json/generate-string {"at" 30 "windows" {"omp" [["5h" 0.9] ["weekly" 0.4]]}})
                              (json/generate-string {"at" 40 "windows" {"omp" [["5h" 0.7] ["weekly" 0.4]]}})])
                   "\n")
              :encoding "UTF-8")
        (let [burn (analytics/quota-history env)]
          (is (= 25.0 (get-in burn ["omp" "5h"])))
          (is (= 10.0 (get-in burn ["omp" "weekly"]))))
        (spit quota-file "{bad\n" :encoding "UTF-8")
        (is (= {} (into {} (analytics/quota-history env))))))))

(deftest journal-numbers-ignore-other-types
  (fs/with-temp-dir [root {}]
    (let [env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          report (analytics/analyze
                  env [{"event" "start" "name" "bad" "model" "m" "at" true
                        "quota" {"weekly" true "5h" 0.75}}
                       {"event" "report" "name" "bad" "at" "12" "turns" true "accept_s" "60"
                        "scope_out" true "quota_age_s" "151" "checks" [true 1]
                        "quota" {"weekly" 0.4 "5h" false}}
                       {"event" "start" "name" "good" "model" "m" "at" 0}
                       {"event" "report" "name" "good" "at" 10 "turns" 4 "accept_s" 8
                        "scope_out" 0 "checks" [1 1.0]}
                       {"event" "gate" "wait_s" true}
                       {"event" "gate" "wait_s" "9"}
                       {"event" "gate" "wait_s" 0}
                       {"event" "gate" "wait_s" 6}
                       {"event" "verify" "passed" true "total" 1 "duration_s" false}
                       {"event" "verify" "passed" "2" "total" "2" "duration_s" "99"}
                       {"event" "verify" "passed" 2 "total" 2 "duration_s" 8}])
          model (first (get report "models"))]
      (is (= [10 4.0 8.0 0 1 0 1 1 {}]
             (mapv model ["p50_s" "avg_turns" "avg_accept_s" "scope_violations" "scope_checked"
                          "stale_quota_reports" "passed" "checked" "avg_quota_drop_pct"])))
      (is (= [4 6 3.0 6] (mapv (get report "gate") ["total" "total_wait_s" "avg_wait_s" "max_wait_s"])))
      (is (= [3 1 8.0] (mapv (get report "verify") ["total" "passed" "avg_s"]))))))

(deftest overlapping-runs-do-not-double-count-quota
  (fs/with-temp-dir [root {}]
    (let [env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          start (fn [name at left] {"event" "start" "name" name "model" "agy:neon" "pool" "agy" "at" at "quota" {"5h" left}})
          report (fn [name at left] {"event" "report" "name" name "at" at "quota" {"5h" left}})
          model (-> (analytics/analyze env [(start "a" 0 1.0) (start "b" 10 0.9)
                                            (report "a" 20 0.8) (report "b" 30 0.7)
                                            (start "c" 40 0.7) (report "c" 50 0.6)])
                    (get "models") first)]
      (is (= 2 (get model "shared_quota_reports")))
      (is (= {"5h" 10.0} (get model "avg_quota_drop_pct"))))))

(deftest trusted-allows-stay-out-of-gate-hotspots
  (fs/with-temp-dir [root {}]
    (let [env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          gate (get (analytics/analyze env [{"event" "gate" "decision" "allow" "reason" "Trusted internal tool."}
                                            {"event" "gate" "decision" "deny" "reason" "no" "tag" "git-write"}]) "gate")]
      (is (= [{"tag" "git-write" "decision" "deny" "count" 1}] (get gate "reviews")))
      (is (= [2 1 ["no"]] [(get gate "total") (get gate "trusted") (mapv #(get % "reason") (get gate "top"))])))))

(deftest per-kit-stats-summarize-runs-grades-checks-and-bounces
  (fs/with-temp-dir [root {}]
    (let [env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          report (analytics/analyze
                  env [{"event" "start" "name" "r1" "role" "implement" "model" "m" "at" 0 "kit" ["debunk" "testing"]}
                       {"event" "report" "name" "r1" "at" 10 "kit_checks" [4 4] "kit_bounces" 1}
                       {"event" "grade" "name" "r1" "grade" "pass"}
                       {"event" "start" "name" "r2" "role" "implement" "model" "m" "at" 20 "kit" ["debunk"]}
                       {"event" "report" "name" "r2" "at" 30 "kit_checks" [3 4] "kit_bounces" 2}
                       {"event" "grade" "name" "r2" "grade" "fail"}])
          kits (into {} (map (juxt #(get % "kit") identity)) (get report "kits"))]
      (is (= [2 50.0 1 2 3]
             (mapv (get kits "debunk") ["runs" "pass_pct" "passed" "checked" "bounces"])))
      (is (= [1 100.0 1 1 1]
             (mapv (get kits "testing") ["runs" "pass_pct" "passed" "checked" "bounces"]))))))
