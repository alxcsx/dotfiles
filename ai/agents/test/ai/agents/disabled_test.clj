(ns ai.agents.disabled-test
  "Disabling a provider affects both the launch router and omp configuration."
  (:require [ai.agents.disabled :as disabled]
            [ai.agents.spawn :as spawn]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.test :refer [deftest is]]))

(declare fixture!)

(def ^:private ai-dir
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*)))))))

(deftest committed-omp-config-is-in-sync
  (fs/with-temp-dir [root {}]
    (doseq [dir ["bin" "config" "omp"]] (fs/create-dirs (fs/path root dir)))
    (fs/copy (state/config-file {} ai-dir "roles.json") (fs/path root "config" "roles.json"))
    (doseq [file ["config/disabled.json" "omp/config.yml"]]
      (fs/copy (fs/path ai-dir file) (fs/path root file)))
    (disabled/sync! (str (fs/path root "bin")))
    (is (= (slurp (str (fs/path ai-dir "omp/config.yml")))
           (slurp (str (fs/path root "omp/config.yml"))))
        "sync the tracked omp config after changing roles")))

(deftest matches-agent-provider-model-and-pair
  (doseq [id ["omp" "github-copilot" "github-copilot/mai" "omp:github-copilot/mai"]]
    (is (disabled/disabled? [id] "omp" "github-copilot/mai")))
  (is (not (disabled/disabled? ["github-copilot" "agy:neon"] "agy" "hydrogen"))))

(deftest toggling-updates-omp-and-routing
  (fs/with-temp-dir [root {}]
    (let [{:keys [bin config]} (fixture! root)
          ctx {:bin-dir bin :env {"HOME" (str root)} :now-fn (constantly 1000) :which-fn (constantly "/bin/agent")}
          rows {"copilot" "ok" "omp" "ok"}
          pick #(spawn/pick ctx % rows)
          summary #(let [c (yaml/parse-string (slurp config))]
                     [(get-in c [:modelRoles :default]) (vec (get c :disabledProviders))])]
      (is (= ["omp" "omp" "github-copilot/mai"] (pick "omp")))
      (dotimes [_ 2] (disabled/set-disabled! bin "copilot" true))
      (is (= ["opencode-go/flash" ["github-copilot"]] (summary)))
      (is (disabled/pool-disabled? (disabled/entries bin) "copilot"))
      (is (= ["quick" "omp" "opencode-go/flash"] (pick "quick")))
      (is (= ["omp" "omp" "opencode-go/flash"] (pick "omp")))
      (is (thrown? clojure.lang.ExceptionInfo (pick "omp:github-copilot/mai")))
      (is (thrown? clojure.lang.ExceptionInfo (disabled/set-disabled! bin "copliot" true)))
      (disabled/set-disabled! bin "copilot" false)
      (is (= ["github-copilot/mai" []] (summary)))
      (is (= ["omp" "omp" "github-copilot/mai"] (pick "omp"))))))

(defn- fixture! [root]
  (let [config (str (fs/path root "omp" "config.yml"))
        original (str "modelRoles:\n  default: github-copilot/mai\n"
                      "enabledProviders:\n  - opencode-go\n  - github-copilot\n"
                      "retry:\n  fallbackChains:\n    default:\n      - opencode-go/flash:max\n")]
    (doseq [dir ["bin" "config" "omp"]] (fs/create-dirs (fs/path root dir)))
    (spit config original)
    (spit (str (fs/path root "config" "roles.json"))
          (str "{\"quick\":{\"agents\":[\"omp:github-copilot/mai\",\"omp:opencode-go/flash\"]},"
               "\"implement\":{\"agents\":[\"omp:github-copilot/mai\",\"omp:opencode-go/flash\"]}}"))
    {:bin (str (fs/path root "bin")) :config config}))
