# Backup

Encrypted off-site backups with Restic and rclone, read-only btrfs snapshots of `@home`, and a maintenance scan for Linux servers.

## Layout

- [`backup.sh`](backup.sh), [`backup.service`](backup.service) and [`backup.timer`](backup.timer) run a daily Restic backup.
- [`btrfs-snapshot.sh`](btrfs-snapshot.sh), [`btrfs-snapshot.service`](btrfs-snapshot.service) and [`btrfs-snapshot.timer`](btrfs-snapshot.timer) take local snapshots.
- [`maintenance-scan.sh`](maintenance-scan.sh) reports problems such as stale backups, failed units and low disk space.

## Usage

### Restic backup

Run `./dotsh install extra/backup` from the checkout. This links the scripts and the Restic user units, then reloads the user units. Configure an rclone remote and create these files outside the checkout:

- `~/.config/restic/backup.conf` (mode `0600`): trusted shell config with `RESTIC_REPOSITORY=rclone:<remote>:<folder>` and optional `BACKUP_TAG`. Use `export` for extra Restic or rclone environment variables.
- `~/.config/restic/password` (mode `0600`): the repository passphrase.
- `~/.config/restic/paths` (optional): one path per line; `~/` expands to your home directory. The default is `~/dotfiles` only when this file is absent. List the checkout explicitly if you want to include it. The [server's `svc link` command](../../arch/server/README.md) also writes to this file.
- `~/.config/restic/excludes` (optional): Restic exclude patterns.

`backup.sh` honours `BACKUP_CONF`, `BACKUP_PATHS`, `BACKUP_EXCLUDES` and `RESTIC_PASSWORD_FILE` overrides. It always excludes `*.gguf` and `*.safetensors`, tags snapshots with `BACKUP_TAG` or the short hostname, and applies a retention policy of 7 daily, 4 weekly and 6 monthly snapshots.

Run `backup.sh` once before enabling `systemctl --user enable --now backup.timer`. If it cannot list snapshots, the script tries to initialise the repository. Run `loginctl enable-linger` to keep the user timer running when logged out.

For a verification pass, run `RESTIC_VERIFY=1 backup.sh`. This adds `restic check --read-data-subset=5%` after the backup. To enable it for scheduled backups, set `Environment=RESTIC_VERIFY=1` under `[Service]` with `systemctl --user edit backup.service`.

### Btrfs snapshots

The service runs as root and requires `/home` to be a mount point. By default it snapshots `@home` on the device mounted at `/home`; set `BTRFS_SNAPSHOT_DEV=/dev/...` in `/etc/btrfs-snapshot.conf` to select another device. The timer takes snapshots every 15 minutes, and the script prunes snapshots older than 7 days. From the checkout:

```sh
sudo install -Dm755 extra/backup/btrfs-snapshot.sh /usr/local/bin/btrfs-snapshot
sudo install -Dm644 extra/backup/btrfs-snapshot.service /etc/systemd/system/btrfs-snapshot.service
sudo install -Dm644 extra/backup/btrfs-snapshot.timer /etc/systemd/system/btrfs-snapshot.timer
sudo systemctl daemon-reload
sudo systemctl enable --now btrfs-snapshot.timer
```

### Restore

For Restic, load your repository settings, list snapshots and restore into a separate directory. To recover just one file, use `restic dump` instead of `restic restore`.

```sh
set -a; . ~/.config/restic/backup.conf; set +a
export RESTIC_PASSWORD_FILE="${RESTIC_PASSWORD_FILE:-$HOME/.config/restic/password}"
restic snapshots
restic restore latest --target /tmp/restore --include "$HOME/path/to/directory"
# or:
restic dump latest "$HOME/path/to/file" > /tmp/restored-file
```

For btrfs, mount the top-level subvolume and replace `<stamp>` with the timestamp of the snapshot to restore from. If you configured a different device for snapshots, use that device in the mount command.

```sh
sudo mkdir -p /mnt/btrfs
sudo mount -o subvolid=5 "$(findmnt -no SOURCE /home | sed 's/\[.*//')" /mnt/btrfs
ls /mnt/btrfs/snapshots
cp "/mnt/btrfs/snapshots/home-<stamp>/$USER/path/to/file" "$HOME/path/to/file"
sudo umount /mnt/btrfs
```

### Maintenance scan

Run `maintenance-scan.sh` manually or from your scheduler. It reports findings on standard output and exits successfully even when it finds problems.

## Licence

[AGPL-3.0](../../LICENSE).
