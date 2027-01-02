(ns ai.agents.analytics-test
  (:require [ai.agents.analytics :as analytics]
            [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare start-event report-event grade-event work pick kit-run graded-runs
         write-lines! priced-env analyze with-kit)

(deftest percentile-keeps-its-boundaries
  (is (nil? (analytics/percentile [] 0.5)))
  (is (= 1 (analytics/percentile [1] 0.5)))
  (is (= 3 (analytics/percentile [1 2 3 4] 0.5)))
  (is (= 4 (analytics/percentile [1 2 3 4] 0.95)))
  (is (= 2 (analytics/percentile [1 2 3 4] 0.4))))

(deftest journal-window-ignores-malformed-lines-and-keeps-the-cutoff
  (fs/with-temp-dir [root {}]
    (let [history (str (fs/path root "history.jsonl"))
          env {"AGENT_ANALYTICS_HISTORY" history}
          old (start-event "old" "implement" "omp:m" 86399 {})
          recent (start-event "recent" "implement" "omp:m" 86400 {})
          undated {"event" "gate"}]
      (write-lines! history [old "{malformed" recent undated])
      (with-redefs [proc/now-seconds (constantly 172800)]
        (is (= [old recent undated] (analytics/load-events env)))
        (is (= [recent] (analytics/load-events env 1)))))))

(deftest quota-history-counts-drops-but-not-resets-or-nonnumeric-samples
  (fs/with-temp-dir [root {}]
    (let [dir (fs/create-dirs (fs/path root "custom"))
          history (str (fs/path dir "quota-history.jsonl"))
          env {"AGENT_ANALYTICS_HISTORY" (str (fs/path dir "history.jsonl"))}
          samples (mapv (fn [[at session weekly]]
                          {"at" at "windows" {"omp" [["5h" session] ["weekly" weekly]]}})
                        [[10 0.8 0.5] [15 true "0.1"] [20 0.75 0.5] [30 0.9 0.4] [40 0.7 0.4]])]
      (write-lines! history samples)
      (is (= {"omp" {"5h" 25.0 "weekly" 10.0}} (analytics/quota-history env)))
      (write-lines! history (conj samples "{malformed"))
      (is (= {} (analytics/quota-history env)) "a corrupt series cannot be presented as complete burn"))))

(deftest quota-burn-adds-accounts-and-skips-the-copy-of-the-best-one
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root) "XDG_STATE_HOME" (str root)}
          file (fs/path (fs/parent (analytics/history-path env)) "quota-history.jsonl")
          sample (fn [at pools] (json/generate-string {"at" at "windows" (update-vals pools (fn [left] [["5h" left 0]]))}))]
      (fs/create-dirs (fs/parent file))
      (spit (str file) (str/join "\n" [(sample 1 {"codex" 1.0 "agy" 1.0})
                                       (sample 2 {"codex" 0.9 "agy" 0.8})
                                       (sample 3 {"codex" 0.9 "codex:a" 0.9 "codex:b" 0.5})
                                       (sample 4 {"codex" 0.6 "codex:a" 0.6 "codex:b" 0.3})]))
      (is (= {"agy" {"5h" 20.0} "codex" {"5h" 60.0}} (analytics/quota-history env))))))

