(ns agent.board-test
  (:require [agent.board :as board]
            [clojure.test :refer [deftest is testing]]))

(deftest helper-behavior
  (testing "tasks and waiting"
    (let [t (board/task {"address" "t1" "labels" {"agent" "omp" "model" "sonnet"}
                         "status" {"state" "working"}})]
      (is (= "omp:sonnet" (get t "model")))
      (is (= "t1" (get t "name")))
      (is (= "" (get t "role")))
      (is (= "working" (get t "state")))
      (is (= "" (get t "task"))))
    (is (= "omp:opus"
           (get (board/task {"address" "t2"
                             "labels" {"agent" "omp" "model" "omp:opus"}
                             "status" {}})
                "model")))
    (is (nil? (board/waiting {"status" {"state" "working"}})))
    (let [w (board/waiting {"address" "t1" "labels" {"where" "repo"}
                            "status" {"state" "blocked"}})]
      (is (= "repo" (get w "name")))
      (is (= "blocked" (get w "kind")))
      (is (= "" (get w "message")))))
  (testing "history limit"
    (let [entries [{"event" "a"} {"event" "b"} {"event" "c"}]]
      (is (= [{"event" "c"} {"event" "b"} {"event" "a"}]
             (board/history {} entries 0)))
      (is (= [{"event" "c"} {"event" "b"}]
             (board/history {} entries 2))))))
