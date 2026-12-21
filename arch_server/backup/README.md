# Backup Submodule

Optional backup, local snapshot, and hygiene-scan tools for Linux servers.

## Contents

- `backup.sh` / `backup.service` / `backup.timer` — Encrypted Restic backups to remote storage (`rclone`)
- `btrfs-snapshot.sh` / `btrfs-snapshot.service` / `btrfs-snapshot.timer` — Read-only btrfs snapshots of `@home`
- `maintenance-scan.sh` — Deterministic weekly hygiene scan (disks, services, DDNS, backups)

## Configuration (machine-local, not committed)

- `~/.config/restic/backup.conf`: trusted shell config with `RESTIC_REPOSITORY=rclone:<remote>:<folder>` (required), optional `BACKUP_TAG`. Use `export` for extra Restic or rclone environment variables.
- `~/.config/restic/password`: the repository passphrase
- `~/.config/restic/paths`: one path per line to back up (default: `~/dotfiles`); `~/` is expanded
- `~/.config/restic/excludes`: optional restic `--exclude-file` patterns

## Usage

`./dot install arch_server` links the selected scripts into `~/.local/bin/` and the Restic units into `~/.config/systemd/user/`.
After configuring Restic, run `backup.sh` manually or enable the daily timer with
`systemctl --user enable --now backup.timer`. Use `maintenance-scan.sh` for the weekly check.

The btrfs timer requires root to mount the top-level subvolume. Verify the device in
`btrfs-snapshot.sh`, then install it as `/usr/local/bin/btrfs-snapshot` and install
`btrfs-snapshot.{service,timer}` in `/etc/systemd/system/`. Reload systemd and enable
`btrfs-snapshot.timer` as a system timer.
