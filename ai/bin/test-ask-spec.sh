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
