(ns ai.agents.models-test
  (:require [ai.agents.ask :as ask]
            [ai.agents.models :as models]
            [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]))
(deftest choices
  (let [roles {"a" {"agents" ["omp:github-copilot/x" "agy:hydrogen" "claude:opus"]}
               "b" {"agents" ["claude:opus" "opencode:opencode/free"]}}
        choices (models/choices roles ["github-copilot"])]
    (is (= [["claude" ["claude"]] ["claude:opus" ["claude" "--model" "opus"]] ["omp" ["omp"]]
            ["agy:hydrogen" ["agy" "--model" "gemini-4-hydrogen-medium"]]
            ["opencode:opencode/free" ["env" "OPENCODE_FLAGS=todo"
                                       "OPENCODE_CONFIG_CONTENT={\"model\":\"opencode/free\"}"
                                       "opencode" "--standalone"]]]
           (mapv (juxt #(get % "id") #(get % "argv")) choices)))
    (is (= ["default" "opus" "default" "hydrogen" "opencode/free"]
           (mapv #(get % "model") choices)))))
(deftest model-aliases-and-free-twin
  (is (= ["llamacpp/local-code" "gemini-4-neon-medium" "gemini-4-neon-low"
          "gemini-4-neon-xhigh" "gpt-oss-120b-medium" "gemini-helium-high"]
         (mapv (fn [[agent model effort]] (models/model-id agent model effort))
               [["omp" "local-code" ""] ["agy" "neon" ""] ["agy" "neon" "none"]
                ["agy" "neon" "xhigh"] ["agy" "gpt-oss" ""] ["agy" "helium" ""]])))
  (let [catalog {"opencode-go" {"models" {"paid" {"canonical_model_id" "same"}}}
                 "opencode" {"models" {"dep" {"canonical_model_id" "same" "status" "deprecated"
                                              "cost" {"input" 0 "output" 0}}
                                       "paid" {"canonical_model_id" "same" "cost" {"input" 1 "output" 0}}
                                       "free" {"canonical_model_id" "same" "cost" {"input" 0 "output" 0}}
                                       "other" {"canonical_model_id" "different"
                                                "cost" {"input" 0 "output" 0}}}}}]
    (is (= "opencode/free" (models/free-twin catalog "opencode-go/paid")))
    (is (nil? (models/free-twin catalog nil)))
    (is (nil? (models/free-twin catalog "opencode-go/missing")))))
(deftest unknown-models-refresh-a-stale-list-and-cli-refuses-them
  (fs/with-temp-dir [root {}]
    (let [bin (str (fs/create-dirs (fs/path root "bin")))
          now (atom 100299)
          ctx (ask/context {"HOME" (str root) "HC_TERMINAL_ID" "parent"} {:bin-dir bin :hc "hc" :now-fn #(deref now) :which-fn identity})
          cache (fs/path (state/agents-dir (:env ctx)) "models" "omp.json")
          unknown? (partial models/unknown? ctx)
          responses {[(str bin "/agent-quota")] {:exit 0 :out "llamacpp ok local"}
                     ["hc" "get" "parent" "--json"] {:exit 0 :out "{}"}
                     ["hc" "ls" "--json" "--label" "ask=1"] {:exit 0 :out "{\"terminals\":[]}"}
                     ["omp" "models" "--json"]
                     {:exit 0 :out "{\"models\":[{\"selector\":\"p/new\"},{\"selector\":\"llamacpp/local-code\"}]}"}
                     ["agy" "models"] {:exit 0 :out "gemini-4-hydrogen-low\tHydrogen\n"}
                     ["opencode" "models" "--standalone"] {:exit 0 :out ""}}]
      (state/write-json! cache {"at" 100000 "ids" ["p/old" "llamacpp/local-code"]})
      (with-redefs [proc/run-process (fn [{:keys [cmd]} _] (get responses cmd))]
        (is (not-any? #(apply unknown? %)
                      [["omp" "p/old:high"] ["omp" "local-code"] ["omp" "fuzzy"]
                       ["claude" "alias"] ["agy" "hydrogen"] ["opencode" "opencode/any"]]))
        (is (unknown? "agy" "neon"))
        (is (unknown? "omp" "p/new") "recent list is authoritative")
        (swap! now inc)
        (is (not (unknown? "omp" "p/new")) "refresh after five minutes")
        (state/write-json! (spec/roles-path ctx) {})
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not offer the model 'local-typo'.*local-code"
                              (ask/run-cli ["omp:local-typo" "fix the typo"] ctx)))
        (is (= ["p/new" "llamacpp/local-code"] (get (state/read-json cache) "ids")))))))
(deftest helium-avoids-weak-effort-by-default-but-allows-an-explicit-override
  (is (= ["gemini-helium-high" "gemini-helium-high" "gemini-helium-low" "high" "low" "low"]
         (concat (map #(models/model-id "agy" "helium" %) ["" (models/economy-effort "agy" "helium") "low"])
                 (map #(apply models/economy-effort %) [["agy" "helium"] ["agy" "neon"] ["claude" "sonnet"]])))))
(deftest prices-models-from-the-catalog
  (let [cost (fn [input output] {"cost" {"input" input "output" output}})
        catalog {"openai" {"models" {"gpt" (cost 2 10)}}
                 "google" {"models" {"gemini-4-neon" (cost 3 15)}} "opencode" {"models" {"x-free" (cost 0 0)}}
                 "anthropic" {"models" {"claude-opus-5" (assoc (cost 5 25) "release_date" "2026-01-01")
                                        "claude-opus-5-6" (assoc (cost 4 20) "release_date" "2026-09-01")}}}]
    (is (= [4.0 6.0 0.0 8.0 0.0 nil]
           (map (fn [[agent model]] (models/blended (models/prices catalog agent model)))
                [["omp" "openai-codex/gpt"] ["agy" "neon"] ["opencode" "opencode/x-free"]
                 ["claude" "opus"] ["omp" "llamacpp/local-code"] ["agy" "claude"]])))))