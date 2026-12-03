#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
state=$(mktemp -d)
trap 'rm -rf "$state"' EXIT

XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" set claude low 2099-01-01T00:00:00Z
XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" set copilot ok 2099-01-01T00:00:00Z "1386/1500 AIC"
output=$(XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota")
grep -q '^claude .* normal .*resets in ' <<<"$output"
grep -q '^copilot .* normal .*1386/1500 AIC' <<<"$output"
grep -q '^economy: ON (auto:.*claude low' <<<"$output"

XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" economy off
econ=$(XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" economy)
grep -q '^off (forced)' <<<"$econ"

XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" economy auto
econ=$(XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" economy)
grep -q '^on (auto:' <<<"$econ"

if XDG_STATE_HOME="$state" "$root/ai/bin/agent-quota" set claude low tomorrow 2>/dev/null; then
  exit 1
fi
