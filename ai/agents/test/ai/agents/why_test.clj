(ns ai.agents.why-test
  (:require [ai.agents.ask :as ask]
            [ai.agents.state :as state]
            [ai.agents.why :as why]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private prices (constantly {"input" 1 "output" 1}))

(def ^:private old-events
  [{"event" "start" "name" "impl-a-1111" "role" "implement" "model" "omp:m" "at" 0}
   {"event" "report" "name" "impl-a-1111" "at" 120 "checks" [1 1]}])

(def ^:private rid "why-full-run-0123456789")

(def ^:private full-events
  [{"event" "start" "name" "impl-b-2222" "run_id" "older-run-0123456789" "role" "quick" "model" "omp:old" "at" 0}
   {"event" "start" "name" "impl-b-2222" "run_id" rid "role" "implement" "model" "omp:vendor/m" "at" 100
    "effort" "high" "task" "Fix the parser" "pool" "omp" "quota" {"5h" 0.9} "kit" ["debunk"]
    "kit_version" {"debunk" "abc123"} "kit_skills" {"own/debunk" 5000 "own/other" 100}}
   {"event" "progress" "name" "impl-b-2222" "run_id" rid "phase" "Build" "tokens" {"input" 1000}}
   {"event" "progress" "name" "impl-b-2222" "run_id" rid "phase" "Verify" "tokens" {"input" 5000}}
   {"event" "followup" "name" "impl-b-2222" "run_id" rid "text" "also handle\nempty input"}
   {"event" "report" "name" "impl-b-2222" "run_id" rid "at" 700 "tokens" {"input" 8000}
    "kit_checks" [1 2] "kit_bounces" 2 "scope_out" 1 "text" "SCOPE: outside files[]: x.md\nDone"
    "kit_result" {"first" [0 2] "bounced" ["refs:a:1"] "waived" ["prose:x"] "open" ["refs:b:2"] "not_run" ["proof"]
                  "first_tokens" {"input" 4000}}
    "acceptance" {"passed" 1 "total" 2 "results" [{"status" "passed" "command" "ok"} {"status" "failed" "command" "bb test"}]}
    "work" {"calls" 40 "failed" 3 "repeated" 2 "permission_waits" 1 "models" {"vendor/m" 6 "vendor/n" 4}
            "skills" {"own/debunk" 3000}}
    "quota" {"5h" 0.8} "change" {"files" 2 "lines" 50 "test_lines" 10} "report_path" "/x/report.md"}
   {"event" "grade" "name" "impl-b-2222" "grade" "partial" "quality" "ok" "cause" "incomplete" "part" "spec"
    "by" "orchestrator" "text" "missed a case"}
   {"event" "fate" "name" "impl-b-2222" "run_id" rid "kept" 40 "added" 50}])

(deftest names-match-exactly-or-by-a-part
  (let [events (concat old-events full-events)]
    (is (= ["impl-a-1111"] (why/matching-runs events "impl-a-1111")))
    (is (= ["impl-b-2222"] (why/matching-runs events "b-22")))
    (is (= ["impl-a-1111" "impl-b-2222"] (why/matching-runs events "impl")))
    (is (= ["impl-a-1111"]
           (why/matching-runs (concat events [{"event" "start" "name" "impl-a-1111-longer"}]) "impl-a-1111")))
    (is (= [] (why/matching-runs events "nope")))))

(deftest an-old-run-says-only-what-it-knows
  (is (= ["impl-a-1111"
          "role: implement · took 2m"
          "model: started omp:m"
          "accept[]: 1/1 passed"]
         (why/report-lines old-events "impl-a-1111" prices))
      "a clean ungraded run has no cause"))

(deftest a-cause-is-named-only-when-it-went-badly
  (let [cause (fn [events]
                (let [line (last (why/report-lines events "impl-a-1111" prices))]
                  (when (str/starts-with? line "Likely cause: ") line)))
        begun (first old-events)
        failed (assoc-in old-events [1 "checks"] [0 2])
        event (fn [kind & {:as more}] (merge {"event" kind "name" "impl-a-1111" "at" 60} more))]
    (is (= "Likely cause: accept[] failed: 0/2 passed" (cause failed)) "old reports have only checks")
    (is (nil? (cause (conj failed (event "grade" "grade" "pass" "quality" "good")))))
    (is (= "Likely cause: unclear" (cause (conj old-events (event "grade" "grade" "partial")))))
    (is (nil? (cause [begun])) "still at work")
    (is (= "Likely cause: failure stalled: no report after 60s idle"
           (cause [begun (event "failure" "kind" "stalled" "text" "no report after 60s idle")
                   (event "exit" "code" "killed" "text" "exit killed without report")]))
        "the failure says more than the kill after it")
    (is (= "Likely cause: exit: exit 129 without report"
           (cause [begun (event "exit" "code" 129 "text" "exit 129 without report")])))
    (is (nil? (cause (conj old-events (event "exit" "code" 0)))) "an exit after the report is normal")))

(deftest a-full-run-tells-the-whole-story
  (let [lines (why/report-lines full-events "impl-b-2222" prices)
        out (str/join "\n" lines)]
    (doseq [wanted ["result: ok (partial) · cause incomplete · part spec · by orchestrator"
                    "why: missed a case"
                    "task: Fix the parser"
                    "role: implement · effort high · took 10m"
                    "model: started omp:vendor/m · served vendor/m (6), vendor/n (4)"
                    "kits: debunk@abc123"
                    "skill own/debunk: 5000 chars, read 3000"
                    "skill own/other: 100 chars, unread"
                    "checks: first stop 0/2 · last 1/2"
                    "bounces: 2 - refs:a:1"
                    "waived: prose:x"
                    "open: refs:b:2"
                    "not run: proof"
                    "accept[]: 1/2 passed"
                    "  failed: bb test"
                    "scope out: 1 - x.md"
                    "calls: total 40 · failed 3 · repeated 2 · permission waits 1"
                    "tokens: 8.0k total · 4.0k after the first stop (50%)"
                    "tokens by phase: before plan 1.0k, Build 4.0k, Verify 3.0k"
                    "cost: $0.01"
                    "quota used (omp): 5h 10.0%"
                    "change: 2 files, 50 lines added (10 in tests)"
                    "kept: 40 of 50 lines (80%)"
                    "follow-ups: 1"
                    "  - also handle empty input"
                    "report: /x/report.md"]]
      (is (str/includes? out wanted)))
    (is (not (str/includes? out "quick")) "the newest run of a name")
    (is (= "Likely cause: accept[] failed: bb test" (last lines)))))

(deftest output-stays-within-its-bounds
  (let [long-list (vec (for [i (range 200)] (str "refs:some/long/path/" i ".clj:1")))
        events (-> full-events
                   (assoc-in [1 "task"] (apply str (repeat 400 "t ")))
                   (assoc-in [1 "kit_skills"] (into {} (for [i (range 100)] [(str "own/s" i) 1])))
                   (assoc-in [5 "kit_result" "open"] long-list))
        lines (why/report-lines events "impl-b-2222" prices)]
    (is (>= 45 (count lines)))
    (is (every? #(>= 120 (count %)) lines))
    (is (str/includes?
         (str/join "\n" (why/report-lines (assoc-in full-events [5 "kit_result" "open"] (vec (repeat 10 "x")))
                                          "impl-b-2222" prices))
         "(+2 more)"))
    (is (str/starts-with? (last lines) "Likely cause: "))))

(deftest causes-follow-their-order
  (let [report-without (fn [& paths]
                         (reduce (fn [events path]
                                   (update events 5 #(if (next path)
                                                       (update-in % (butlast path) dissoc (last path))
                                                       (dissoc % (first path)))))
                                 full-events paths))
        cause #(last (why/report-lines % "impl-b-2222" prices))
        cause-with-work (fn [work]
                          (cause (assoc-in (report-without ["acceptance"] ["kit_result" "open"] ["tokens"])
                                           [5 "work"] work)))]
    (is (str/includes? (cause (report-without ["acceptance" "passed"] ["acceptance" "total"])) "kit checks still open"))
    (is (str/includes? (cause (report-without ["acceptance" "total"] ["kit_result" "open"])) "model changed mid-run"))
    (is (str/includes? (cause (assoc-in (report-without ["acceptance" "total"] ["kit_result" "open"])
                                        [5 "work" "models" "vendor/m"] 16))
                       "skill own/other was never read")
        "a model with 80% of the requests has the run")
    (is (str/includes? (cause (report-without ["acceptance" "total"] ["kit_result" "open"] ["work" "models" "vendor/n"]))
                       "skill own/other was never read"))
    (is (str/includes? (cause (report-without ["acceptance" "total"] ["kit_result" "open"] ["work" "models" "vendor/n"]
                                              ["work" "skills"]))
                       "50% of the tokens came after the first stop"))
    (is (str/includes? (cause-with-work {"calls" 5 "failed" 5 "repeated" 0})
                       "many failed or repeated calls (5 failed, 0 repeated of 5)"))
    (is (str/includes? (cause-with-work {"calls" 5 "failed" 0 "repeated" 5})
                       "many failed or repeated calls (0 failed, 5 repeated of 5)"))
    (is (str/includes? (cause-with-work {"calls" 26 "failed" 5}) "Likely cause: unclear"))))

(deftest an-ambiguous-name-lists-the-matches
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context {"HOME" (str root) "XDG_STATE_HOME" (str (fs/path root "state"))} {:cwd (str root)})]
      (doseq [event (concat old-events full-events)]
        (state/append-jsonl! (state/history-path (:env ctx)) event))
      (let [code (atom nil)
            out (with-out-str (reset! code (ask/run-cli ["--why" "impl"] ctx)))]
        (is (= 1 @code))
        (is (= "several runs match 'impl':\n  impl-a-1111\n  impl-b-2222\n" out)))
      (testing "one match prints it"
        (is (str/starts-with? (with-out-str (ask/run-cli ["--why" "a-11"] ctx)) "impl-a-1111\n")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no run matches" (ask/run-cli ["--why" "zzz"] ctx))))))
