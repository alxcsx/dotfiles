;; Restic off-site backup, btrfs snapshots of @home and a weekly hygiene scan. See README.md.
(dot.module/defmodule extra.backup
  {:os #{:linux}
   :after [core/zsh]
   :packages ["restic" "rclone" "jq" "btrfs-progs"]
   :require [[babashka.fs :as fs]
             [dot.systemd :as systemd]]})

(install
  (link "backup.sh" "btrfs-snapshot.sh" "maintenance-scan.sh" :into (bin))
  (link "backup.service" "backup.timer" :into (units))
  (systemd/systemd-reload (ctx) {:user? true}))

;; The restic and btrfs setup done by hand. See README.md.
(dot.module/checks
 {:desc "Write ~/.config/restic/backup.conf with RESTIC_REPOSITORY"
  :ok (let [file (config "restic" "backup.conf")]
        (and (fs/regular-file? file)
             (some? (re-find #"(?m)^\s*(export\s+)?RESTIC_REPOSITORY=" (slurp (str file))))))}
 {:desc "Write the repository passphrase to ~/.config/restic/password"
  :ok (fs/regular-file? (config "restic" "password"))}
 {:desc "Enable backup.timer: systemctl --user enable --now backup.timer"
  :ok (ok? "systemctl" "--user" "is-enabled" "--quiet" "backup.timer")}
 {:desc "Install and enable btrfs-snapshot.timer as a system timer"
  :ok (ok? "systemctl" "is-enabled" "--quiet" "btrfs-snapshot.timer")})
