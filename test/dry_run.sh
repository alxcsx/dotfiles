#!/usr/bin/env bash
# Dry-runs the given hosts' installs and fails on a link whose source is missing from the repo.
# Uses an empty HOME, so no step is skipped for being done already.
set -euo pipefail
cd "$(dirname "$0")/.."

home=$(mktemp -d)
out=$(mktemp)
trap 'rm -rf "$home" "$out"' EXIT

for host in "$@"; do
  echo "== $host"
  env -u XDG_CONFIG_HOME -u XDG_DATA_HOME -u XDG_STATE_HOME -u XDG_CACHE_HOME -u ZDOTDIR \
    HOME="$home" DOT_HOST="$host" ./dotsh --dry-run install </dev/null 2>&1 | tee "$out"
  grep -o "ln -sfn $PWD/[^ ]*" "$out" | cut -d' ' -f3 | while read -r source; do
    [ -e "$source" ] || { echo "$host: missing link source $source"; exit 1; }
  done
done
