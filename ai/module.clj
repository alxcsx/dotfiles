(dot.module/defmodule ai
  {:needs [dev]
   :after [zsh]
   :require [[babashka.fs :as fs]
             [babashka.process :as proc]
             [cheshire.core :as json]
             [clojure.string :as str]
             [dot.exec :as exec]
             [dot.link :as link]
             [dot.os :as os]
             [dot.pkg :as pkg]
             [dot.system :as system]]})

(declare merge-json-step install-claude-plugins! omp-logged-in? agy-logged-in? omp-has-account?
         tty? herdr-app-files bin-scripts
         omp-installed? update-omp! opencode-installed? update-opencode!
         herdr-installed? hc-installed? agy-installed?)

(requires
  (packages "arch:aur:claude-code" "macos:cask:claude-code"
            "arch:aur:cc-switch" "macos:cask:cc-switch")
  (mise "ast-grep")
  (mise "hyperfine")
  (mise "yq")
  (mise "github:Wilfred/difftastic")
  (mise "github:duckdb/duckdb")
  (mise "github:boyter/scc")
  (uv "pgcli" "sqlfluff" "check-jsonschema")
  (packages "jq" "arch:bubblewrap" "arch:socat" "arch:chromium")
  (uv "gdtoolkit==4.*"))

(install
  (let [omp-home (home ".omp" "agent")
        omp-bin-dir (str (data "omp" "bin"))
        claude-home (or (not-empty (os/env (ctx) "CLAUDE_CONFIG_DIR"))
                        (str (config "claude")))
        herdr-app-dir (or (not-empty (os/env (ctx) "HERDR_APP_HOME"))
                          (str (config "herdr-app")))
        opencode-home (config "opencode")
        codex-home (or (not-empty (os/env (ctx) "CODEX_HOME"))
                       (str (home ".codex")))
        copilot-dir (data "copilot")
        disabled (set (json/parse-string (slurp (str (here "agents" "disabled.json")))))
        agents-md (here "agents" "AGENTS.md")
        opencode-src (home ".opencode" "bin" "opencode")
        opencode-dest (bin "opencode")]
    [(pkg/install-or-update
      (ctx)
      {:label "omp"
       :installed? omp-installed?
       :update-fn update-omp!
       :remote-script? true
       :install-cmd ["https://omp.sh/install"]
       :extra-env {"PI_INSTALL_DIR" omp-bin-dir}})
     (pkg/install-or-update
      (ctx)
      {:label "opencode"
       :installed? opencode-installed?
       :update-fn update-opencode!
       :remote-script? true
       ;; ZDOTDIR/.zshrc links into this repo; the bin symlink below puts opencode on PATH.
       :install-cmd ["https://opencode.ai/install" "--no-modify-path"]})
     (mkdir (bin))
     ;; Copies the package manager owns are updated with the system.
     (step "Update Claude Code"
       :when (fs/executable? (bin "claude"))
       (sh (bin "claude") "update"))
     (pkg/install-or-update
      (ctx)
      {:label "Antigravity CLI (agy)"
       :installed? agy-installed?
       :update-cmd [(str (bin "agy")) "update"]
       :remote-script? true
       :install-cmd ["https://antigravity.google/cli/install.sh" "--dir" (str (bin))]})
     (step "Symlink opencode to bin"
       :when (and (fs/executable? opencode-src) (not (fs/exists? opencode-dest)))
       (sh "ln" "-s" opencode-src opencode-dest))
     (pkg/install-or-update
      (ctx)
      {:label "herdr TUI"
       :installed? herdr-installed?
       :update-cmd ["herdr" "update"]
       :remote-script? true
       :install-cmd ["https://herdr.dev/install.sh"]
       :extra-env {"HERDR_INSTALL_DIR" (str (bin))}})
     (pkg/install-or-update
      (ctx)
      {:label "herdr-core (hc)"
       :installed? hc-installed?
       :update-cmd ["hc" "update"]
       :remote-script? true
       :install-cmd ["https://releases.herdr.dev/core/install.sh"]
       :extra-env {"HC_INSTALL_DIR" (str (bin))}})
     (pkg/install-or-update
      (ctx)
      {:label "Herdr app (GUI)"
       :remote-script? true
       :install-cmd ["https://releases.herdr.dev/app/install.sh"]})
     (apply link/link-files (here "herdr-app") herdr-app-dir herdr-app-files)
     (merge-json-step "Merge Herdr app settings"
                      "herdr-app/settings.json" (fs/path herdr-app-dir "settings.json"))
     (merge-json-step "Merge Herdr app keybindings"
                      "herdr-app/keys.json" (fs/path herdr-app-dir "keys.json"))
     (link/link-files (here) omp-home
                      "mcp.json"
                      "omp/config.yml=config.yml"
                      "omp/models.yml=models.yml"
                      "omp/extensions/agent-gate.ts=extensions/agent-gate.ts"
                      "omp/extensions/agent-context.ts=extensions/agent-context.ts")
     (link agents-md :to (fs/path omp-home "AGENTS.md") :desc "Link agent rules for omp")
     ;; On a new account omp asks whether to import Claude's config, which blocks every `ask` child.
     (step "Skip omp's import of Claude config"
       :unless (fs/exists? (fs/path omp-home "foreign-config-reviewed"))
       (spit (str (fs/path omp-home "foreign-config-reviewed")) (str (java.time.Instant/now) "\n")))
     (mkdir (home ".gemini" "config"))
     (link agents-md :to (home ".gemini" "GEMINI.md") :desc "Link agent rules for agy")
     (merge-json-step "Merge Antigravity permission gate hook"
                      "agy/hooks.json" (home ".gemini" "config" "hooks.json"))
     (merge-json-step "Merge Antigravity CLI settings"
                      "agy/settings.json" (home ".gemini" "antigravity-cli" "settings.json"))
     (mkdir (fs/path claude-home "agents"))
     (merge-json-step "Merge Claude Code settings"
                      "claude/settings.json" (fs/path claude-home "settings.json"))
     (link agents-md :to (fs/path claude-home "CLAUDE.md")
           :desc "Link agent rules for Claude Code")
     (link "claude/agents/reviewer.md" :to (fs/path claude-home "agents" "reviewer.md"))
     (step "Install Claude Code plugins"
       (install-claude-plugins! (here "claude" "settings.json")))
     (step "Install Herdr omp integration"
       :unless (fs/regular-file? (fs/path omp-home "extensions" "herdr-omp-agent-state.ts"))
       (sh "env" "-u" "PI_CODING_AGENT_DIR" "herdr" "integration" "install" "omp"))
     (step "Install Herdr antigravity-cli integration"
       :unless (fs/regular-file? (home ".gemini" "config" "hooks" "herdr-agent-state.sh"))
       (sh "herdr" "integration" "install" "antigravity-cli"))
     (step "Install Herdr Claude Code integration"
       :unless (fs/regular-file? (fs/path claude-home "hooks" "herdr-agent-state.sh"))
       (sh "env" (str "CLAUDE_CONFIG_DIR=" claude-home) "herdr" "integration" "install" "claude"))
     (mkdir (fs/path opencode-home "plugins"))
     (link agents-md :to (fs/path opencode-home "AGENTS.md")
           :desc "Link agent rules for OpenCode")
     (link "opencode/plugins/agent-gate.ts"
           :to (fs/path opencode-home "plugins" "agent-gate.ts")
           :desc "Link agent-gate plugin for OpenCode")
     (step "Install Herdr OpenCode integration"
       :unless (fs/regular-file? (fs/path opencode-home "plugins" "herdr-agent-state.js"))
       (sh "herdr" "integration" "install" "opencode"))
     (apply link/link-files (here "bin") (bin) bin-scripts)
     (link/remove-stale-links
      (bin "quota")
      (bin "codex-quota.py")
      (bin "orch")
      (bin "ask-gate-ui")
      (fs/path herdr-app-dir "mods" "agent-gate" "mod.json")
      (fs/path herdr-app-dir "mods" "agent-gate" "main.js")
      (fs/path codex-home "AGENTS.md")
      (fs/path codex-home "hooks.json")
      (fs/path codex-home "rules" "internal.rules")
      (fs/path copilot-dir "copilot-instructions.md")
      (fs/path copilot-dir "hooks" "agent-gate.json"))
     (link/remove-link-if (bin "quota"))
     (link/remove-link-if (bin "dev-orch"))
     (step "Log in to OpenCode Go (omp)"
       :interactive true
       :when (and (tty?) (not (omp-logged-in?)))
       (sh "omp" "login" "opencode-go"))
     (step "Sign in to Antigravity CLI (agy), then run /exit"
       :interactive true
       :when (and (tty?) (which "agy") (not (agy-logged-in?)))
       (sh "agy"))
     (step "Log in to openai-codex (omp)"
       :interactive true
       :when (and (tty?) (not (omp-has-account? "openai-codex")))
       (sh "omp" "login" "openai-codex"))
     (step "Log in to github-copilot (omp)"
       :interactive true
       :when (and (tty?) (not (disabled "github-copilot")) (not (omp-has-account? "github-copilot")))
       (sh "omp" "login" "github-copilot"))]))

