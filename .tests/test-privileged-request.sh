#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
case "$(uname -s)" in
Darwin) expected='macOS: native administrator dialog available' ;;
Linux) expected='Linux: (Polkit dialog available|no Polkit dialog available)' ;;
*) expected='available' ;;
esac

# `check` exits 1 on a headless Linux box; only the message matters here.
output=$("$root/ai/bin/privileged-request" check || true)
grep -Eq "$expected" <<<"$output"

link_dir=$(mktemp -d)
trap 'rm -rf "$link_dir"' EXIT
ln -s "$root/ai/bin/privileged-request" "$link_dir/privileged-request"
output=$("$link_dir/privileged-request" check || true)
grep -Eq "$expected" <<<"$output"

# An empty script must be refused.
if "$root/ai/bin/privileged-request" run "empty" </dev/null 2>/dev/null; then
  exit 1
fi

# Headless Linux has no approval path now: a real request must fail, not hang.
if [ "$(uname -s)" = Linux ]; then
  if printf 'id\n' | OSTYPE=linux-gnu SSH_CONNECTION=test PATH="/usr/bin:/bin" "$root/ai/bin/privileged-request" run "headless" 2>/dev/null; then
    exit 1
  fi
fi
