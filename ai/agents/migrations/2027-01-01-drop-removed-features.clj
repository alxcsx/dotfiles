(dot.module/defmigration ai.agents.migrations.drop-removed-features
  {:require [[babashka.fs :as fs]
             [dot.link :as link]
             [dot.os :as os]]})

;; Links left by features that were removed.
(migration
 (let [codex-home (or (not-empty (os/env (ctx) "CODEX_HOME"))
                      (str (home ".codex")))
       copilot-dir (data "copilot")]
   [(link/remove-stale-links
     (bin "quota")
     (bin "codex-quota.py")
     (bin "orch")
     (bin "ask-gate-ui")
     (fs/path codex-home "AGENTS.md")
     (fs/path codex-home "hooks.json")
     (fs/path codex-home "rules" "internal.rules")
     (fs/path copilot-dir "copilot-instructions.md")
     (fs/path copilot-dir "hooks" "agent-gate.json"))
    ;; The Herdr app's files moved to extra/herdr, which relinks them where it is installed.
    (apply link/remove-stale-links
           (map #(config "herdr-app" %)
                ["mods/agent-panels" "mods/open-in-emacs" "mods/sharp-side" "mods/sharp-pane"
                 "themes/gruber-darker.json" "layouts/agents.json"]))
    (link/remove-link-if (bin "quota"))
    (link/remove-link-if (bin "dev-orch"))]))
