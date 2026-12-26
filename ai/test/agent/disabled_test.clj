(ns agent.disabled-test
  (:require [agent.disabled :as disabled]
            [agent.spawn :as spawn]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare fixture!)

(def ^:private ai-dir
  (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))

(deftest committed-omp-config-is-in-sync
  (fs/with-temp-dir [root {}]
    (doseq [dir ["bin" "agents" "omp"]] (fs/create-dirs (fs/path root dir)))
    (doseq [file ["agents/roles.json" "agents/disabled.json" "omp/config.yml"]]
      (fs/copy (fs/path ai-dir file) (fs/path root file)))
    (disabled/sync! (str (fs/path root "bin")))
    (is (= (slurp (str (fs/path ai-dir "omp/config.yml")))
           (slurp (str (fs/path root "omp/config.yml"))))
        "run `ask --sync` after editing agents/roles.json")))

(deftest matches-agent-provider-model-and-pair
  (doseq [id ["omp" "github-copilot" "github-copilot/mai" "omp:github-copilot/mai"]]
    (is (disabled/disabled? [id] "omp" "github-copilot/mai")))
  (is (not (disabled/disabled? ["github-copilot" "agy:neon"] "agy" "hydrogen"))))

(deftest toggling-updates-omp-and-routing
  (fs/with-temp-dir [root {}]
    (let [{:keys [bin config]} (fixture! root)
          ctx {:bin-dir bin :env {"HOME" (str root)} :now-fn (constantly 1000) :which-fn (constantly "/bin/agent")}
          rows {"copilot" "ok" "omp" "ok"}]
      (is (= ["omp" "omp" "github-copilot/mai"] (spawn/pick ctx "omp" rows)))
      (is (= ["github-copilot"] (disabled/set-disabled! bin "copilot" true)))
      (is (= ["github-copilot"] (disabled/set-disabled! bin "copilot" true)))
      (is (str/includes? (slurp config) "default: opencode-go/flash\n"))
      (is (str/ends-with? (slurp config) "disabledProviders:\n  - github-copilot\n"))
      (is (disabled/pool-disabled? (disabled/entries bin) "copilot"))
      (is (= ["quick" "omp" "opencode-go/flash"] (spawn/pick ctx "quick" rows)))
      (is (= ["omp" "omp" "opencode-go/flash"] (spawn/pick ctx "omp" rows)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disabled"
                            (spawn/pick ctx "omp:github-copilot/mai" rows)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown"
                            (disabled/set-disabled! bin "copliot" true)))
      (is (= [] (disabled/set-disabled! bin "copilot" false)))
      (is (str/ends-with? (slurp config) "disabledProviders: []\n"))
      (is (str/includes? (slurp config) "default: github-copilot/mai\n")))))

(defn- fixture! [root]
  (let [config (str (fs/path root "omp" "config.yml"))
        original (str "modelRoles:\n  default: github-copilot/mai\n"
                      "enabledProviders:\n  - opencode-go\n  - github-copilot\n"
                      "retry:\n  fallbackChains:\n    default:\n      - opencode-go/flash:max\n")]
    (doseq [dir ["bin" "agents" "omp"]] (fs/create-dirs (fs/path root dir)))
    (spit config original)
    (spit (str (fs/path root "agents" "roles.json"))
          (str "{\"quick\":{\"agents\":[\"omp:github-copilot/mai\",\"omp:opencode-go/flash\"]},"
               "\"implement\":{\"agents\":[\"omp:github-copilot/mai\",\"omp:opencode-go/flash\"]}}"))
    {:bin (str (fs/path root "bin")) :config config}))
