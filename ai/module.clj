(ns ai
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.system :as system]))

(declare read-json-map)

(defn deep-merge-patch
  "RFC 7396 JSON Merge Patch: recursively merge maps, replacing non-maps and vectors,
   and removing keys whose patch value is nil."
  [target patch]
  (if (map? patch)
    (reduce-kv (fn [m k v]
                 (if (nil? v)
                   (dissoc m k)
                   (assoc m k (if (map? v)
                                (deep-merge-patch (let [cur (get m k)] (if (map? cur) cur {})) v)
                                v))))
               (if (map? target) target {})
               patch)
    patch))

(defn merged-json-state
  "Compute {:before map :after map} for merging module rel-path (and optional host overlay) into dest."
  [{:keys [module-dir] :as ctx} rel-path dest]
  (let [before (read-json-map dest)
        base (read-json-map (fs/path module-dir rel-path))
        overlay-path (system/host-file ctx module-dir rel-path)
        after (cond-> (deep-merge-patch before base)
                overlay-path (deep-merge-patch (read-json-map overlay-path)))]
    {:before before :after after}))

(defn merge-json-step
  "Return a step that deep-merges rel-path (and optional host overlay) into dest."
  [_ctx desc rel-path dest]
  {:desc desc
   :skip-if (fn [run-ctx]
              (let [{:keys [before after]} (merged-json-state run-ctx rel-path dest)]
                (= before after)))
   :fn (fn [run-ctx]
         (let [{:keys [before after]} (merged-json-state run-ctx rel-path dest)]
           (when (not= before after)
             (fs/create-dirs (fs/parent dest))
             (spit (str dest) (str (json/generate-string after {:pretty true}) "\n")))))})

(defn- read-json-map [path]
  (if (and path (fs/regular-file? path))
    (let [parsed (json/parse-string (slurp (str path)))]
      (if (map? parsed) parsed {}))
    {}))

(defn- install-claude-plugins! [ctx settings-path]
  (when (exec/which "claude")
    (exec/run-command! ctx ["claude" "plugin" "marketplace" "update"] {:err :discard})
    (let [{:keys [out]} @(proc/process {:cmd ["claude" "plugin" "list"] :out :string :err :discard})
          installed (or out "")
          plugins (keys (get (read-json-map settings-path) "enabledPlugins"))]
      (reduce (fn [_ plugin]
                (if (str/includes? installed plugin)
                  (do (exec/run-command! ctx ["claude" "plugin" "update" plugin] {:err :discard}) 0)
                  (let [exit (exec/run-command! ctx ["claude" "plugin" "install" plugin] {})]
                    (if (zero? exit) 0 (reduced exit)))))
              0 plugins))))

(defn- tty? []
  (some? (System/console)))

(defn- omp-logged-in? []
  (let [{:keys [exit out]} @(proc/process {:cmd ["omp" "models" "find" "deepseek-v4-pro"]
                                           :out :string :err :discard})]
    (and (zero? exit) (str/includes? (or out "") "deepseek-v4-pro"))))

(defn- agy-logged-in? []
  (and (boolean (exec/which "agy"))
       (zero? (:exit @(proc/process {:cmd ["agy" "models"] :out :discard :err :discard})))))

