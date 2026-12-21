#!/usr/bin/env bash
# backup.sh — snapshot everything irreplaceable, to Google Drive via rclone.
#
# WHY restic and not `rclone sync`: sync mirrors, so a local deletion propagates
# and you discover it only when you need the file. restic takes immutable
# snapshots — deleting locally costs nothing until a snapshot expires, and the
# repository is encrypted client-side so Drive never holds plaintext.
#
# WHAT IS BACKED UP is machine-local config, never committed (see backup/README.md):
#   ~/.config/restic/backup.conf   RESTIC_REPOSITORY=rclone:<remote>:<folder> (required), BACKUP_TAG
#   ~/.config/restic/paths         one path per line to include (default: ~/dotfiles)
#   ~/.config/restic/excludes      restic --exclude-file patterns (optional)
#
set -euo pipefail

export PATH="$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin"

# Machine-local overrides, read once. Put the destination here so it is set in one
# place rather than passed on every invocation.
#   RESTIC_REPOSITORY=rclone:<remote>:<folder>
BACKUP_CONF="${BACKUP_CONF:-$HOME/.config/restic/backup.conf}"
# shellcheck source=/dev/null
[ -f "$BACKUP_CONF" ] && . "$BACKUP_CONF"

# The repository is a PATH INSIDE the rclone remote:
#     rclone:<remote>:<folder>/<subfolder>
# rclone creates the folders on first write, so nothing has to exist up front — but
# `restic init` binds to the final path, so choose it BEFORE the first backup. Moving
# the repo later means copying it, not editing this line.
[ -n "${RESTIC_REPOSITORY:-}" ] || {
  echo "RESTIC_REPOSITORY is not set; put it in $BACKUP_CONF" >&2
  exit 2
}
export RESTIC_REPOSITORY
export RESTIC_PASSWORD_FILE="${RESTIC_PASSWORD_FILE:-$HOME/.config/restic/password}"

[ -f "$RESTIC_PASSWORD_FILE" ] || {
  echo "missing restic password file: $RESTIC_PASSWORD_FILE" >&2
  echo "create it with:  install -Dm600 /dev/null $RESTIC_PASSWORD_FILE  # then write a long passphrase" >&2
  exit 2
}

command -v restic >/dev/null || { echo "restic not installed" >&2; exit 2; }
command -v rclone >/dev/null || { echo "rclone not installed" >&2; exit 2; }

# First run initialises the repository rather than failing.
if ! restic snapshots >/dev/null 2>&1; then
  echo "initialising restic repository at $RESTIC_REPOSITORY"
  restic init
fi

# Include list: one path per line, so adding a path is a one-line change.
PATHS_FILE="${BACKUP_PATHS:-$HOME/.config/restic/paths}"
EXCLUDES_FILE="${BACKUP_EXCLUDES:-$HOME/.config/restic/excludes}"
INCLUDE=$(mktemp)
trap 'rm -f "$INCLUDE"' EXIT
if [ -f "$PATHS_FILE" ]; then
  awk '!/^[[:space:]]*(#|$)/ {if ($0 ~ /^~\//) $0=ENVIRON["HOME"] substr($0,2); print}' \
    <"$PATHS_FILE" >"$INCLUDE"
else
  echo "$HOME/dotfiles" >"$INCLUDE"
fi

echo "backing up…"
host=${HOSTNAME:-$(uname -n)}
args=(--files-from "$INCLUDE" --exclude '*.gguf' --exclude '*.safetensors' --tag "${BACKUP_TAG:-${host%%.*}}")
[ -f "$EXCLUDES_FILE" ] && args+=(--exclude-file "$EXCLUDES_FILE")
restic backup "${args[@]}"

# Retention. Without this the repository grows forever and Drive fills.
#
# `restic unlock` BEFORE it, on purpose: an aborted run (Ctrl-C, a reboot, the
# safety timer firing) leaves a non-exclusive lock behind. `backup` tolerates that
# lock, but `forget --prune` needs an EXCLUSIVE one and dies with exit 11 — so the
# unit reports FAILED even though the snapshot was written, and from then on every
# run fails the same way while snapshots pile up unpruned. Measured 2026-10-19:
# snapshot 04:09:40 written, exit 11 at 04:10:15, one stale lock from the 22:31
# manual run. Plain `unlock` (not --remove-all) only drops locks older than 30
# minutes, so it cannot stomp a concurrent backup.
restic unlock
restic forget \
  --keep-daily 7 --keep-weekly 4 --keep-monthly 6 \
  --prune

echo
echo "snapshots now held:"
restic snapshots --compact | tail -12

# Verification. A backup you have never read back is a hypothesis, not a backup.
# Weekly-ish integrity check of repository metadata + a sample of pack data.
if [ "${RESTIC_VERIFY:-0}" = "1" ]; then
  echo
  echo "verifying (sample)…"
  restic check --read-data-subset=5%
fi
