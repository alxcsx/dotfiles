(ns agent.analytics-test
  (:require [agent.analytics :as analytics]
            [agent.analytics.kits :as kits]
            [agent.state :as state]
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

(defn- start-event [name role model at extra]
  (merge {"event" "start" "name" name "role" role "model" model "at" at} extra))

(defn- report-event [name at extra]
  (merge {"event" "report" "name" name "at" at "checks" [1 1]} extra))

(defn- work [requests calls failed repeated chars waits models]
  {"requests" requests "calls" calls "failed" failed "repeated" repeated
   "result_chars" chars "permission_waits" waits "models" models})

(defn- graded-runs [prefix role model kit grades]
  (vec
   (mapcat
    (fn [i grade]
      (let [name (str prefix i)]
        [(start-event name role model (* i 10)
                      (if kit
                        {"kit" [kit] "kit_version" {kit "aaaaaaaaaaaa"}}
                        {}))
         (report-event name (+ 5 (* i 10))
                       (if kit
                         {"kit_checks" [1 1] "kit_bounces" 0
                          "kit_result" {"first" [1 1] "bounced" []
                                        "waived" [] "open" [] "not_run" []}}
                         {}))
         {"event" "grade" "name" name "grade" grade}]))
    (range)
    grades)))

(deftest work-models-credit-runs-and-model-kit-table
  (fs/with-temp-dir [root {}]
    (let [cache (fs/path root "cache")
          _ (fs/create-dirs (fs/path cache "opencode"))
          _ (spit (str (fs/path cache "opencode" "models.json"))
                  (json/generate-string
                   {"openai" {"models" {"gpt-6.2-sol" {"cost" {"input" 2 "output" 4}}}}}))
          env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))
               "XDG_CACHE_HOME" (str cache)}
          events
          [(start-event "r1" "implement" "omp:opencode-go/subq-savant-1.5" 0
                        {"kit" ["debunk"] "kit_version" {"debunk" "aaaa00000001"}})
           (report-event "r1" 10
                         {"kit_checks" [2 2] "kit_bounces" 0
                          "kit_result" {"first" [2 2] "bounced" [] "waived" [] "open" [] "not_run" []}
                          "tokens" {"input" 1000000 "output" 500000}
                          "work" (work 10 20 2 4 1000 1
                                       {"openai-codex/gpt-6.2-sol" 8
                                        "opencode-go/subq-savant-1.5" 2})})
           {"event" "grade" "name" "r1" "grade" "pass"}
           (start-event "r2" "implement" "omp:openai-codex/gpt-6.2-sol" 20 {})
           (report-event "r2" 30
                         {"work" (work 4 8 0 0 300 2
                                       {"openai-codex/gpt-6.2-sol" 4})})
           {"event" "grade" "name" "r2" "grade" "fail"}
           (start-event "r3" "review" "omp:openai-codex/gpt-6.2-sol" 40 {})
           (report-event "r3" 50
                         {"work" (work 6 12 1 1 400 0
                                       {"openai-codex/gpt-6.2-sol" 6})})
           {"event" "grade" "name" "r3" "grade" "pass"}
           (start-event "r4" "implement" "omp:opencode-go/subq-savant-1.5" 60 {})
           (report-event "r4" 70
                         {"work" (work 10 10 0 0 100 0
                                       {"openai-codex/gpt-6.2-sol" 5
                                        "opencode-go/subq-savant-1.5" 5})})
           {"event" "grade" "name" "r4" "grade" "partial"}]
          report (analytics/analyze env events)
          models (get report "models")
          model-row (fn [role model]
                      (first (filter #(and (= role (get % "role"))
                                           (= model (get % "model")))
                                     models)))
          gpt-impl (model-row "implement" "omp:openai-codex/gpt-6.2-sol")
          gpt-review (model-row "review" "omp:openai-codex/gpt-6.2-sol")
          subq-impl (model-row "implement" "omp:opencode-go/subq-savant-1.5")
          model-kits (get report "model_kits")
          kit-row (fn [model kit]
                    (first (filter #(and (= model (get % "model"))
                                         (= kit (get % "kit")))
                                   model-kits)))]
      (is (= [2 1 50.0]
             [(get gpt-impl "started") (get-in gpt-impl ["grades" "pass"])
              (get gpt-impl "quality_pct")]))
      (is (= [1 1 100.0]
             [(get gpt-review "started") (get-in gpt-review ["grades" "pass"])
              (get gpt-review "quality_pct")]))
      (is (= [1 {} nil]
             [(get subq-impl "started") (into {} (get subq-impl "grades"))
              (get subq-impl "quality_pct")]))
      (is (= 1 (get report "uncredited_grades")))
      (let [r (kit-row "omp:openai-codex/gpt-6.2-sol" "debunk")]
        (is (= [1 [1 1] [1 1] [1 1] 100.0 10 0]
               (mapv #(get r %) ["runs" "accept" "kit_first" "kit_final" "pass_pct"
                                 "p50_s" "bounces"])))
        (is (= 4.0 (get r "cost_per_run"))))
      (is (= ["debunk"] (distinct (map #(get % "kit") model-kits)))
          "kits are judged on their own runs, not against runs without one")
      (is (= ["omp:openai-codex/gpt-6.2-sol" "omp:opencode-go/subq-savant-1.5"]
             (mapv #(get % "model") (get report "model_work"))))
      (is (= [1 0] [(get (first (get report "kit_versions")) "runs")
                    (count (get (first (get report "kit_versions")) "checks"))])))))

(deftest no-qualifying-model-credits-start-but-not-grade
  (let [env {"HOME" "/nonexistent"}
        report (analytics/analyze
                env
                [(start-event "r1" "implement" "omp:starter" 0
                              {"kit" ["debunk"] "kit_version" {"debunk" "abc123abc123"}})
                 (report-event "r1" 10
                               {"kit_checks" [1 1] "kit_bounces" 1
                                "kit_result" {"first" [1 2] "bounced" ["prose:ai-word:x"]
                                              "waived" [] "open" [] "not_run" []}
                                "work" (work 2 4 1 1 20 1 {"openai/one" 1 "other/two" 1})})
                 {"event" "grade" "name" "r1" "grade" "fail"}])
        models (get report "models")
        row (first (get report "model_kits"))]
    (is (= [1 "omp:starter" {} nil]
           [(get (first models) "started") (get (first models) "model")
            (into {} (get (first models) "grades")) (get (first models) "quality_pct")]))
    (is (= 1 (get report "uncredited_grades")))
    (is (= [1 [0 1] [1 1] {} nil 1 1.0]
           (mapv #(get row %) ["runs" "kit_first" "kit_final" "grades"
                               "pass_pct" "bounces" "bounces_per_run"])))
    (is (= ["omp:starter"] (mapv #(get % "model") (get report "model_work"))))
    (is (nil? (get (first (get report "kits")) "pass_pct")))))

(deftest colon-inside-a-model-id-is-not-an-agent-prefix
  (let [report (analytics/analyze
                {"HOME" "/nonexistent"}
                [(start-event "r1" "local" "omp:ollama/qwen3:32b" 0 {})
                 (report-event "r1" 10 {"work" (work 2 2 0 0 1 0 {"ollama/qwen3:32b" 2})})
                 (start-event "r2" "local" "omp:other/x" 20 {})
                 (report-event "r2" 30 {"work" (work 2 2 0 0 1 0 {"ollama/qwen3:8b" 2})})])]
    (is (= ["omp:ollama/qwen3:32b" "omp:ollama/qwen3:8b"]
           (sort (map #(get % "model") (get report "models")))))))

(deftest accept-and-kit-checks-are-counted-apart
  (let [report (analytics/analyze
                {"HOME" "/nonexistent"}
                [(start-event "r1" "implement" "omp:m" 0
                              {"kit" ["debunk"] "kit_version" {"debunk" "aaaa00000001"}})
                 (report-event "r1" 10
                               {"checks" [1 2] "kit_checks" [1 1] "kit_bounces" 0
                                "kit_result" {"first" [1 1] "bounced" [] "waived" []
                                              "open" [] "not_run" []}})])
        row (first (get report "model_kits"))]
    (is (= [1 1 [0 1] [1 1] [1 1]]
           (mapv #(get row %) ["runs" "reported" "accept" "kit_first" "kit_final"])))))

(deftest work-event-corrects-report-work
  (let [env {"HOME" "/nonexistent"}
        report (analytics/analyze
                env
                [(start-event "r1" "implement" "omp:starter" 0 {})
                 (report-event "r1" 10
                               {"work" (work 10 10 0 0 100 0 {"starter" 10})})
                 {"event" "grade" "name" "r1" "grade" "pass"}
                 {"event" "work" "name" "r1"
                  "work" (work 2 4 1 1 20 1 {"worker" 10})}])
        models (get report "models")
        work-row (first (get report "model_work"))]
    (is (= ["omp:worker"]
           (mapv #(get % "model") models)))
    (is (= [1 100.0] [(get (first models) "started") (get (first models) "quality_pct")]))
    (is (= ["omp:worker" 1 2 4 2.0 25.0 25.0 20 1]
           (mapv #(get work-row %) ["model" "runs" "requests" "calls" "calls_per_request"
                                    "failed_pct" "repeated_pct" "result_chars"
                                    "permission_waits"])))
    (is (empty? (get report "model_kits")))
    (is (= 0 (get report "uncredited_grades")))))

(deftest kit-version-table-groups-ids-by-check-newest-first
  (let [env {"HOME" "/nonexistent"}
        report (analytics/analyze
                env
                [(start-event "r1" "implement" "omp:m" 0
                              {"kit" ["debunk"] "kit_version" {"debunk" "aaaa00000001"}})
                 (report-event "r1" 10
                               {"kit_checks" [1 3] "kit_bounces" 2
                                "kit_result" {"first" [1 3]
                                              "bounced" ["prose:ai-word:a" "prose:ai-word:b"
                                                         "refs:a:1"]
                                              "waived" ["test-lint:skip:f:1"]
                                              "open" ["unused:foo" "unused:bar"]
                                              "not_run" ["proof"]}})
                 (start-event "r2" "implement" "omp:m" 100
                              {"kit" ["debunk"] "kit_version" {"debunk" "bbbb00000002"}})
                 (report-event "r2" 110
                               {"kit_checks" [1 1] "kit_bounces" 0
                                "kit_result" {"first" [1 1]
                                              "bounced" ["prose:summary-closer:z"]
                                              "waived" [] "open" []
                                              "not_run" ["design" "proof"]}})
                 (start-event "r3" "implement" "omp:m" 50
                              {"kit" ["debunk"] "kit_version" {"debunk" "aaaa00000001"}})
                 (report-event "r3" 60
                               {"kit_checks" [1 2] "kit_bounces" 1
                                "kit_result" {"first" [1 2] "bounced" ["refs:b:2"]
                                              "waived" [] "open" [] "not_run" []}})
                 (start-event "r4" "implement" "omp:m" 200 {"kit" ["debunk"]})
                 (report-event "r4" 210
                               {"kit_checks" [1 1] "kit_bounces" 0
                                "kit_result" {"first" [1 1] "bounced" ["meta:missing:x"]
                                              "waived" [] "open" [] "not_run" []}})])
        versions (get report "kit_versions")
        by-version (into {} (map (juxt #(get % "version") identity)) versions)
        aaaa (get by-version "aaaa00000001")
        bbbb (get by-version "bbbb00000002")
        unknown (get by-version "unknown")
        counts (fn [row check] (into {} (get-in row ["checks" check])))]
    (is (= ["refs" "proof" "test-lint"]
           (mapv kits/check-group ["refs:a:1" "proof" "test-lint:skip:x:1"])))
    (is (= ["unknown" "bbbb00000002" "aaaa00000001"]
           (mapv #(get % "version") versions)))
    (is (= [2 "bounced" 2] [(get aaaa "runs") "bounced" (get (counts aaaa "prose") "bounced")]))
    (is (= {"bounced" 2 "waived" 0 "open" 0 "not_run" 0} (counts aaaa "refs")))
    (is (= [1 0 2 1]
           [(get-in aaaa ["checks" "test-lint" "waived"])
            (get-in aaaa ["checks" "design" "not_run"] 0)
            (get-in aaaa ["checks" "unused" "open"])
            (get-in aaaa ["checks" "proof" "not_run"])]))
    (is (= [1 1 1]
           [(get-in bbbb ["checks" "prose" "bounced"])
            (get-in bbbb ["checks" "design" "not_run"])
            (get-in bbbb ["checks" "proof" "not_run"])]))
    (is (= 1 (get-in unknown ["checks" "meta" "bounced"])))))

(deftest model-work-table-medians-per-run
  (let [env {"HOME" "/nonexistent"}
        events (vec
                (mapcat
                 (fn [[i requests calls failed repeated chars waits]]
                   (let [name (str "r" i)]
                     [(start-event name "implement" "omp:openai-codex/gpt-6.2-sol" (* i 10) {})
                      (report-event name (+ 5 (* i 10))
                                    {"work" (work requests calls failed repeated chars waits
                                                  {"openai-codex/gpt-6.2-sol" requests})})]))
                 [[1 10 20 2 2 100 1]
                  [2 20 40 8 8 200 2]
                  [3 30 60 18 18 300 3]]))
        report (analytics/analyze env events)
        row (first (get report "model_work"))]
    (is (= [3 20 40 2.0 20.0 20.0 200 2]
           (mapv #(get row %) ["runs" "requests" "calls" "calls_per_request"
                               "failed_pct" "repeated_pct" "result_chars"
                               "permission_waits"])))))

(deftest kit-suggestions-require-ten-graded-runs-and-beat-first-candidate
  (fs/with-temp-dir [root {}]
    (let [roles-path (state/join-path (state/module-dir) "agents" "roles.json")
          roles (state/parse-json! (slurp roles-path))
          first-agent (first (get-in roles ["implement" "agents"]))
          before (slurp roles-path)
          env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          events (vec (concat
                       (graded-runs "base" "implement" first-agent nil ["pass" "fail"])
                       (graded-runs "kit1" "implement" "omp:kit-model" "debunk"
                                    (concat (repeat 6 "pass") (repeat 4 "fail")))
                       (graded-runs "kit2" "implement" "omp:other-model" "debunk"
                                    (concat (repeat 7 "pass") (repeat 3 "fail")))))
          report (analytics/analyze env events)
          suggestions (get report "suggestions")]
      (is (some #(str/includes?
                  %
                  "{\"implement\":{\"kits\":{\"debunk\":[\"omp:other-model\",\"omp:kit-model\"]}}}")
                suggestions))
      (is (= before (slurp roles-path))))))

(deftest no-kit-suggestion-under-ten-runs-or-not-beating
  (fs/with-temp-dir [root {}]
    (let [roles-path (state/join-path (state/module-dir) "agents" "roles.json")
          roles (state/parse-json! (slurp roles-path))
          first-agent (first (get-in roles ["implement" "agents"]))
          env {"AGENT_ANALYTICS_HISTORY" (str (fs/path root "history.jsonl"))}
          base (graded-runs "base" "implement" first-agent nil ["pass" "fail"])
          under-ten (analytics/analyze
                     env
                     (vec (concat base
                                  (graded-runs "kit" "implement" "omp:kit-model" "debunk"
                                               (repeat 9 "pass")))))
          equal (analytics/analyze
                 env
                 (vec (concat base
                              (graded-runs "kit" "implement" "omp:kit-model" "debunk"
                                           (concat (repeat 5 "pass") (repeat 5 "fail"))))))]
      (is (not-any? #(str/includes? % "{\"implement\"")
                    (get under-ten "suggestions")))
      (is (not-any? #(str/includes? % "{\"implement\"")
                    (get equal "suggestions"))))))

(deftest old-journal-keeps-new-tables-empty
  (let [env {"HOME" "/nonexistent"}
        report (analytics/analyze
                env
                [{"event" "start" "name" "r1" "role" "implement" "model" "m" "at" 0
                  "kit" ["debunk"]}
                 {"event" "report" "name" "r1" "at" 10 "kit_checks" [4 4] "kit_bounces" 1}
                 {"event" "grade" "name" "r1" "grade" "pass"}])]
    (is (empty? (get report "model_kits")))
    (is (empty? (get report "kit_versions")))
    (is (empty? (get report "model_work")))
    (is (= 0 (get report "uncredited_grades")))
    (is (= 1 (count (get report "kits"))))))

(deftest kit-rows-of-old-events-show-nothing-they-did-not-record
  (let [report (analytics/analyze
                {"HOME" "/nonexistent"}
                [{"event" "start" "name" "r1" "role" "implement" "model" "m" "at" 0 "kit" ["debunk"]}
                 {"event" "report" "name" "r1" "at" 10}
                 {"event" "grade" "name" "r1" "grade" "pass"}])
        row (first (get report "kits"))]
    (is (= [1 {"pass" 1 "partial" 0 "fail" 0} nil nil nil nil nil {} nil nil []]
           (mapv #(get row %) ["runs" "old_grades" "quality" "followups_per_run" "median_tokens" "cost_per_run"
                               "cost_per_100_lines" "quota_pct" "after_first_pct" "kept_pct" "skills"])))
    (is (= ["unknown"] (mapv #(get % "version") (get row "versions"))))
    (is (empty? (get report "suggestions")))))

(defn- kit-run
  "Events of one run on the claude pool that used `used` of its 5h window."
  [i used extra]
  (let [name (str "run" i)]
    [(merge {"event" "start" "name" name "role" "implement" "model" "claude:sonnet" "pool" "claude" "at" (* i 100)
             "quota" {"5h" 1.0}}
            extra)
     {"event" "report" "name" name "at" (+ (* i 100) 10) "quota" {"5h" (- 1.0 used)}}]))

(def ^:private with-kit {"kit" ["debunk"] "kit_version" {"debunk" "v1"} "kit_skills" {"own/debunk" 400}})

(defn- suggestions [events]
  (filter #(str/starts-with? % "Kit ") (get (analytics/analyze {"HOME" "/nonexistent"} (vec events)) "suggestions")))

(deftest a-kit-is-called-expensive-only-past-the-thresholds
  (let [kit (fn [n used] (mapcat #(kit-run % used with-kit) (range n)))
        others (fn [used] (mapcat #(kit-run % used {}) (range 20 30)))]
    (is (empty? (suggestions (concat (kit 4 0.5) (others 0.5)))) "too few runs")
    (is (empty? (suggestions (concat (kit 5 0.1) (others 0.1)))) "a third of the burn, a tenth per run")
    (is (= [(str "Kit debunk is expensive on claude: median 30.0% of the 5h window per run over 5 runs; "
                 "largest cause: the model (claude:sonnet)")]
           (suggestions (concat (kit 5 0.3) (others 0.5)))))
    (is (= [(str "Kit debunk is expensive on claude: 83.3% of the pool's attributed 5h burn over 5 runs; "
                 "largest cause: the model (claude:sonnet)")]
           (suggestions (concat (kit 5 0.1) (kit-run 9 0.1 {})))))))

(deftest the-suggestion-names-the-largest-cause
  (let [run (fn [report-extra]
              (mapcat (fn [i]
                        (let [[start report] (kit-run i 0.3 with-kit)]
                          [start (merge report report-extra)]))
                      (range 5)))]
    (is (str/ends-with? (first (suggestions (run {"work" {"skills" {}}})))
                        "largest cause: skill own/debunk (400 chars) is never read"))
    (is (str/ends-with? (first (suggestions (run {"tokens" {"input" 100}
                                                  "kit_result" {"first_tokens" {"input" 60}}})))
                        "largest cause: 40.0% of its tokens come after the first stop"))))

(deftest kit-rows-count-quality-cost-follow-ups-and-what-was-kept
  (fs/with-temp-dir [cache {}]
    (fs/create-dirs (fs/path cache "opencode"))
    (spit (str (fs/path cache "opencode" "models.json"))
          (json/generate-string {"anthropic" {"models" {"sonnet" {"cost" {"input" 2 "output" 4}}}}}))
    (let [env {"HOME" "/nonexistent" "XDG_CACHE_HOME" (str cache)}
          run (fn [i quality tokens extra]
                (let [[start report] (kit-run i 0.1 with-kit)]
                  [start
                   (merge report {"tokens" {"input" tokens} "kit_result" {"first_tokens" {"input" (quot tokens 2)}}} extra)
                   {"event" "grade" "name" (str "run" i) "grade" (if (= "poor" quality) "fail" "pass") "quality" quality}]))
          report (analytics/analyze
                  env (vec (concat (run 1 "great" 1000000 {"change" {"lines" 200} "work" {"skills" {"debunk" 9}}})
                                   (run 2 "poor" 3000000 {"work" {"skills" {}}})
                                   [{"event" "followup" "name" "run1" "text" "again"}
                                    {"event" "followup" "name" "run1" "text" "and again"}
                                    {"event" "followup" "name" "nobody" "text" "x"}
                                    {"event" "fate" "name" "run1" "kept" 150 "added" 200}
                                    {"event" "fate" "name" "run2" "kept" 9 "added" 1}])))
          row (first (get report "kits"))]
      (is (= {"great" 1 "good" 0 "ok" 0 "poor" 1} (into {} (get row "quality"))))
      (is (= [nil 1.0 1000000 {"5h" 10.0} 50.0 75.0]
             (mapv #(get row %) ["old_grades" "followups_per_run" "median_tokens" "quota_pct" "after_first_pct" "kept_pct"])))
      (is (= [{"skill" "own/debunk" "chars" 400 "read" 1 "measured" 2}] (mapv #(into {} %) (get row "skills"))))
      (is (= ["v1"] (mapv #(get % "version") (get row "versions")))))))

(deftest a-later-grade-without-a-word-replaces-the-quality
  (let [report (analytics/analyze
                {"HOME" "/nonexistent"}
                (vec (concat (kit-run 1 0.1 with-kit)
                             [{"event" "grade" "name" "run1" "grade" "pass" "quality" "great"}
                              {"event" "grade" "name" "run1" "grade" "fail"}])))
        row (first (get report "kits"))]
    (is (nil? (get row "quality")))
    (is (= 1 (get-in row ["old_grades" "fail"])))))

(deftest junk-in-old-journals-never-crashes-the-kit-rows
  (let [report (analytics/analyze
                {"HOME" "/nonexistent"}
                [{"event" "start" "name" "r1" "model" "m" "at" true "kit" ["debunk"] "kit_skills" "junk"}
                 {"event" "report" "name" "r1" "at" 10 "change" "junk" "kit_result" "junk" "work" {"skills" "x"} "quota" 1}
                 {"event" "fate" "name" "r1" "kept" 5 "added" "many"}
                 {"event" "start" "name" "r2" "model" "m" "at" "0" "kit" ["debunk"] "kit_skills" {"own/a" 1}}])]
    (is (= [2 nil nil] (mapv (first (get report "kits")) ["runs" "kept_pct" "cost_per_100_lines"]))
        "no crash")))

(deftest an-old-run-without-a-pool-still-finds-it
  (is (= ["agy-3p" "agy" "claude"] (map #'analytics/model-pool ["agy:opus" "agy:hydrogen" "claude"]))))