(deftest events-skip-fake-models-and-old-runs
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root) "XDG_STATE_HOME" (str root)}
          now (quot (System/currentTimeMillis) 1000)
          start (fn [name model at] (json/generate-string {"event" "start" "name" name "model" model "at" at}))
          names (fn [& args]
                  (let [out (with-out-str (analytics/run-cli (into ["--json"] args) env))]
                    (map #(get % "model") (get (json/parse-string out) "models"))))]
      (fs/create-dirs (fs/parent (analytics/history-path env)))
      (spit (analytics/history-path env) (str/join "\n" [(start "a" "omp:new" now)
                                                         (start "b" "omp:zzz-smoke-missing" now)
                                                         (start "c" "omp:old" (- now (* 40 86400)))]))
      (is (= ["omp:new"] (names)))
      (is (= #{"omp:new" "omp:old"} (set (names "--days" "0")))))))

(deftest cli-refuses-missing-sync-and-days-values
  (let [err (java.io.StringWriter.)
        run (fn [args] (binding [*err* err] (analytics/run-cli args {"HOME" "/nonexistent"})))]
    (is (= [2 2] [(run ["--sync"]) (run ["--days"])]))
    (is (= (str "agent-analytics: --sync requires user@host\n"
                "agent-analytics: --days requires a number\n")
           (str err)))))

(deftest untrusted-journal-values-do-not-distort-numeric-summaries
  (let [{:strs [models gate verify kits]}
        (analyze
         [(start-event "bad" "implement" "m" true {"kit" ["debunk"] "kit_skills" "junk"
                                                   "quota" {"weekly" true "5h" 0.75}})
          (report-event "bad" "12" {"turns" true "accept_s" "60" "checks" [true 1]
                                    "scope_out" true "quota_age_s" "151" "quota" {"weekly" 0.4 "5h" false}
                                    "change" "junk" "kit_result" "junk" "work" {"skills" "junk"}})
          {"event" "fate" "name" "bad" "kept" 5 "added" "many"}
          (start-event "good" "implement" "m" 0 {"kit" ["debunk"]})
          (report-event "good" 10 {"turns" 4 "accept_s" 8 "scope_out" 0 "checks" [1 1.0]})
          {"event" "gate" "wait_s" true}
          {"event" "gate" "wait_s" "9"}
          {"event" "gate" "wait_s" 0}
          {"event" "gate" "wait_s" 6}
          {"event" "verify" "passed" true "total" 1 "duration_s" false}
          {"event" "verify" "passed" "2" "total" "2" "duration_s" "99"}
          {"event" "verify" "passed" 2 "total" 2 "duration_s" 8}])]
    (is (= [10 4.0 8.0 0 1 0 1 1 {}]
           (pick (first models) ["p50_s" "avg_turns" "avg_accept_s" "scope_violations" "scope_checked"
                                 "stale_quota_reports" "passed" "checked" "avg_quota_drop_pct"])))
    (is (= [4 6 3.0 6] (pick gate ["total" "total_wait_s" "avg_wait_s" "max_wait_s"])))
    (is (= [3 1 8.0] (pick verify ["total" "passed" "avg_s"])))
    (is (= [2 nil nil] (pick (first kits) ["runs" "kept_pct" "cost_per_100_lines"])))))

(deftest overlap-excludes-shared-pool-burn-but-keeps-other-pools
  (let [run (fn [name model at extra]
              (start-event name "implement" model at (merge {"quota" {"5h" 1.0}} extra)))
        report (fn [name at left] (report-event name at {"quota" {"5h" left}}))
        {:strs [models attributed_burn_pct]}
        (analyze [(run "a" "agy:opus" 0 {}) (run "b" "agy:sonnet" 10 {"pool" "agy-3p"})
                  (run "c" "agy:hydrogen" 15 {}) (run "d" "claude:sonnet" 17 {})
                  (report "a" 20 0.8) (report "b" 30 0.7) (report "c" 35 0.9) (report "d" 38 0.8)
                  (run "e" "agy:opus" 40 {}) (report "e" 50 0.6)])]
    (is (= {"agy:opus" {"5h" 40.0} "agy:hydrogen" {"5h" 10.0} "claude:sonnet" {"5h" 20.0}}
           attributed_burn_pct))
    (is (= {"agy:opus" 1 "agy:sonnet" 1 "agy:hydrogen" 0 "claude:sonnet" 0}
           (into {} (map #(pick % ["model" "shared_quota_reports"])) models)))))

(deftest trusted-allows-stay-out-of-gate-hotspots
  (let [gate (get (analyze [{"event" "gate" "decision" "allow" "reason" "Trusted internal tool."}
                            {"event" "gate" "decision" "deny" "reason" "no" "tag" "git-write"}]) "gate")]
    (is (= [2 1 ["no"] [{"tag" "git-write" "decision" "deny" "count" 1}]]
           [(get gate "total") (get gate "trusted") (mapv #(get % "reason") (get gate "top"))
            (get gate "reviews")]))))

(deftest legacy-kits-keep-their-grades-and-checks-without-inventing-telemetry
  (let [{:strs [kits] :as report}
        (analyze [(start-event "r1" "implement" "m" 0 {"kit" ["debunk" "testing"]})
                  (report-event "r1" 10 {"kit_checks" [4 4] "kit_bounces" 1})
                  (grade-event "r1" "pass")
                  (start-event "r2" "implement" "m" 20 {"kit" ["debunk"]})
                  (report-event "r2" 30 {"kit_checks" [3 4] "kit_bounces" 2})
                  (grade-event "r2" "fail")])
        [debunk testing] kits]
    (is (= [["debunk" 2 50.0 1 2 3] ["testing" 1 100.0 1 1 1]]
           (mapv #(pick % ["kit" "runs" "pass_pct" "passed" "checked" "bounces"]) kits)))
    (is (= {"pass" 1 "partial" 0 "fail" 1} (get debunk "old_grades")))
    (is (= ["unknown"] (mapv #(get % "version") (get debunk "versions"))))
    (is (= [nil nil nil nil nil nil nil {} []]
           (pick testing ["quality" "followups_per_run" "median_tokens" "cost_per_run" "cost_per_100_lines"
                          "after_first_pct" "kept_pct" "quota_pct" "skills"])))
    (is (= [[] [] [] 0] (pick report ["model_kits" "kit_versions" "model_work" "uncredited_grades"])))))

(deftest grades-and-kit-cost-go-to-the-model-that-did-the-work
  (fs/with-temp-dir [root {}]
    (let [env (priced-env root "ollama" "qwen3:32b")
          worker "omp:ollama/qwen3:32b"
          starter "omp:vendor/starter"
          kit {"kit" ["debunk"] "kit_version" {"debunk" "v1"}}
          {:strs [models model_kits model_work kits uncredited_grades]}
          (analytics/analyze
           env [(start-event "r1" "implement" starter 0 kit)
                (report-event "r1" 10 {"checks" [1 2] "kit_checks" [2 2] "kit_bounces" 1
                                       "kit_result" {"first" [0 2]} "tokens" {"input" 1000000 "output" 500000}
                                       "work" {"requests" 10 "models" {"ollama/qwen3:32b" 8 "vendor/starter" 2}}})
                (grade-event "r1" "pass")
                (start-event "r2" "implement" worker 20 {})
                (report-event "r2" 30 {"work" {"requests" 4 "models" {"ollama/qwen3:32b" 4}}})
                (grade-event "r2" "fail")
                (start-event "r3" "review" worker 40 {})
                (report-event "r3" 50 {"work" {"requests" 6 "models" {"ollama/qwen3:32b" 6}}})
                (grade-event "r3" "pass")
                (start-event "r4" "implement" starter 60 {"kit" ["other"]})
                (report-event "r4" 70 {"kit_checks" [1 1] "kit_bounces" 0
                                       "work" {"requests" 10 "models" {"ollama/qwen3:32b" 5 "vendor/starter" 5}}})
                (grade-event "r4" "partial")])]
      (is (= {["implement" worker] [2 {"pass" 1 "fail" 1} 50.0]
              ["review" worker] [1 {"pass" 1} 100.0]
              ["implement" starter] [1 {} nil]}
             (into {} (map (fn [row] [(pick row ["role" "model"])
                                      (pick row ["started" "grades" "quality_pct"])])) models)))
      (is (= [[worker "debunk" 1 [0 1] [0 1] [1 1] 100.0 4.0 1]
              [starter "other" 1 [1 1] [0 0] [1 1] nil nil 0]]
             (mapv #(pick % ["model" "kit" "runs" "accept" "kit_first" "kit_final"
                             "pass_pct" "cost_per_run" "bounces"])
                   model_kits)))
      (is (= [[worker 3] [starter 1]] (mapv #(pick % ["model" "runs"]) model_work)))
      (is (= [1 [100.0 nil]] [uncredited_grades (mapv #(get % "pass_pct") kits)])))))

(deftest a-colon-inside-a-model-id-is-not-an-agent-prefix
  (let [{:strs [models]} (analyze [(start-event "r1" "local" "omp:ollama/qwen3:32b" 0 {})
                                   (report-event "r1" 10 {"work" (work 2 2 0 0 1 0 {"ollama/qwen3:32b" 2})})
                                   (start-event "r2" "local" "omp:other/x" 20 {})
                                   (report-event "r2" 30 {"work" (work 2 2 0 0 1 0 {"ollama/qwen3:8b" 2})})])]
    (is (= ["omp:ollama/qwen3:32b" "omp:ollama/qwen3:8b"]
           (sort (map #(get % "model") models))))))

(deftest a-later-work-event-replaces-report-work
  (let [{:strs [models model_kits model_work uncredited_grades]}
        (analyze [(start-event "r1" "implement" "omp:starter" 0 {})
                  (report-event "r1" 10 {"work" (work 10 10 0 0 100 0 {"starter" 10})})
                  (grade-event "r1" "pass")
                  {"event" "work" "name" "r1" "work" (work 2 4 1 1 20 1 {"worker" 2})}])]
    (is (= [["omp:worker" {"pass" 1}]] (mapv #(pick % ["model" "grades"]) models)))
    (is (= [["omp:worker" 1 2 4 2.0 25.0 25.0 20 1]]
           (mapv #(pick % ["model" "runs" "requests" "calls" "calls_per_request"
                           "failed_pct" "repeated_pct" "result_chars" "permission_waits"])
                 model_work)))
    (is (= [[] 0] [model_kits uncredited_grades]))))

(deftest work-ratios-and-counts-use-per-run-medians
  (let [events (mapcat (fn [[i requests calls failed repeated chars waits]]
                         (let [name (str "r" i)]
                           [(start-event name "implement" "omp:m" (* i 10) {})
                            (report-event name (+ 5 (* i 10))
                                          {"work" (work requests calls failed repeated chars waits {"m" requests})})]))
                       [[1 2 6 0 2 100 1] [2 4 16 12 2 200 0] [3 6 6 1 4 900 8]])
        row (first (get (analyze events) "model_work"))]
    (is (= [3 4 6 3.0 16.7 33.3 200 1]
           (pick row ["runs" "requests" "calls" "calls_per_request" "failed_pct" "repeated_pct"
                      "result_chars" "permission_waits"])))))

(deftest kit-checks-aggregate-by-version-and-check-kind-newest-first
  (let [run (fn [name at version result]
              [(start-event name "implement" "omp:m" at
                            (cond-> {"kit" ["debunk"]} version (assoc "kit_version" {"debunk" version})))
               (report-event name (+ 10 at) {"kit_result" result})])
        rows (get (analyze (concat (run "r1" 0 "aaaa" {"bounced" ["prose:x" "prose:y" "refs:a:1"]
                                                       "waived" ["test-lint:skip:f:1"]
                                                       "open" ["unused:a" "unused:b"]
                                                       "not_run" ["proof"]})
                                   (run "r2" 100 "bbbb" {"bounced" ["prose:z"]
                                                         "not_run" ["design" "proof"]})
                                   (run "r3" 50 "aaaa" {"bounced" ["refs:b:2"]})
                                   (run "r4" 200 nil {"bounced" ["meta:missing:x"]})))
                  "kit_versions")
        [unknown newer older] rows]
    (is (= [["unknown" 1] ["bbbb" 1] ["aaaa" 2]] (mapv #(pick % ["version" "runs"]) rows)))
    (is (= 1 (get-in unknown ["checks" "meta" "bounced"])))
    (is (= [1 1 1] (mapv #(get-in newer (into ["checks"] %))
                         [["prose" "bounced"] ["design" "not_run"] ["proof" "not_run"]])))
    (is (= [2 2 1 2 1] (mapv #(get-in older (into ["checks"] %))
                             [["prose" "bounced"] ["refs" "bounced"] ["test-lint" "waived"]
                              ["unused" "open"] ["proof" "not_run"]])))))

(deftest kit-suggestions-require-ten-graded-runs-and-a-better-pass-rate
  (let [roles-path (state/config-file (into {} (System/getenv)) (state/module-dir) "roles.json")
        before (slurp roles-path)
        baseline (first (get-in (json/parse-string before) ["implement" "agents"]))
        base (graded-runs "base" baseline nil ["pass" "fail"])
        events (concat base
                       (graded-runs "few" "omp:few" "debunk" (repeat 9 "pass"))
                       (graded-runs "equal" "omp:equal" "debunk" (concat (repeat 5 "pass") (repeat 5 "fail")))
                       (graded-runs "good" "omp:good" "debunk" (concat (repeat 6 "pass") (repeat 4 "fail")))
                       (graded-runs "best" "omp:best" "debunk" (concat (repeat 7 "pass") (repeat 3 "fail"))))
        proposals (keep #(some->> (re-find #"\{.*\}$" %) json/parse-string)
                        (get (analyze events) "suggestions"))]
    (is (= [{"implement" {"kits" {"debunk" ["omp:best" "omp:good"]}}}] proposals))
    (is (= before (slurp roles-path)) "suggestions never edit the routing configuration")))

(deftest expensive-kit-findings-use-measured-runs-pool-share-and-the-main-cause
  (let [runs (fn [n used extra] (mapcat #(kit-run % used extra) (range n)))
        others (fn [used] (mapcat #(kit-run % used nil) (range 20 30)))
        findings (fn [events]
                   (filter #(str/starts-with? % "Kit debunk is expensive") (get (analyze events) "suggestions")))
        kit-runs (fn [report-extra]
                   (mapcat #(kit-run % 0.3 with-kit report-extra) (range 5)))]
    (is (empty? (findings (concat (runs 4 0.5 with-kit) (others 0.5)))) "fewer than five measured runs")
    (is (empty? (findings (concat (runs 5 0.1 with-kit) (others 0.1)))) "neither kind of expense is high")
    (doseq [[events expected]
            [[(concat (runs 5 0.25 with-kit) (others 0.5))
              (str "Kit debunk is expensive on claude: median 25.0% of the 5h window per run over 5 runs; "
                   "largest cause: the model (claude:sonnet)")]
             [(concat (runs 5 0.1 with-kit) (kit-run 9 0.1 nil))
              (str "Kit debunk is expensive on claude: 83.3% of the pool's attributed 5h burn over 5 runs; "
                   "largest cause: the model (claude:sonnet)")]
             [(kit-runs {"work" {"skills" {}}})
              (str "Kit debunk is expensive on claude: median 30.0% of the 5h window per run over 5 runs; "
                   "largest cause: skill own/debunk (400 chars) is never read")]
             [(kit-runs {"tokens" {"input" 100} "kit_result" {"first_tokens" {"input" 60}}})
              (str "Kit debunk is expensive on claude: median 30.0% of the 5h window per run over 5 runs; "
                   "largest cause: 40.0% of its tokens come after the first stop")]]]
      (is (= [expected] (findings events))))))

(deftest kit-cost-and-fate-use-only-runs-with-the-needed-measurements
  (fs/with-temp-dir [root {}]
    (let [env (priced-env root "ollama" "qwen3:32b")
          run (fn [i tokens extra]
                (let [name (str "run" i)
                      at (* i 100)]
                  [(start-event name "implement" "omp:ollama/qwen3:32b" at
                                {"pool" "omp" "quota" {"5h" 1.0} "kit" ["debunk"]
                                 "kit_version" {"debunk" "v1"} "kit_skills" {"own/debunk" 400}})
                   (report-event name (+ at 10)
                                 (merge {"quota" {"5h" 0.9} "tokens" {"input" tokens}
                                         "kit_result" {"first_tokens" {"input" (quot tokens 2)}}}
                                        extra))]))
          events (concat (run 1 1000000 {"change" {"lines" 200} "work" {"skills" {"debunk" 9}}})
                         (run 2 3000000 {"work" {"skills" {}}})
                         [(assoc (grade-event "run1" "pass") "quality" "great")
                          (assoc (grade-event "run2" "fail") "quality" "poor")
                          {"event" "followup" "name" "run1" "text" "again"}
                          {"event" "followup" "name" "run1" "text" "and again"}
                          {"event" "followup" "name" "nobody" "text" "x"}
                          {"event" "fate" "name" "run1" "kept" 150 "added" 200}
                          {"event" "fate" "name" "run2" "kept" 9 "added" 1}])
          row (first (get (analytics/analyze env events) "kits"))]
      (is (= [{"great" 1 "good" 0 "ok" 0 "poor" 1} nil 1.0 1000000 {"5h" 10.0} 50.0 75.0 4.0 1.0]
             (pick row ["quality" "old_grades" "followups_per_run" "median_tokens" "quota_pct"
                        "after_first_pct" "kept_pct" "cost_per_run" "cost_per_100_lines"])))
      (is (= [{"skill" "own/debunk" "chars" 400 "read" 1 "measured" 2}] (get row "skills"))))))

(deftest a-later-grade-without-a-word-replaces-the-quality
  (let [events (concat (kit-run 1 0.1 with-kit)
                       [(assoc (grade-event "run1" "pass") "quality" "great")
                        (grade-event "run1" "fail")])
        row (first (get (analyze events) "kits"))]
    (is (= [nil {"pass" 0 "partial" 0 "fail" 1}] (pick row ["quality" "old_grades"])))))

(defn- start-event [name role model at extra]
  (merge {"event" "start" "name" name "role" role "model" model "at" at} extra))

(defn- report-event [name at extra]
  (merge {"event" "report" "name" name "at" at "checks" [1 1]} extra))

(defn- grade-event [name grade]
  {"event" "grade" "name" name "grade" grade})

(defn- work [requests calls failed repeated chars waits models]
  {"requests" requests "calls" calls "failed" failed "repeated" repeated
   "result_chars" chars "permission_waits" waits "models" models})

(defn- pick [row ks]
  (mapv #(get row %) ks))

(def ^:private with-kit
  {"kit" ["debunk"] "kit_version" {"debunk" "v1"} "kit_skills" {"own/debunk" 400}})

(defn- kit-run
  ([i used extra] (kit-run i used extra {}))
  ([i used extra report-extra]
   (let [name (str "run" i)
         at (* i 100)]
     [(start-event name "implement" "claude:sonnet" at
                   (merge {"pool" "claude" "quota" {"5h" 1.0}} extra))
      (report-event name (+ at 10)
                    (merge {"quota" {"5h" (- 1.0 used)}} report-extra))])))

(defn- graded-runs [prefix model kit grades]
  (mapcat (fn [i grade]
            (let [name (str prefix i)
                  at (* i 10)]
              [(start-event name "implement" model at (when kit {"kit" [kit]}))
               (report-event name (+ 5 at) {})
               (grade-event name grade)]))
          (range) grades))

(defn- write-lines! [path rows]
  (spit path
        (str (str/join "\n" (map #(if (string? %) % (json/generate-string %)) rows)) "\n")
        :encoding "UTF-8"))

(defn- priced-env [root provider model]
  (let [cache (fs/create-dirs (fs/path root "cache" "opencode"))]
    (spit (str (fs/path cache "models.json"))
          (json/generate-string {provider {"models" {model {"cost" {"input" 2 "output" 4}}}}}))
    {"HOME" (str root) "XDG_CACHE_HOME" (str (fs/parent cache))}))

(defn- analyze [events]
  (analytics/analyze {"HOME" "/nonexistent"} events))

(deftest cli-refuses-unknown-and-bad-flags-and-takes-equals-values
  (let [err (java.io.StringWriter.)
        run (fn [& args] (binding [*err* err] (analytics/run-cli (vec args) {"HOME" "/nonexistent"})))]
    (is (= [2 2 2] [(run "--dayz" "7") (run "--days" "abc") (run "--json=1")]))
    (doseq [days ["-5" "NaN" "Infinity" "1e999"]]
      (is (= 2 (run "--days" days)) days))
    (with-out-str (is (= 0 (run "--days" "0" "--json"))))
    (is (str/includes? (str err) "unknown argument --dayz"))
    (with-out-str (is (= 0 (run "--days=7" "--json"))))))

(deftest sync-keeps-events-appended-while-it-runs
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "history.jsonl"))
          env {"AGENT_ANALYTICS_HISTORY" file}]
      (spit file "{\"at\":1}\n")
      (with-redefs [proc/run-process (fn [{:keys [cmd]} _]
                                       (if (str/includes? (last cmd) "/history.jsonl")
                                         (do (spit file "{\"at\":2}\n" :append true)
                                             {:exit 0 :out "{\"at\":1}\n{\"at\":3}\n"})
                                         {:exit 0 :out ""}))]
        (with-out-str (is (= 0 (analytics/sync-remote env "u@h")))))
      (is (= "{\"at\":1}\n{\"at\":2}\n{\"at\":3}\n" (slurp file))))))

(deftest journals-synced-out-of-order-are-read-in-time-order
  (fs/with-temp-dir [root {}]
    (let [history (str (fs/path root "history.jsonl"))
          env {"HOME" (str root) "AGENT_ANALYTICS_HISTORY" history}
          sample (fn [at left] {"at" at "windows" {"omp" [["5h" left]]}})
          lines #(str/join "\n" (map json/generate-string %))]
      (write-lines! history [(report-event "a" 110 {}) (start-event "b" "implement" "omp:m" 200 {})])
      (write-lines! (str (fs/path root "quota-history.jsonl")) [(sample 200 0.95) (sample 210 0.9)])
      (with-redefs [proc/run-process
                    (fn [{:keys [cmd]} _]
                      {:exit 0 :out (if (str/includes? (last cmd) "/history.jsonl")
                                      (lines [(start-event "a" "implement" "omp:m" 100 {}) (grade-event "a" "pass")])
                                      (lines [(sample 100 0.4)]))})]
        (with-out-str (is (= 0 (analytics/sync-remote env "u@h")))))
      (let [events (analytics/load-events env)]
        (is (= [["start" "a"] ["grade" "a"] ["report" "a"] ["start" "b"]]
               (map (juxt #(get % "event") #(get % "name")) events))
            "an undated event stays behind the one it follows")
        (is (= [2 1] (pick (first (get (analytics/analyze env events) "models")) ["started" "reported"]))))
      (is (= {"omp" {"5h" 5.0}} (analytics/quota-history env)) "a jump back in time is not burn"))))

(deftest only-runs-already-started-share-quota
  (let [run (fn [name at] (start-event name "implement" "omp:m" at {"pool" "omp" "quota" {"5h" 1.0}}))
        done (fn [name at] (report-event name at {"quota" {"5h" 0.9}}))
        shared #(get (first (get (analyze %) "models")) "shared_quota_reports")]
    (is (= 2 (shared [(run "a" 100) (run "b" 150) (done "a" 200) (done "b" 210)])))
    (is (= 0 (shared [(run "late" 9000) (run "early" 8000) (done "early" 8100) (done "late" 9100)])))))