(defn- read-json-map [path]
  (if (and path (fs/regular-file? path))
    (let [parsed (json/parse-string (slurp (str path)))]
      (if (map? parsed) parsed {}))
    {}))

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
  [desc rel-path dest]
  (step desc
    :unless (let [{:keys [before after]} (merged-json-state (ctx) rel-path dest)]
              (= before after))
    (let [{:keys [before after]} (merged-json-state (ctx) rel-path dest)]
      (when (not= before after)
        (fs/create-dirs (fs/parent dest))
        (spit (str dest) (str (json/generate-string after {:pretty true}) "\n"))))))

(defn- install-claude-plugins!
  "Install the plugins settings enable, and update those already there. A new account lacks the marketplace."
  [settings-path]
  (when (which "claude")
    (when-not (str/includes? (or (out "claude" "plugin" "marketplace" "list") "") "claude-plugins-official")
      (sh "claude" "plugin" "marketplace" "add" "anthropics/claude-plugins-official"))
    (sh {:err :discard} "claude" "plugin" "marketplace" "update")
    (let [installed (or (out "claude" "plugin" "list") "")
          plugins (get (read-json-map settings-path) "enabledPlugins")]
      (reduce (fn [_ [plugin enabled?]]
                (cond
                  (str/includes? installed plugin)
                  (do (sh {:err :discard} "claude" "plugin" "update" plugin) 0)

                  enabled?
                  (let [exit (sh "claude" "plugin" "install" plugin)]
                    (if (zero? exit) 0 (reduced exit)))

                  :else 0))
              0 plugins))))

