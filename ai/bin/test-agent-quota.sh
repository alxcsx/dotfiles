#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/bin"

cat >"$tmp/bin/omp" <<'EOS'
#!/bin/sh
echo '{"reports":[{"provider":"opencode-go","limits":[{"window":{"id":"monthly","resetsAt":4000000000000},"amount":{"remainingFraction":0}}]}]}'
EOS
cat >"$tmp/bin/agy" <<'EOS'
#!/bin/sh
echo '{"command":{"data":{"groups":[{"name":"Gemini Models","buckets":[{"window":"weekly","remaining_fraction":0.5,"reset_time":"2099-01-01T00:00:00Z"}]}]}}}'
EOS
cat >"$tmp/bin/claude" <<'EOS'
#!/bin/sh
echo '{"result":"Current session: 90% used · resets Dec 4, 12:50am (America/Recife)"}'
EOS
chmod +x "$tmp/bin/"*

quota() { PATH="$tmp/bin:$PATH" XDG_STATE_HOME="$tmp/state" "$root/ai/bin/agent-quota" "$@"; }

output=$(quota)
grep -q '^omp .*out .*wait .*monthly 100%' <<<"$output"
grep -q '^agy .*ok .*normal .*weekly 50%' <<<"$output"
grep -q '^claude .*low .*5h 90%' <<<"$output"
grep -q '^codex .*unknown' <<<"$output"
grep -q '^economy: ON' <<<"$output"

quota economy off
grep -q '^off (forced)' <<<"$(quota economy)"
if quota economy maybe 2>/dev/null; then
  exit 1
fi
echo ok
