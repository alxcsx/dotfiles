;; Herdr: the terminal UI, the desktop app with its mods, and the agent integrations.
(dot.module/defmodule extra.herdr
  {:needs [ai/agents]
   :os #{:linux :macos}
   :require [[babashka.fs :as fs]
             [dot.link :as link]
             [dot.os :as os]
             [dot.pkg :as pkg]]})

(declare app-files app-installed? integration-step)

(install
  (let [claude-home (or (not-empty (os/env (ctx) "CLAUDE_CONFIG_DIR"))
                        (str (config "claude")))
        app-dir (or (not-empty (os/env (ctx) "HERDR_APP_HOME"))
                    (str (config "herdr-app")))]
    [(mkdir (bin))
     (pkg/install-or-update
      (ctx)
      {:label "herdr TUI"
       :installed? (fn [_] (which "herdr"))
       :update-cmd ["herdr" "update"]
       :remote-script? true
       :install-cmd ["https://herdr.dev/install.sh"]
       :extra-env {"HERDR_INSTALL_DIR" (str (bin))}})
     ;; The app updates itself, so its installer runs only when the app is missing.
     (assoc (pkg/install-or-update
             (ctx)
             {:label "Herdr app (GUI)"
              :remote-script? true
              :install-cmd ["https://releases.herdr.dev/app/install.sh"]})
            :skip-if app-installed?)
     (apply link/link-files (here "herdr-app") app-dir app-files)
     (merge-json-step "Merge Herdr app settings"
                      "herdr-app/settings.json" (fs/path app-dir "settings.json"))
     (integration-step "Install Herdr omp integration"
                       (home ".omp" "agent" "extensions" "herdr-omp-agent-state.ts")
                       "env" "-u" "PI_CODING_AGENT_DIR" "herdr" "integration" "install" "omp")
     (integration-step "Install Herdr antigravity-cli integration"
                       (home ".gemini" "config" "hooks" "herdr-agent-state.sh")
                       "herdr" "integration" "install" "antigravity-cli")
     (integration-step "Install Herdr Claude Code integration"
                       (fs/path claude-home "hooks" "herdr-agent-state.sh")
                       "env" (str "CLAUDE_CONFIG_DIR=" claude-home) "herdr" "integration" "install" "claude")
     (integration-step "Install Herdr OpenCode integration"
                       (config "opencode" "plugins" "herdr-agent-state.js")
                       "herdr" "integration" "install" "opencode")]))

(defn- integration-step [desc installed-file & cmd]
  (step desc
    :unless (fs/regular-file? installed-file)
    (sh cmd)))

(defn- app-installed? [_]
  (boolean (or (which "herdr-app")
               (fs/executable? (bin "herdr-app"))
               (fs/directory? "/Applications/Herdr.app"))))

(def ^:private app-files
  [;; Whole folders: Herdr rejects a link.js or an imported module that is
   ;; itself a link out of its folder.
   "mods/agent-panels"
   "mods/open-in-emacs"
   "mods/sharp-side"
   "mods/sharp-pane"
   "themes/gruber-darker.json"
   "layouts/agents.json"])
