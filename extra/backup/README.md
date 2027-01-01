# Backup

Backup, local snapshot, and hygiene-scan tools for Linux servers.

## Contents

- `backup.sh` / `backup.service` / `backup.timer` — Encrypted Restic backups to remote storage (`rclone`)
- `btrfs-snapshot.sh` / `btrfs-snapshot.service` / `btrfs-snapshot.timer` — Read-only btrfs snapshots of `@home`
- `maintenance-scan.sh` — Deterministic weekly hygiene scan (disks, services, DDNS, backups)

## Configuration (machine-local)

- `~/.config/restic/backup.conf`: trusted shell config with `RESTIC_REPOSITORY=rclone:<remote>:<folder>` (required), optional `BACKUP_TAG`. Use `export` for extra Restic or rclone environment variables.
- `~/.config/restic/password`: the repository passphrase
- `~/.config/restic/paths`: one path per line to back up (default: `~/dotfiles`); `~/` is expanded
- `~/.config/restic/excludes`: optional restic `--exclude-file` patterns

## Usage

`./dot install extra/backup` links the scripts into `~/.local/bin/` and the Restic units into `~/.config/systemd/user/`.
After configuring Restic, run `backup.sh` manually or enable the daily timer with
`systemctl --user enable --now backup.timer`. Use `maintenance-scan.sh` for the weekly check.

The btrfs timer requires root to mount the top-level subvolume. The script snapshots
the device `/home` is mounted from; to use another, put `BTRFS_SNAPSHOT_DEV=/dev/...`
in `/etc/btrfs-snapshot.conf`. Install `btrfs-snapshot.sh` as `/usr/local/bin/btrfs-snapshot` and install
`btrfs-snapshot.{service,timer}` in `/etc/systemd/system/`. Reload systemd and enable
`btrfs-snapshot.timer` as a system timer.
