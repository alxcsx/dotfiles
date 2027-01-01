(ns ai.agents.ranking-test
  (:require [ai.agents.analytics :as analytics]
            [ai.agents.analytics.ranking :as ranking]
            [clojure.test :refer [deftest is]]))
(declare runs)
(deftest ranks-models-by-graded-runs-across-roles
  (let [events (concat (runs "agy:big" "review" (repeat 20 "pass"))
                       (runs "agy:big" "implement" ["partial"])
                       (runs "agy:lucky" "implement" ["pass" "pass"])
                       (runs "agy:" "agy" ["pass"]))
        roles {"implement" {"when" "Write code" "agents" ["agy:new" "agy:lucky" "agy:big"] "expiring" ["agy:big"]}}
        report (ranking/build roles ["agy:new"] (fn [_ model] ({"big" {"input" 2 "output" 6}} model))
                              (get (analytics/analyze {"HOME" "/nonexistent"}
                                                      (ranking/across-roles events)) "models"))
        [big lucky fresh :as all] (get report "models")]
    (is (= ["agy:big" "agy:lucky" "agy:new"] (map #(get % "id") all)))
    (is (= [21 20 1 95.2] (map big ["graded" "pass" "partial" "quality_pct"])))
    (is (= [3.0 nil] (map #(get % "price") [big lucky])))
    (is (= [5.0 21] (map big ["cost_per_run" "token_runs"])))
    (is (= 100.0 (get lucky "quality_pct")))
    (is (nil? (get fresh "score")))
    (is (= [false true] (map #(get % "disabled") [big fresh])))
    (is (= ["implement"] (get big "roles")))
    (is (= ["agy:new" "agy:lucky" "agy:big"] (get-in report ["roles" 0 "agents"])))))
(deftest work-models-credit-grades-in-ranking
  (let [events (concat
                [{"event" "start" "name" "r1" "role" "implement" "model" "omp:starter" "at" 0}
                 {"event" "report" "name" "r1" "at" 10 "checks" [1 1]
                  "work" {"requests" 10 "calls" 20 "failed" 0 "repeated" 0 "result_chars" 100
                          "permission_waits" 0 "models" {"worker" 10}}}
                 {"event" "grade" "name" "r1" "grade" "pass"}
                 {"event" "start" "name" "r2" "role" "implement" "model" "omp:starter" "at" 20}
                 {"event" "report" "name" "r2" "at" 30 "checks" [1 1]
                  "work" {"requests" 10 "calls" 20 "failed" 0 "repeated" 0 "result_chars" 100
                          "permission_waits" 0 "models" {"worker" 5 "starter" 5}}}
                 {"event" "grade" "name" "r2" "grade" "fail"}]
                (mapcat (fn [[name grade share]]
                          [{"event" "start" "name" name "role" "review" "model" "omp:starter" "at" 40}
                           {"event" "report" "name" name "at" 50 "work" {"models" {"starter" 100}}}
                           {"event" "grade" "name" name "grade" grade}
                           {"event" "work" "name" name "work" {"models" {"worker" share "starter" (- 100 share)}}}])
                        [["r3" "pass" 80] ["r4" "fail" 79]]))
        roles {"implement" {"agents" ["omp:starter"]}}
        report (ranking/build roles [] (fn [_ _] nil)
                              (get (analytics/analyze {"HOME" "/nonexistent"}
                                                      (ranking/across-roles events)) "models"))
        [worker starter] (get report "models")]
    (is (= ["omp:worker" "omp:starter"] (map #(get % "id") [worker starter])))
    (is (= [2 2 100.0] (mapv #(get worker %) ["graded" "pass" "quality_pct"])))
    (is (= [0 nil] (mapv #(get starter %) ["graded" "quality_pct"]))
        "split and sub-80% corrected work do not credit grades to the starting model")))
(deftest lists-every-kit-best-graded-first
  (let [config {"new" {"skills" ["own/fresh"] "checks" ["refs"]}
                "ui" {"skills" ["a/b/skills/design"] "checks" []}}
        rows [{"kit" "ui" "runs" 3 "grades" {"pass" 1 "partial" 1} "pass_pct" 50.0 "passed" 1 "checked" 2}
              {"kit" "removed" "runs" 9 "grades" {"pass" 9}}]
        [ui fresh :as all] (ranking/kits config rows)]
    (is (= ["ui" "new"] (map #(get % "name") all)))
    (is (= [["design"] 3 2 1 1 0] (map ui ["skills" "runs" "graded" "pass" "partial" "fail"])))
    (is (= [["fresh"] 0 0 nil] (map fresh ["skills" "runs" "graded" "score"])))))
(defn- runs [model role grades]
  (mapcat (fn [i grade]
            (let [name (str model role i)]
              [{"event" "start" "name" name "role" role "model" model "at" 0}
               {"event" "report" "name" name "at" 60 "tokens" {"input" 1000000 "output" 500000}}
               {"event" "grade" "name" name "grade" grade}]))
          (range) grades))
