(dot.module/defmigration extra.herdr.migrations.drop-agent-gate-mod
  {:require [[babashka.fs :as fs]
             [dot.link :as link]
             [dot.os :as os]]})

(migration
 (let [app-dir (or (not-empty (os/env (ctx) "HERDR_APP_HOME"))
                   (str (config "herdr-app")))]
   (link/remove-stale-links
    (fs/path app-dir "mods" "agent-gate" "mod.json")
    (fs/path app-dir "mods" "agent-gate" "main.js"))))
