(ns ai.agents.board-test
  (:require [ai.agents.board :as board]
            [ai.agents.proc :as proc]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))
(deftest board-shows-only-local-delegations-but-includes-nondelegated-blockers
  (fs/with-temp-dir [root {}]
    (let [ctx (board/context {"HOME" (str root) "AGENT_GATE_HC" "hc"})
          child {"address" "child" "labels" {"ask" "1" "agent" "omp" "model" "omp:opus"}
                 "state" "idle" "status" {"state" "working"}}
          parent {"address" "parent" "labels" {"where" "repo"} "status" {"state" "blocked" "kind" "question" "msg" "Which branch?"}}]
      (with-redefs [proc/run-capture
                    (fn [{:keys [cmd]} _]
                      {:exit 0 :out (json/generate-string
                                     (case cmd
                                       ["hc" "ls" "--json"] {"terminals" (mapv #(hash-map "address" %)
                                                                               ["child" "parent" "remote/child"])}
                                       ["hc" "get" "child" "--json"] child
                                       ["hc" "get" "parent" "--json"] parent
                                       ["hc" "get" "remote/child" "--json"] (assoc child "address" "remote/child")))})]
        (let [snapshot (board/snapshot ctx)]
          (is (= [["child" "omp:opus" "working"]] (mapv #(mapv % ["name" "model" "state"]) (get snapshot "tasks"))))
          (is (= [{"address" "parent" "name" "repo" "kind" "question" "message" "Which branch?"}]
                 (get snapshot "waiting"))))))))
