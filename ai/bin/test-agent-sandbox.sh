#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
command -v bwrap >/dev/null 2>&1 || {
  echo "skipped: no bwrap"; exit 0
}
ws=$(mktemp -d "${XDG_CACHE_HOME:-$HOME/.cache}/sandbox-test.XXXXXX")
trap 'rm -rf "$ws"' EXIT
git -C "$ws" init -q

box() { (cd "$ws" && "$root/ai/bin/agent-sandbox" --workspace "$ws" "$@"); }

box -- touch inside
[ -f "$ws/inside" ]
if box --readonly -- touch blocked 2>/dev/null; then exit 1; fi
if box -- touch "$HOME/.sandbox-escape" 2>/dev/null; then exit 1; fi
if box -- touch .git/hooks/planted 2>/dev/null; then exit 1; fi
box -- sh -c '[ -z "$(ls -A "$HOME/.ssh" 2>/dev/null)" ]'
box -- sh -c '[ -z "$(ls -A "${XDG_RUNTIME_DIR:-/nonexistent}" 2>/dev/null)" ]'
echo ok
