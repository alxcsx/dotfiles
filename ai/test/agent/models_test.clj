(ns agent.models-test
  (:require [agent.models :as models]
            [agent.spec :as spec]
            [babashka.fs :as fs]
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

(deftest unknown-models-are-rejected-only-by-a-readable-list
  (fs/with-temp-dir [root {}]
    (let [ctx {:env {"HOME" (str root)} :now-fn (constantly 100000) :which-fn identity}
          reads (atom 0)
          outs {"omp" "{\"models\":[{\"selector\":\"p/good\"},{\"selector\":\"llamacpp/local-code\"}]}"
                "agy" "Fetching available models...\ngemini-4-hydrogen-low\tHydrogen\n"
                "opencode" ""}
          unknown? (fn [agent model] (models/unknown? ctx agent model))]
      (with-redefs [spec/run (fn [_ [exe] & _] (swap! reads inc) {:exit 0 :out (outs exe)})]
        (is (not-any? #(apply unknown? %)
                      [["omp" "p/good"] ["omp" "p/good:high"] ["omp" "local-code"] ["omp" "fuzzy"] ["omp" ""]
                       ["agy" "hydrogen"] ["claude" "nope"] ["opencode" "opencode/any"]]))
        (is (= 3 @reads) "each list is cached; an empty one is not")
        (is (every? #(apply unknown? %) [["omp" "p/bad"] ["agy" "neon"] ["agy" "nope"]]))))))

(deftest agy-default-effort
  (is (= "gemini-4-hydrogen-medium" (models/model-id "agy" "hydrogen" "")))
  (is (= "gemini-helium-high" (models/model-id "agy" "helium" "")) "too weak at medium")
  (is (= "gemini-helium-low" (models/model-id "agy" "helium" "low")) "an explicit effort wins"))
