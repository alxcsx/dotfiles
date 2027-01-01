(dot.module/defmigration ai.agents.migrations.drop-removed-features
  {:require [[babashka.fs :as fs]
             [dot.link :as link]
             [dot.os :as os]]})

;; Links left by features that were removed.
(migration
 (let [herdr-app-dir (or (not-empty (os/env (ctx) "HERDR_APP_HOME"))
                         (str (config "herdr-app")))
       codex-home (or (not-empty (os/env (ctx) "CODEX_HOME"))
                      (str (home ".codex")))
       copilot-dir (data "copilot")]
   [(link/remove-stale-links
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
    (link/remove-link-if (bin "dev-orch"))]))
