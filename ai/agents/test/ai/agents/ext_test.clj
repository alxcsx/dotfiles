(ns ai.agents.ext-test
  (:require [ai.agents.ext :as ext]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare write-exec! ext-run enabled-values read-yaml)

(def ^:private repo (str (fs/canonicalize ".")))
(def ^:private launcher (str (fs/path repo "ai/agents/bin/agent-ext")))
(def ^:private filtered-key #"^(ASK_|AGENT_|HC_|OMP_|CLAUDE_|XDG_|GIT_)")
(def ^:private dropped-keys #{"OSTYPE" "SSH_TTY" "SSH_CONNECTION" "DISPLAY"
                              "WAYLAND_DISPLAY" "TMPDIR" "PWD"})

(deftest behavioral-toggle-and-overlay
  (fs/with-temp-dir [base {}]
    (let [root (str (fs/real-path base))
          config (str (fs/path root "repo/omp/config.yml"))
          settings (str (fs/path root "repo/claude/settings.json"))
          extension (fs/path root "omp/extensions/agent-gate.ts")
          existing "context-file:user:X.md"
          initial (str "a: 1\ndisabledExtensions:\n  - " existing "\n# keep\nb: 2\n")]
      (doseq [path [(fs/parent config) (fs/parent settings) (fs/parent extension) (fs/path root "tmp")]]
        (fs/create-dirs path))
      (spit config initial)
      (spit settings "{\"enabledPlugins\":{\"keep@m\":true}}\n")
      (spit (str (fs/path root "repo/mcp.json")) "{\"mcpServers\":{\"web\":{\"command\":\"x\"}}}\n")
      (spit (str extension) "")
      (write-exec! (fs/path root "bin/claude")
                   (str "#!/bin/sh\ncase \"$*\" in\n"
                        "  'plugin list --json') echo '[{\"id\":\"p@m\",\"enabled\":true},"
                        "{\"id\":\"bad@m\",\"enabled\":\"false\"}]';;\n"
                        "  'plugin disable p@m') exit 0;;\n"
                        "  *) exit 1;;\nesac\n"))
      (doseq [harness ["agy" "omp"]]
        (write-exec! (fs/path root "bin" harness) "#!/bin/sh\nexit 1\n"))
      (testing "locked controls do not alter the config or create an overlay"
        (doseq [args [["disable" "omp:extension-module:agent-gate"]
                      ["overlay" "extension-module:agent-gate"]]]
          (let [{:keys [exit err]} (apply ext-run root args)]
            (is (= 1 exit) (pr-str args))
            (is (str/includes? err "locked") err)))
        (is (= initial (slurp config)))
        (is (not (fs/exists? (fs/path root "state/agents/overlays")))))
      (testing "toggles preserve other disabled items and unrelated settings"
        (let [{:keys [exit out]} (ext-run root "disable" "omp:mcp:web")]
          (is (zero? exit))
          (is (= "disabled omp:mcp:web; applies to new sessions\n" out)))
        (is (= {"a" 1 "b" 2 "disabledExtensions" [existing "mcp:web"]} (read-yaml config)))
        (is (str/includes? (slurp config) "# keep"))
        (is (= {"omp:mcp:web" false "claude:plugin:bad@m" false}
               (select-keys (enabled-values root) ["omp:mcp:web" "claude:plugin:bad@m"])))
        (is (str/includes? (:out (ext-run root "list")) "omp:mcp:web"))
        (let [{:keys [exit out]} (ext-run root "enable" "omp:mcp:web")]
          (is (zero? exit))
          (is (= "enabled omp:mcp:web; applies to new sessions\n" out)))
        (is (= {"a" 1 "b" 2 "disabledExtensions" [existing]} (read-yaml config))))
      (testing "an overlay inherits disabled items without editing the source config"
        (let [before (slurp config)
              {:keys [exit out]} (ext-run root "overlay" "mcp:web")]
          (is (zero? exit))
          (is (= {"disabledExtensions" [existing "mcp:web"]} (read-yaml (str/trim out))))
          (is (= before (slurp config)))))
      (testing "toggles can append a missing list and then clear its last entry"
        (spit config "a: 1\n")
        (is (zero? (:exit (ext-run root "disable" "omp:mcp:web"))))
        (is (= {"a" 1 "disabledExtensions" ["mcp:web"]} (read-yaml config)))
        (is (zero? (:exit (ext-run root "enable" "omp:mcp:web"))))
        (is (= {"a" 1 "disabledExtensions" []} (read-yaml config))))
      (testing "an unsafe splice leaves the original file untouched"
        (let [original (str "a: 1\n\"disabledExtensions\": [\"" existing "\"]\n")]
          (spit config original)
          (let [{:keys [exit err]} (ext-run root "disable" "omp:mcp:web")]
            (is (= 1 exit))
            (is (str/includes? err "disabledExtensions") err))
          (is (= original (slurp config)))))
      (testing "a Claude toggle survives reinstall without dropping other plugins"
        (is (zero? (:exit (ext-run root "disable" "claude:plugin:p@m"))))
        (is (= {"enabledPlugins" {"keep@m" true "p@m" false}}
               (json/parse-string (slurp settings))))))))

(defn- base-env [root]
  (let [inherited (into {} (remove (fn [[k _]]
                                     (or (re-find filtered-key k)
                                         (contains? dropped-keys k)))
                                   (System/getenv)))]
    (merge inherited
           {"HOME" root
            "TMPDIR" (str (fs/path root "tmp"))
            "XDG_STATE_HOME" (str (fs/path root "state"))
            "XDG_CONFIG_HOME" (str (fs/path root "config"))
            "PATH" (str (fs/path root "bin") ":" (get inherited "PATH" ""))})))

(defn- write-exec! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content)
  (fs/set-posix-file-permissions path "rwxr-xr-x"))

(defn- ext-env [root]
  (merge (base-env root)
         {"AGENT_EXT_REPO" (str (fs/path root "repo"))
          "OMP_AGENT_DIR" (str (fs/path root "omp"))
          "CLAUDE_CONFIG_DIR" (str (fs/path root "claude-home"))}))

(defn- ext-run [root & args]
  (apply proc/shell {:dir root :env (ext-env root) :in :closed :out :string :err :string :continue true}
         launcher args))

(defn- enabled-values [root]
  (let [{:keys [exit out]} (ext-run root "list" "--json")]
    (is (zero? exit))
    (into {} (map (juxt #(get % "id") #(get % "enabled"))) (json/parse-string out))))

(defn- read-yaml [path]
  (yaml/parse-string (slurp path) :keywords false :allow-duplicate-keys false))

(deftest join-mcp-keeps-a-string-whole
  (is (= "abc" (#'ext/join-mcp "abc")))
  (is (= "a, b" (#'ext/join-mcp ["a" "b"]))))
