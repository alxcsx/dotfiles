#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
git -C "$tmp" init -q
printf '#!/bin/sh\ntouch "%s/own-hook-ran"\n' "$tmp" >"$tmp/.git/hooks/commit-msg"
chmod +x "$tmp/.git/hooks/commit-msg"

git -C "$tmp" -c user.name=t -c user.email=t@example.com -c "core.hooksPath=$root/ai/git-hooks" \
  commit -q --allow-empty -F - <<'EOS'
subject

body mentions Claude Code in prose

Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>
Co-authored-by: Copilot <123+Copilot@users.noreply.github.com>
Co-authored-by: Claudia Human <claudia@example.com>
EOS

message=$(git -C "$tmp" log -1 --format=%B)
if grep -qiE 'anthropic|copilot' <<<"$message"; then exit 1; fi
grep -q 'Claudia Human' <<<"$message"
grep -q 'mentions Claude Code' <<<"$message"
[ -f "$tmp/own-hook-ran" ]
echo ok