(defn- tty? []
  (some? (System/console)))

(defn- omp-logged-in? []
  (boolean (some-> (out "omp" "models" "find" "deepseek-v4-pro")
                   (str/includes? "deepseek-v4-pro"))))

(defn- agy-logged-in? []
  (ok? "agy" "models"))

(defn- omp-has-account? [provider]
  (when-let [output (out "omp" "usage" "--json")]
    (try
      (let [data (json/parse-string output)]
        (boolean (some #(= provider (get % "provider")) (get data "reports"))))
      (catch Exception _ false))))

(def ^:private herdr-app-files
  ["mods/agents-tabs/mod.json"
   "mods/agents-tabs/main.js"
   "mods/agents-tabs/foot-left.svg"
   "mods/agents-tabs/foot-right.svg"
   "mods/agents-tabs/preview.svg"
   "mods/agents-tabs/board.svg"
   "mods/agents-tabs/status.svg"
   "mods/agents-tabs/models.svg"
   "mods/agents-tabs/extensions.svg"
   "mods/agent-ext/mod.json"
   "mods/agent-ext/main.js"
   "mods/agent-board/mod.json"
   "mods/agent-board/main.js"
   "mods/agent-models/mod.json"
   "mods/agent-models/main.js"
   "mods/agents-strip/mod.json"
   "mods/agents-strip/main.js"
   "mods/machine-stats/mod.json"
   "mods/machine-stats/main.js"
   "mods/agent-usage/mod.json"
   "mods/agent-usage/main.js"
   ;; Whole folders: Herdr rejects a link.js or an imported module that is
   ;; itself a link out of its folder.
   "mods/open-in-emacs"
   "mods/sharp-side"
   "mods/sharp-pane"
   "themes/gruber-darker.json"
   "layouts/agents.json"])

(def ^:private bin-scripts
  ["omp" "omp-ui" "ask" "agent-gate" "agent-context" "agent-ext"
   "agent-board" "agent-quota" "agent-analytics" "privileged-request"
   "mcp-chrome-devtools" "agents-index"])

(defn- omp-installed? [ctx]
  (fs/executable? (fs/path (get-in ctx [:dirs :data]) "omp" "bin" "omp")))

(defn- update-omp! [ctx]
  (let [dir (str (fs/path (get-in ctx [:dirs :data]) "omp" "bin"))
        path (get-in proc/*defaults* [:env "PATH"] (System/getenv "PATH"))]
    (exec/run-command! ctx [(str (fs/path dir "omp")) "update"]
                       {:extra-env {"PATH" (str dir ":" path)}})))

(defn- opencode-installed? [ctx]
  (boolean (or (which "opencode")
               (fs/executable? (fs/path (get-in ctx [:dirs :home]) ".opencode" "bin" "opencode")))))

(defn- update-opencode! [ctx]
  (let [bin-path (or (some-> (exec/which "opencode") str)
                     (str (fs/path (get-in ctx [:dirs :home]) ".opencode" "bin" "opencode")))]
    ;; v1 only moves to v2 when told to; v2 has no --major.
    (exec/run-command! ctx (cond-> [bin-path "upgrade"]
                             (str/starts-with? (str (out bin-path "--version")) "1.") (conj "--major"))
                       {})))

(defn- herdr-installed? [_]
  (which "herdr"))

(defn- hc-installed? [_]
  (which "hc"))

(defn- agy-installed? [ctx]
  (fs/executable? (fs/path (get-in ctx [:dirs :bin]) "agy")))
