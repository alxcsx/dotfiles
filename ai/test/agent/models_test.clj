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
  (is (= "gemini-helium-low" (models/model-id "agy" "helium" "low")) "an explicit effort wins")
  (is (= ["high" "low" "low"] (map #(apply models/economy-effort %)
                                   [["agy" "helium"] ["agy" "neon"] ["claude" "sonnet"]]))))

(deftest prices-models-from-the-catalog
  (let [cost (fn [input output] {"cost" {"input" input "output" output}})
        catalog {"openai" {"models" {"gpt" (cost 2 10)}}
                 "google" {"models" {"gemini-4-neon" (cost 3 15)}}
                 "opencode" {"models" {"x-free" (cost 0 0)}}
                 "anthropic" {"models" {"claude-opus-5" (assoc (cost 5 25) "release_date" "2026-01-01")
                                        "claude-opus-5-6" (assoc (cost 4 20) "release_date" "2026-09-01")}}}]
    (is (= [4.0 6.0 0.0 8.0 0.0 nil]
           (map (fn [[agent model]] (models/blended (models/prices catalog agent model)))
                [["omp" "openai-codex/gpt"] ["agy" "neon"] ["opencode" "opencode/x-free"]
                 ["claude" "opus"] ["omp" "llamacpp/local-code"] ["agy" "claude"]])))))
