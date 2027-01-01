(dot.module/defmigration arch.desktop.migrations.drop-noctalia-sync
  {:require [[babashka.fs :as fs]
             [dot.link :as link]
             [dot.systemd :as systemd]]})

;; The Lua event hooks and the noctalia-sync watcher were removed.
(migration
 (link/remove-stale-links (fs/path (config "hypr") "events.lua"))
 (link/remove-link-if (bin "noctalia-sync"))
 (step "Disable the old noctalia-sync.path watcher"
   :when (or (systemd/unit-active? (ctx) {:user? true} "noctalia-sync.path")
             (systemd/unit-enabled? (ctx) {:user? true} "noctalia-sync.path"))
   (sh "systemctl" "--user" "disable" "--now" "noctalia-sync.path"))
 (link/remove-link-if (units "noctalia-sync.path"))
 (link/remove-link-if (units "noctalia-sync.service")))
