#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$root/ai/bin/agent-sandbox" "$tmp" <<'PY'
import importlib.machinery, importlib.util, json, os, sys
from pathlib import Path

loader = importlib.machinery.SourceFileLoader("sandbox", sys.argv[1])
spec = importlib.util.spec_from_loader("sandbox", loader)
sandbox = importlib.util.module_from_spec(spec)
loader.exec_module(sandbox)
sandbox.BIN = sandbox.STATE = Path(sys.argv[2])
outbox = sandbox.STATE / "outbox"
outbox.mkdir()
ask = sandbox.BIN / "ask"
ask.write_text("#!/bin/sh\nexit 1\n")
ask.chmod(0o700)
message = {
    "text": "CHECKS 1/2\nVERDICT pass — checked",
    "accept_s": 1.5,
    "acceptance": {
        "passed": 1,
        "total": 2,
        "results": [
            {"index": 1, "status": "passed", "command": "true"},
            {"index": 2, "status": "failed", "command": "false"},
        ],
    },
    "run_id": "packet-must-not-be-identity",
}
os.environ["ASK_RUN_ID"] = "trustedlaunch123456"
os.environ["ASK_NAME"] = "implement-dotfiles-a1b2c3d4"
packet = json.dumps(message, ensure_ascii=False).encode("utf-8") + b"\n"
report = outbox / "report-test.json"
report.write_bytes(packet)
reported = []
sandbox.relay(outbox, sandbox.STATE, {}, reported)
assert reported == [False]
assert not report.exists()
[recovery] = (sandbox.STATE / "agents/undelivered").glob("report-*.json")
assert recovery.read_bytes() == packet

history = sandbox.STATE / "agents/history.jsonl"


def journal():
    return [json.loads(line) for line in history.read_bytes().splitlines()]


[retained] = journal()
assert retained["event"] == "report"
assert retained["delivered"] is False
assert retained["report_path"] == str(recovery)
assert retained["run_id"] == os.environ["ASK_RUN_ID"]
assert retained["text"] == message["text"]
assert retained["checks"] == [1, 2]
assert retained["acceptance"] == message["acceptance"]
assert retained["accept_s"] == message["accept_s"]

# Repeating the fallback must not append another lifecycle report.
report.write_bytes(packet)
sandbox.relay(outbox, sandbox.STATE, {}, reported)
assert not report.exists()
assert journal() == [retained]
assert list(recovery.parent.glob("report-*.json")) == [recovery]

# A separate run without a trusted ID must not borrow one from the payload.
del os.environ["ASK_RUN_ID"]
invalid_metadata = dict(message, accept_s=86401, acceptance={"passed": 0, "total": 1001, "results": []})
report.write_text(json.dumps(invalid_metadata))
sandbox.relay(outbox, sandbox.STATE, {}, [])
legacy = journal()[-1]
assert "run_id" not in legacy
assert "accept_s" not in legacy
assert "acceptance" not in legacy
assert json.loads(Path(legacy["report_path"]).read_text()) == invalid_metadata
recoveries = {recovery, Path(legacy["report_path"])}

ask.write_text(
    f'#!/bin/sh\ncat > "{sandbox.STATE / "received"}"\n'
    f'printf %s "$ASK_ACCEPTANCE" > "{sandbox.STATE / "acceptance-env"}"\n'
    f'printf %s "$ASK_RUN_ID" > "{sandbox.STATE / "run-id-env"}"\n'
)
os.environ["ASK_RUN_ID"] = "differentrun123456"
os.environ["ASK_NAME"] = "implement-dotfiles-f6e5d4c3"
separate_message = dict(message, text="CHECKS 1/2\nVERDICT pass — separate run")
report.write_text(json.dumps(separate_message))
reported = []
sandbox.relay(outbox, sandbox.STATE, {}, reported)
assert reported == [True]
assert not report.exists()
assert (sandbox.STATE / "received").read_text() == separate_message["text"]
assert json.loads((sandbox.STATE / "acceptance-env").read_text()) == separate_message["acceptance"]
assert (sandbox.STATE / "run-id-env").read_text() == os.environ["ASK_RUN_ID"]

# ask exits 3 after saving and journaling its own handoff; the relay must not do it again.
own_recovery = {"event": "report", "delivered": False, "run_id": "askrecovered123456"}
ask.write_text(f'#!/bin/sh\nprintf \'%s\\n\' \'{json.dumps(own_recovery)}\' >> "{history}"\nexit 3\n')
os.environ["ASK_RUN_ID"] = own_recovery["run_id"]
os.environ["ASK_NAME"] = "implement-dotfiles-7890abcd"
reported = []
for _ in range(2):
    report.write_bytes(packet)
    sandbox.relay(outbox, sandbox.STATE, {}, reported)
    assert not report.exists()
assert reported == [False]
assert journal() == [retained, legacy, own_recovery]
assert set(recovery.parent.glob("report-*.json")) == recoveries
print("test-sandbox-relay: ok")
PY

command -v bwrap >/dev/null 2>&1 || {
  echo "skipped: no bwrap"
  exit 0
}
ws=$(mktemp -d "${XDG_CACHE_HOME:-$HOME/.cache}/sandbox-test.XXXXXX")
trap 'rm -rf "$tmp" "$ws"' EXIT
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
