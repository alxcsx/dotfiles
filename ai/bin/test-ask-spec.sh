#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$root/ai/bin/ask" "$tmp" <<'PY'
import importlib.machinery, importlib.util, json, sys
from pathlib import Path
loader = importlib.machinery.SourceFileLoader("ask", sys.argv[1])
spec = importlib.util.spec_from_loader("ask", loader)
ask = importlib.util.module_from_spec(spec)
loader.exec_module(ask)
tmp = Path(sys.argv[2])

def load(d):
    f = tmp / "s.json"
    f.write_text(json.dumps(d))
    try:
        ask.load_spec(f)
        return True
    except SystemExit:
        return False

ok = {"goal": "g", "files": ["a"], "context": ["b"], "accept": ["true", "cd . && ls", "FOO=1 test -d ."], "criteria": ["reads well"]}
assert load(ok)
assert not load({**ok, "context": "CONTEXT.md"}), "string context"
assert not load({**ok, "accept": ["every item has a recommendation"]}), "prose accept"
assert not load({**ok, "accept": ["if then"]}), "syntax error"
assert not load({**ok, "accept": []}), "empty accept"
assert "reads well" in ask.spec_task(ok)
assert ask.pick("agy", {})[2] == "hydrogen"
assert ask.pick("review", {"agy": "ok"})[2] == "hydrogen"
assert ask.pick("review-deep", {"agy": "ok"})[2] == "neon"
print("test-ask-spec: ok")
PY

# Verify --prune and --done --all with and without HC_TERMINAL_ID
cat >"$tmp/hc" <<'EOS'
#!/bin/sh
echo "$@" >> "$MOCK_LOG"
case "$1:$2" in
  ls:--all) echo '{"terminals":[{"address":"t1"},{"address":"t2"},{"address":"t3"}]}' ;;
  ls:*) echo '{"terminals":[{"address":"t1"},{"address":"t2"}]}' ;;
  get:t1) echo '{"address":"t1","name":"done-child","parent":"p1","labels":{"ask":"1"},"status":{"state":"done"}}' ;;
  get:t2) echo '{"address":"t2","name":"busy-child","parent":"p1","labels":{"ask":"1"},"status":{"state":"working"}}' ;;
  get:t3) echo '{"address":"t3","name":"dead-child","parent":"p1","labels":{"ask":"1"},"state":"exited"}' ;;
  kill:*|rm:*) exit 0 ;;
esac
EOS
chmod +x "$tmp/hc"
MOCK_LOG="$tmp/hc.log"
export MOCK_LOG

# --prune without HC_TERMINAL_ID (board mode): kills done t1 and removes exited t3, leaves busy t2
out=$(env -u HC_TERMINAL_ID XDG_STATE_HOME="$tmp/state" AGENT_GATE_HC="$tmp/hc" "$root/ai/bin/ask" --prune)
grep -q "closed done-child" <<<"$out"
grep -q "removed dead-child" <<<"$out"
! grep -q "busy-child" <<<"$out"
grep -q "^kill t1$" "$MOCK_LOG"
grep -q "^rm t3$" "$MOCK_LOG"
! grep -q "^kill t2$" "$MOCK_LOG"

# --done --all without HC_TERMINAL_ID: kills both live tasks
: >"$MOCK_LOG"
out=$(env -u HC_TERMINAL_ID XDG_STATE_HOME="$tmp/state" AGENT_GATE_HC="$tmp/hc" "$root/ai/bin/ask" --done --all)
grep -q "closed done-child" <<<"$out"
grep -q "closed busy-child" <<<"$out"
grep -q "^kill t1$" "$MOCK_LOG"
grep -q "^kill t2$" "$MOCK_LOG"
echo "test-ask-prune: ok"
