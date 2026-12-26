(ns agent.models-test
  (:require [agent.models :as models]
            [clojure.test :refer [deftest is]]))

(deftest choices
  (let [roles {"a" {"agents" ["omp:github-copilot/x" "agy:hydrogen" "claude:opus"]}
               "b" {"agents" ["claude:opus" "opencode:opencode/free"]}}]
    (is (= [["claude" ["claude"]]
            ["claude:opus" ["claude" "--model" "opus"]]
            ["omp" ["omp"]]
            ["agy:hydrogen" ["agy" "--model" "gemini-4-hydrogen-medium"]]
            ["opencode:opencode/free" ["env" "OPENCODE_FLAGS=todo"
                                        "OPENCODE_CONFIG_CONTENT={\"model\":\"opencode/free\"}"
                                        "opencode" "--standalone"]]]
           (map (juxt #(get % "id") #(get % "argv"))
                (models/choices roles ["github-copilot"]))))))
