(ns agent.disabled-test
  (:require [agent.disabled :as disabled]
            [agent.spawn :as spawn]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare fixture!)

(deftest matches-agent-provider-model-and-pair
  (doseq [id ["omp" "github-copilot" "github-copilot/mai" "omp:github-copilot/mai"]]
    (is (disabled/disabled? [id] "omp" "github-copilot/mai")))
  (is (not (disabled/disabled? ["github-copilot" "agy:neon"] "agy" "hydrogen"))))

(deftest toggling-updates-omp-and-routing
  (fs/with-temp-dir [root {}]
    (let [{:keys [bin config original]} (fixture! root)
          ctx {:bin-dir bin :env {} :which-fn (constantly "/bin/agent")}
          rows {"copilot" "ok" "omp" "ok"}]
      (is (= ["omp" "omp" "github-copilot/mai"] (spawn/pick ctx "omp" rows)))
      (is (= ["github-copilot"] (disabled/set-disabled! bin "copilot" true)))
      (is (= ["github-copilot"] (disabled/set-disabled! bin "copilot" true)))
      (is (= (str original "disabledProviders:\n  - github-copilot\n") (slurp config)))
      (is (disabled/pool-disabled? (disabled/entries bin) "copilot"))
      (is (= ["quick" "omp" "opencode-go/flash"] (spawn/pick ctx "quick" rows)))
      (is (= ["omp" "omp" "opencode-go/flash"] (spawn/pick ctx "omp" rows)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disabled"
                            (spawn/pick ctx "omp:github-copilot/mai" rows)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown"
                            (disabled/set-disabled! bin "copliot" true)))
      (is (= [] (disabled/set-disabled! bin "copilot" false)))
      (is (str/ends-with? (slurp config) "disabledProviders: []\n")))))

(defn- fixture! [root]
  (let [config (str (fs/path root "omp" "config.yml"))
        original (str "modelRoles:\n  default: github-copilot/mai\n"
                      "enabledProviders:\n  - opencode-go\n  - github-copilot\n"
                      "retry:\n  fallbackChains:\n    default:\n      - opencode-go/flash:max\n")]
    (doseq [dir ["bin" "agents" "omp"]] (fs/create-dirs (fs/path root dir)))
    (spit config original)
    (spit (str (fs/path root "agents" "roles.json"))
          "{\"quick\":{\"agents\":[\"omp:github-copilot/mai\",\"omp:opencode-go/flash\"]}}")
    {:bin (str (fs/path root "bin")) :config config :original original}))
