#!/usr/bin/env bash
# btrfs-snapshot — read-only snapshots of @home, so losing a file is a 10-second fix.
#
# Why: PLAN.md was truncated to 0 bytes by one bad write. There were no btrfs
# snapshots, no copies, and it was outside the backup include list. Nightly restic
# would still have lost up to a day of edits. A COW snapshot costs almost nothing
# and makes *any* file recoverable at 15-minute granularity.
#
# Runs as root (system timer): snapshotting and mounting subvolumes needs
# CAP_SYS_ADMIN, which is why this is not a user unit.
#
# Install (see the docs block) as:
#   /usr/local/bin/btrfs-snapshot
#   /etc/systemd/system/btrfs-snapshot.{service,timer}
#
# Restore a single file:
#   SNAP=/mnt/btrfs/snapshots/home-<stamp>
#   # mount the top level first: sudo mount -o subvolid=5 <device of /home> /mnt/btrfs
#   cp "$SNAP/alex/PLAN.md" "$HOME/PLAN.md"
set -euo pipefail

DEV=${BTRFS_SNAPSHOT_DEV:-} # default: the device /home is on; set it in /etc/btrfs-snapshot.conf
TOP=/mnt/btrfs          # where the btrfs top level gets mounted, on demand
DEST="$TOP/snapshots"
KEEP_DAYS=7

mounted_by_us=0
if ! mountpoint -q "$TOP"; then
  if [ -z "$DEV" ]; then
    DEV=$(findmnt -no SOURCE /home) || DEV=
    DEV=${DEV%%\[*} # findmnt appends the subvolume: /dev/x[/@home]
  fi
  [ -n "$DEV" ] || {
    echo "cannot detect the btrfs device of /home; set BTRFS_SNAPSHOT_DEV" >&2
    exit 2
  }
  mkdir -p "$TOP"
  mount -o subvolid=5 "$DEV" "$TOP"
  mounted_by_us=1
fi

cleanup() {
  [ "$mounted_by_us" = 1 ] && umount "$TOP" 2>/dev/null || true
}
trap cleanup EXIT

mkdir -p "$DEST"
printf -v stamp '%(%Y-%m-%d_%H%M)T' -1
snap="$DEST/home-$stamp"

if [ -e "$snap" ]; then
  echo "snapshot $snap already exists; nothing to do"
  exit 0
fi

btrfs subvolume snapshot -r "$TOP/@home" "$snap" >/dev/null
echo "created $snap"

# Retention. Age comes from the name: a snapshot inherits the mtime of /home, so
# find -mtime would prune brand-new ones.
printf -v cutoff '%(%Y-%m-%d_%H%M)T' "$((EPOCHSECONDS - KEEP_DAYS * 86400))"
rc=0
for old in "$DEST"/home-????-??-??_????; do
  [ -d "$old" ] || continue
  [[ "${old##*/}" < "home-$cutoff" ]] || continue
  if btrfs subvolume delete "$old" >/dev/null; then
    echo "pruned $old"
  else
    rc=1
  fi
done
exit "$rc"
