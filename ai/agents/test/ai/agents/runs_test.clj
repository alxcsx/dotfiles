(ns ai.agents.runs-test
  (:require [ai.agents.runs :as runs]
            [clojure.test :refer [deftest is testing]]))

(deftest helper-behavior
  (testing "epoch"
    (is (= 1700000000 (runs/epoch 1700000000000)))
    (is (= -100000001 (runs/epoch -100000000001)))
    (is (nil? (runs/epoch true)))
    (is (nil? (runs/epoch false)))
    (is (nil? (runs/epoch "123"))))
  (testing "acceptance summaries"
    (let [structured (runs/acceptance-summary
                      {"acceptance" {"passed" 1 "total" 2
                                     "results" [{"index" 1 "status" "fail" "command" "c"}
                                                "skip"]}})]
      (is (= 1 (get structured "passed")))
      (is (= 2 (get structured "total")))
      (is (= [{"index" 1 "status" "fail" "command" "c"}]
             (mapv #(into {} %) (get structured "results")))))
    (is (nil? (runs/acceptance-summary {"acceptance" {"passed" true "total" 2}})))
    (let [checks (runs/acceptance-summary {"checks" [2 2]})]
      (is (= 2 (get checks "passed")))
      (is (= 2 (get checks "total")))
      (is (= [] (get checks "results"))))
    (let [checks (runs/acceptance-summary {"checks" {"passed" 1 "total" 2}})]
      (is (= 1 (get checks "passed")))
      (is (= 2 (get checks "total"))))
    (let [text (runs/acceptance-summary {"text" "CHECKS 3/4\nok"})]
      (is (= 3 (get text "passed")))
      (is (= 4 (get text "total"))))
    (is (nil? (runs/acceptance-summary {"text" "no checks"}))))
  (testing "name-only matching and live runs"
    (is (runs/name-match {"project" "p" "task" "t"} {"project" "p" "task" "t"}))
    (is (not (runs/name-match {} {"task" "t"})))
    (is (not (runs/name-match {"project" "p"} {"project" "q"})))
    (is (not (runs/name-match {"project_id" true} {"project_id" 1})))
    (is (= "omp:m" (runs/live-model {"agent" "omp" "model" "m"})))
    (is (= "x:y" (runs/live-model {"agent" "omp" "model" "x:y"})))
    (is (= "omp" (runs/live-model {"agent" "omp" "model" true})))
    (is (= "omp" (runs/live-model {"agent" "omp" "model" "  "})))
    (is (= 1700000000 (runs/live-started-at {"created_ms" 1700000000000})))
    (is (= 1700000000 (runs/live-started-at {"started_at" 1700000000})))
    (is (nil? (runs/live-started-at {"created_ms" true}))))
  (testing "only delegations are listed, with grades matched by name"
    (let [rows (runs/runs [{"event" "start" "run_id" "r1" "name" "a" "task" "do it" "at" 1}
                           {"event" "grade" "name" "a" "grade" "pass" "at" 2}
                           {"event" "gate" "name" "t9" "at" 3}]
                          [])]
      (is (= ["a"] (map #(get % "name") rows)))
      (is (= "pass" (get (first rows) "grade"))))))

(deftest rows-name-their-kits
  (let [[live old] (runs/runs [{"event" "start" "run_id" "r1" "name" "a" "task" "x" "kit" ["ui" "writer"] "at" 1}]
                              [{"address" "t2" "name" "b" "labels" {"run_id" "r2" "kit" "elixir"}}])]
    (is (= ["elixir" "ui,writer"] (map #(get % "kit") [live old])))))
