# Backup Submodule

Optional backup, local snapshot, and hygiene-scan tools for Linux servers.

## Contents

- `backup.sh` / `backup.service` / `backup.timer` — Encrypted Restic backups to remote storage (`rclone`)
- `btrfs-snapshot.sh` / `btrfs-snapshot.service` / `btrfs-snapshot.timer` — Read-only btrfs snapshots of `@home`
- `maintenance-scan.sh` — Deterministic weekly hygiene scan (disks, services, DDNS, backups)

## Configuration (machine-local, not committed)

- `~/.config/restic/backup.conf`: `RESTIC_REPOSITORY=rclone:<remote>:<folder>` (required), optional `BACKUP_TAG`
- `~/.config/restic/password`: the repository passphrase
- `~/.config/restic/paths`: one path per line to back up (default: `~/dotfiles`); `~/` is expanded
- `~/.config/restic/excludes`: optional restic `--exclude-file` patterns

## Usage

Links scripts into `~/.local/bin/` and units into `~/.config/systemd/user/` when selected during `./dot.sh install arch_server`. Enable timers explicitly after configuring your Restic repository and credentials.
