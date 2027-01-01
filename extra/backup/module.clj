;; Restic off-site backup, btrfs snapshots of @home and a weekly hygiene scan. See README.md.
(dot.module/defmodule extra.backup
  {:os #{:linux}
   :after [core/zsh]
   :packages ["restic" "rclone" "jq" "btrfs-progs"]
   :require [[dot.systemd :as systemd]]})

(install
  (link "backup.sh" "btrfs-snapshot.sh" "maintenance-scan.sh" :into (bin))
  (link "backup.service" "backup.timer" :into (units))
  (systemd/systemd-reload (ctx) {:user? true}))
