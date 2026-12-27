(ns agent.ranking-test
  (:require [agent.analytics :as analytics]
            [agent.analytics.ranking :as ranking]
            [clojure.test :refer [deftest is]]))

(defn- runs [model role grades]
  (mapcat (fn [i grade]
            (let [name (str model role i)]
              [{"event" "start" "name" name "role" role "model" model "at" 0}
               {"event" "report" "name" name "at" 60 "tokens" {"input" 1000000 "output" 500000}}
               {"event" "grade" "name" name "grade" grade}]))
          (range) grades))

(deftest ranks-models-by-graded-runs-across-roles
  (let [events (concat (runs "agy:big" "review" (repeat 20 "pass"))
                       (runs "agy:big" "implement" ["partial"])
                       (runs "agy:lucky" "implement" ["pass" "pass"])
                       (runs "agy:" "agy" ["pass"]))
        roles {"implement" {"when" "Write code" "agents" ["agy:new" "agy:lucky" "agy:big"] "expiring" ["agy:big"]}}
        models (get (analytics/analyze {"HOME" "/nonexistent"} (ranking/across-roles events)) "models")
        report (ranking/build roles ["agy:new"] (fn [_ model] ({"big" {"input" 2 "output" 6}} model)) models)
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
