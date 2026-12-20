#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/repo/omp" "$tmp/repo/claude" "$tmp/omp/extensions"
printf 'a: 1\ndisabledExtensions:\n  - context-file:user:X.md\n# keep\nb: 2\n' >"$tmp/repo/omp/config.yml"
echo '{"mcpServers":{"web":{"command":"x"}}}' >"$tmp/repo/mcp.json"
echo '{}' >"$tmp/repo/claude/settings.json"
touch "$tmp/omp/extensions/agent-gate.ts"
cat >"$tmp/bin/claude" <<'EOS'
#!/bin/sh
[ "$2" = list ] && echo '[{"id":"p@m","enabled":true}]'
exit 0
EOS
printf '#!/bin/sh\nexit 1\n' >"$tmp/bin/agy"
cp "$tmp/bin/agy" "$tmp/bin/omp"
chmod +x "$tmp/bin/"*

ext() { PATH="$tmp/bin:$PATH" HOME="$tmp" XDG_STATE_HOME="$tmp/state" AGENT_EXT_REPO="$tmp/repo" \
  OMP_AGENT_DIR="$tmp/omp" CLAUDE_CONFIG_DIR="$tmp/claude-home" "$root/ai/bin/agent-ext" "$@"; }

ext disable omp:mcp:web >/dev/null
ext list --json | jq -e '.[] | select(.id == "omp:mcp:web") | .enabled == false' >/dev/null
ext enable omp:mcp:web >/dev/null
ext list --json | jq -e '.[] | select(.id == "omp:mcp:web") | .enabled == true' >/dev/null
ext disable claude:plugin:p@m >/dev/null
jq -e '.enabledPlugins["p@m"] == false' "$tmp/repo/claude/settings.json" >/dev/null
if ext disable omp:extension-module:agent-gate 2>/dev/null; then exit 1; fi
if ext overlay extension-module:agent-gate 2>/dev/null; then exit 1; fi
grep -q 'mcp:web' "$(ext overlay mcp:web)"
echo ok
