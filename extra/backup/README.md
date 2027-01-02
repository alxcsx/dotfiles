# Backup

Encrypted off-site backups with Restic and `rclone`, read-only btrfs snapshots of `@home`, and a
weekly hygiene scan (`maintenance-scan.sh`) for Linux servers.

## Configuration (machine-local)

- `~/.config/restic/backup.conf`: trusted shell config with `RESTIC_REPOSITORY=rclone:<remote>:<folder>` (required), optional `BACKUP_TAG`. Use `export` for extra Restic or rclone environment variables.
- `~/.config/restic/password`: the repository passphrase
- `~/.config/restic/paths`: one path per line to back up (default: `~/dotfiles` when the file does not exist); `~/` is expanded. If you create this file yourself, include `~/dotfiles` (or your checkout path): a paths file replaces the default. `svc link` creates or extends it and always keeps `~/dotfiles` listed.
- `~/.config/restic/excludes`: optional restic `--exclude-file` patterns

`backup.sh` also honors `BACKUP_CONF`, `BACKUP_PATHS` and `BACKUP_EXCLUDES` environment overrides.
The backup always excludes `*.gguf` and `*.safetensors`, uses `BACKUP_TAG` or the host name as the
Restic tag, and keeps 7 daily, 4 weekly and 6 monthly snapshots.

## Install

`./dotsh install extra/backup` links the scripts into `~/.local/bin/` and `backup.service`/
`backup.timer` into `~/.config/systemd/user/`, then reloads the user units.

```sh
mkdir -p ~/.config/restic
install -m600 /dev/null ~/.config/restic/backup.conf   # then set RESTIC_REPOSITORY=...
install -m600 /dev/null ~/.config/restic/password     # then write the passphrase
backup.sh                                             # initialises the repository on first run
systemctl --user enable --now backup.timer
```

User timers keep running without a login only after `loginctl enable-linger`.

Set `RESTIC_VERIFY=1` to run `restic check --read-data-subset=5%` after a backup:

```sh
RESTIC_VERIFY=1 backup.sh
```

The systemd unit does not set it. To make it permanent, add a user drop-in:

```sh
mkdir -p ~/.config/systemd/user/backup.service.d
printf '[Service]\nEnvironment=RESTIC_VERIFY=1\n' > ~/.config/systemd/user/backup.service.d/verify.conf
systemctl --user daemon-reload
```

## Restore

Restic (this reads `backup.conf` for `RESTIC_REPOSITORY`):

```sh
set -a; . ~/.config/restic/backup.conf; set +a
export RESTIC_PASSWORD_FILE="${RESTIC_PASSWORD_FILE:-$HOME/.config/restic/password}"
restic snapshots
restic restore latest --target /tmp/restore --include "$HOME/Notes"
# or dump one file:
restic dump latest "$HOME/Notes/file.md" > /tmp/file.md
```

Btrfs snapshots (`@home` is snapshotted every 15 minutes and kept for 7 days):

```sh
sudo mount -o subvolid=5 "$(findmnt -no SOURCE /home | sed 's/\[.*//')" /mnt/btrfs
ls /mnt/btrfs/snapshots
cp "/mnt/btrfs/snapshots/home-<stamp>/$USER/path/to/file" "$HOME/path/to/file"
sudo umount /mnt/btrfs
```

## Btrfs snapshots

The btrfs timer requires root to mount the top-level subvolume. The script snapshots the device
`/home` is mounted from; to use another, put `BTRFS_SNAPSHOT_DEV=/dev/...` in
`/etc/btrfs-snapshot.conf`. Install the script at `/usr/local/bin/btrfs-snapshot` and the system
units with:

```sh
sudo install -Dm755 extra/backup/btrfs-snapshot.sh /usr/local/bin/btrfs-snapshot
sudo install -Dm644 extra/backup/btrfs-snapshot.service /etc/systemd/system/btrfs-snapshot.service
sudo install -Dm644 extra/backup/btrfs-snapshot.timer /etc/systemd/system/btrfs-snapshot.timer
sudo systemctl daemon-reload
sudo systemctl enable --now btrfs-snapshot.timer
```

## Maintenance scan

Use `maintenance-scan.sh` for the weekly check.