(defn- omp-has-account? [provider]
  (let [{:keys [exit out]} @(proc/process {:cmd ["omp" "usage" "--json"] :out :string :err :discard})]
    (when (zero? exit)
      (try
        (let [data (json/parse-string out)]
          (boolean (some #(= provider (get % "provider")) (get data "reports"))))
        (catch Exception _ false)))))

(def ^:private herdr-app-files
  ["mods/agents-tabs/mod.json"
   "mods/agents-tabs/main.js"
   "mods/agents-tabs/foot-left.svg"
   "mods/agents-tabs/foot-right.svg"
   "mods/agents-tabs/preview.svg"
   "mods/agents-tabs/board.svg"
   "mods/agents-tabs/status.svg"
   "mods/agents-tabs/extensions.svg"
   "mods/agent-ext/mod.json"
   "mods/agent-ext/main.js"
   "mods/agent-board/mod.json"
   "mods/agent-board/main.js"
   "mods/agents-strip/mod.json"
   "mods/agents-strip/main.js"
   "mods/machine-stats/mod.json"
   "mods/machine-stats/main.js"
   "themes/gruber-darker.json"
   "layouts/agents.json"])

(def ^:private bin-scripts
  ["omp" "omp-ui" "ask" "agent-gate" "agent-context" "agent-ext"
   "agent-board" "agent-quota" "agent-analytics" "privileged-request"
   "mcp-chrome-devtools" "agents-index"])

{:depends [{:to "dev" :kind :hard}
           {:to "zsh" :kind :order-only}]
 :os []
 :requires (fn [ctx]
             (vec
              (concat
               (pkg/require-pkgs ctx
                                 "arch:aur:claude-code"
                                 "macos:cask:claude-code"
                                 "arch:aur:cc-switch"
                                 "macos:cask:cc-switch")
               (map #(pkg/mise-install-step % "latest")
                    ["ast-grep" "hyperfine" "yq"
                     "github:Wilfred/difftastic"
                     "github:duckdb/duckdb"
                     "github:boyter/scc"])
               (map pkg/uv-tool-step ["pgcli" "sqlfluff" "check-jsonschema"])
               (pkg/require-pkgs ctx "jq" "arch:bubblewrap" "arch:chromium")
               [(pkg/uv-tool-step "gdtoolkit==4.*")])))
 :install (fn [{:keys [dirs module-dir] :as ctx}]
            (let [home (:home dirs)
                  config (:config dirs)
                  bin (:bin dirs)
                  data (:data dirs)
                  omp-home (fs/path home ".omp" "agent")
                  omp-bin-dir (str (fs/path data "omp" "bin"))
                  claude-home (or (not-empty (os/env ctx "CLAUDE_CONFIG_DIR"))
                                  (str (fs/path config "claude")))
                  herdr-app-dir (or (not-empty (os/env ctx "HERDR_APP_HOME"))
                                    (str (fs/path config "herdr-app")))
                  opencode-home (fs/path config "opencode")
                  codex-home (or (not-empty (os/env ctx "CODEX_HOME"))
                                 (str (fs/path home ".codex")))
                  copilot-dir (fs/path data "copilot")
                  agents-md (fs/path module-dir "agents" "AGENTS.md")
                  opencode-src (fs/path home ".opencode" "bin" "opencode")
                  opencode-dest (fs/path bin "opencode")]
              (vec
               (concat
                [(pkg/install-or-update
                  ctx
                  {:label "omp"
                   :installed? (fn [_] (fs/executable? (fs/path omp-bin-dir "omp")))
                   :update-fn (fn [run-ctx]
                                (let [path (get-in proc/*defaults* [:env "PATH"] (System/getenv "PATH"))]
                                  (exec/run-command! run-ctx [(str (fs/path omp-bin-dir "omp")) "update"]
                                                     {:extra-env {"PATH" (str omp-bin-dir ":" path)}})))
                   :remote-script? true
                   :install-cmd ["https://omp.sh/install"]
                   :extra-env {"PI_INSTALL_DIR" omp-bin-dir}})
                 (pkg/install-or-update
                  ctx
                  {:label "opencode"
                   :installed? (fn [_] (boolean (or (exec/which "opencode") (fs/executable? opencode-src))))
                   :update-fn (fn [run-ctx]
                                (let [bin-path (or (some-> (exec/which "opencode") str) (str opencode-src))]
                                  (exec/run-command! run-ctx [bin-path "upgrade"] {})
                                  0))
                   :remote-script? true
                   :install-cmd ["https://opencode.ai/install"]})
                 (link/ensure-dir bin)
                 {:desc "Symlink opencode to bin"
                  :run-if (fn [_] (and (fs/executable? opencode-src) (not (fs/exists? opencode-dest))))
                  :cmd ["ln" "-s" (str opencode-src) (str opencode-dest)]}
                 (pkg/install-or-update
                  ctx
                  {:label "herdr TUI"
                   :installed? (fn [_] (boolean (exec/which "herdr")))
                   :update-cmd ["herdr" "update"]
                   :remote-script? true
                   :install-cmd ["https://herdr.dev/install.sh"]
                   :extra-env {"HERDR_INSTALL_DIR" (str bin)}})
                 (pkg/install-or-update
                  ctx
                  {:label "herdr-core (hc)"
                   :installed? (fn [_] (boolean (exec/which "hc")))
                   :update-cmd ["hc" "update"]
                   :remote-script? true
                   :install-cmd ["https://releases.herdr.dev/core/install.sh"]
                   :extra-env {"HC_INSTALL_DIR" (str bin)}})
                 (pkg/install-or-update
                  ctx
                  {:label "Herdr app (GUI)"
                   :remote-script? true
                   :install-cmd ["https://releases.herdr.dev/app/install.sh"]})]

                (apply link/link-files (fs/path module-dir "herdr-app") herdr-app-dir herdr-app-files)
                [(merge-json-step ctx "Merge Herdr app settings"
                                  "herdr-app/settings.json" (fs/path herdr-app-dir "settings.json"))
                 (merge-json-step ctx "Merge Herdr app keybindings"
                                  "herdr-app/keys.json" (fs/path herdr-app-dir "keys.json"))]

                (link/link-files module-dir omp-home
                                 "mcp.json"
                                 "omp/config.yml=config.yml"
                                 "omp/models.yml=models.yml"
                                 "omp/extensions/agent-gate.ts=extensions/agent-gate.ts"
                                 "omp/extensions/agent-context.ts=extensions/agent-context.ts")
                (link/link-file {:desc "Link agent rules for omp"}
                                agents-md (fs/path omp-home "AGENTS.md"))

                [(link/ensure-dir (fs/path home ".gemini" "config"))]
                (link/link-file {:desc "Link agent rules for agy"}
                                agents-md (fs/path home ".gemini" "GEMINI.md"))
                [(merge-json-step ctx "Merge Antigravity permission gate hook"
                                  "agy/hooks.json" (fs/path home ".gemini" "config" "hooks.json"))
                 (merge-json-step ctx "Merge Antigravity CLI settings"
                                  "agy/settings.json" (fs/path home ".gemini" "antigravity-cli" "settings.json"))

                 (link/ensure-dir (fs/path claude-home "agents"))
                 (merge-json-step ctx "Merge Claude Code settings"
                                  "claude/settings.json" (fs/path claude-home "settings.json"))]
                (link/link-file {:desc "Link agent rules for Claude Code"}
                                agents-md (fs/path claude-home "CLAUDE.md"))
                (link/link-files (fs/path module-dir "claude" "agents") (fs/path claude-home "agents")
                                 "reviewer.md")

                [{:desc "Install Claude Code plugins"
                  :fn (fn [run-ctx]
                        (install-claude-plugins! run-ctx (fs/path module-dir "claude" "settings.json")))}
                 {:desc "Install Herdr omp integration"
                  :skip-if (fn [_] (fs/regular-file? (fs/path omp-home "extensions" "herdr-omp-agent-state.ts")))
                  :cmd ["env" "-u" "PI_CODING_AGENT_DIR" "herdr" "integration" "install" "omp"]}
                 {:desc "Install Herdr antigravity-cli integration"
                  :skip-if (fn [_] (fs/regular-file? (fs/path home ".gemini" "config" "hooks" "herdr-agent-state.sh")))
                  :cmd ["herdr" "integration" "install" "antigravity-cli"]}
                 {:desc "Install Herdr Claude Code integration"
                  :skip-if (fn [_] (fs/regular-file? (fs/path claude-home "hooks" "herdr-agent-state.sh")))
                  :cmd ["env" (str "CLAUDE_CONFIG_DIR=" claude-home) "herdr" "integration" "install" "claude"]}

                 (link/ensure-dir (fs/path opencode-home "plugins"))]
                (link/link-file {:desc "Link agent rules for OpenCode"}
                                agents-md (fs/path opencode-home "AGENTS.md"))
                (link/link-file {:desc "Link agent-gate plugin for OpenCode"}
                                (fs/path module-dir "opencode" "plugins" "agent-gate.ts")
                                (fs/path opencode-home "plugins" "agent-gate.ts"))
                [{:desc "Install Herdr OpenCode integration"
                  :skip-if (fn [_] (fs/regular-file? (fs/path opencode-home "plugins" "herdr-agent-state.js")))
                  :cmd ["herdr" "integration" "install" "opencode"]}]
                (link/link-shell-module ctx "ai" module-dir)

                (apply link/link-files (fs/path module-dir "bin") bin bin-scripts)

                [(link/remove-stale-links
                  (fs/path bin "quota")
                  (fs/path bin "codex-quota.py")
                  (fs/path bin "orch")
                  (fs/path bin "ask-gate-ui")
                  (fs/path herdr-app-dir "mods" "agent-gate" "mod.json")
                  (fs/path herdr-app-dir "mods" "agent-gate" "main.js")
                  (fs/path codex-home "AGENTS.md")
                  (fs/path codex-home "hooks.json")
                  (fs/path codex-home "rules" "internal.rules")
                  (fs/path copilot-dir "copilot-instructions.md")
                  (fs/path copilot-dir "hooks" "agent-gate.json"))
                 (link/remove-link-if (fs/path bin "quota"))
                 (link/remove-link-if (fs/path bin "dev-orch"))

                 {:desc "Log in to OpenCode Go (omp)"
                  :interactive true
                  :run-if (fn [_] (and (tty?) (not (omp-logged-in?))))
                  :cmd ["omp" "login" "opencode-go"]}
                 {:desc "Sign in to Antigravity CLI (agy), then run /exit"
                  :interactive true
                  :run-if (fn [_] (and (tty?) (boolean (exec/which "agy")) (not (agy-logged-in?))))
                  :cmd ["agy"]}
                 {:desc "Log in to openai-codex (omp)"
                  :interactive true
                  :run-if (fn [_] (and (tty?) (not (omp-has-account? "openai-codex"))))
                  :cmd ["omp" "login" "openai-codex"]}
                 {:desc "Log in to github-copilot (omp)"
                  :interactive true
                  :run-if (fn [_] (and (tty?) (not (omp-has-account? "github-copilot"))))
                  :cmd ["omp" "login" "github-copilot"]}]))))}
