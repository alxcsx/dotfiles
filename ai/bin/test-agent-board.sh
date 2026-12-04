#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/gate/requests" "$tmp/state/agents"

cat >"$tmp/hc" <<'EOS'
#!/bin/sh
case "$1" in
ls) echo '{"terminals":[{"address":"t1"}]}' ;;
get) echo '{"address":"t1","name":"quick-x","labels":{"ask":"1","task":"say hi"},"status":{"state":"blocked","kind":"question","msg":"which file?"}}' ;;
esac
EOS
chmod +x "$tmp/hc"
echo '{"id":"req-1","tag":"git-write","command":"git push"}' >"$tmp/gate/requests/req-1.req.json"
echo '{"at":1,"event":"report","name":"quick-x","text":"done"}' >"$tmp/state/agents/history.jsonl"

# Quota probes would hit real accounts: hide them behind failing stand-ins.
for c in omp agy claude; do printf '#!/bin/sh\nexit 1\n' >"$tmp/$c" && chmod +x "$tmp/$c"; done

out=$(PATH="$tmp:$PATH" XDG_STATE_HOME="$tmp/state" AGENT_GATE_DIR="$tmp/gate" AGENT_GATE_HC="$tmp/hc" \
  "$root/ai/bin/agent-board" --json)
jq -e '.tasks[0].task == "say hi" and .waiting[0].message == "which file?"
  and .permissions[0].id == "req-1" and .history[0].event == "report"' >/dev/null <<<"$out"
echo ok
