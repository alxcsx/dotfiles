#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$root/ai/bin/ask" "$tmp" <<'PY'
import contextlib, importlib.machinery, importlib.util, io, json, os, subprocess, sys
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(sys.argv[1]).parent))
loader = importlib.machinery.SourceFileLoader("ask", sys.argv[1])
spec = importlib.util.spec_from_loader("ask", loader)
ask = importlib.util.module_from_spec(spec)
loader.exec_module(ask)
tmp = Path(sys.argv[2])

def load(d):
    f = tmp / "s.json"
    f.write_text(json.dumps(d))
    with contextlib.redirect_stderr(io.StringIO()) as err:
        try:
            ask.load_spec(f)
        except SystemExit:
            return err.getvalue()
    return ""

ok = {
    "goal": "g", "files": ["a"], "context": ["b"], "criteria": ["reads well"],
    "accept": ["true;", "cd . && ls", "FOO=1 test -d .", "PATH=\"$PWD:$PATH\"; local-review-check"],
}
assert not load(ok)
assert not load({**ok, "autoallow": False, "out_of_scope": "prompt"})
for overrides, expected in (
    ({"context": "CONTEXT.md"}, "context must be an array"),
    ({"files": None}, "files must be an array"),
    ({"workspace": True}, "workspace must be a non-empty string"),
    ({"accept": ["if then"]}, "invalid Bash syntax"),
    ({"accept": []}, "accept needs at least one shell command"),
    ({"autoallow": "false"}, "autoallow must be a boolean"),
    ({"out_of_scope": "approval"}, "out_of_scope must be one of"),
    ({"report_max_lines": True}, "report_max_lines must be a positive integer"),
    ({"auto_allow": False}, "unknown field: auto_allow"),
):
    assert expected in load({**ok, **overrides}), overrides
assert "reads well" in ask.spec_task(ok)
assert ask.pick("agy", {})[2] == "hydrogen"
assert ask.pick("review", {"agy": "ok"})[2] == "hydrogen"
assert ask.pick("review-deep", {"agy": "ok"})[2] == "neon"
workspace = tmp / "workspace [test]"
workspace.mkdir()
check = workspace / "local-review-check"
check.write_text("#!/bin/bash\nexit 0\n")
check.chmod(0o700)
assert not load(ok)
os.environ["XDG_STATE_HOME"] = str(tmp / "verify-state")
assert ask.verify(tmp / "s.json", workspace) == 0
assert not load({**ok, "accept": ["every item has a recommendation"]})
assert not load({**ok, "accept": ["PATH=\"$PWD\"; every item has a recommendation"]})
assert ask.verify(tmp / "s.json", workspace) == 1
bound_spec = tmp / "s.json"
marker = tmp / "verified"
bound_spec.write_text(json.dumps({**ok, "workspace": str(workspace), "accept": [f'touch "{marker}"']}))
try:
    with contextlib.redirect_stderr(io.StringIO()) as err:
        ask.verify(bound_spec, tmp)
except SystemExit:
    assert "spec is for project" in err.getvalue()
else:
    raise AssertionError("verification ran in a different workspace")
assert not marker.exists()
assert ask.verify(bound_spec, workspace) == 0
assert marker.exists()
print("test-ask-spec: ok")

def git(*args):
    subprocess.run(["git", "-C", str(workspace), *args], check=True, capture_output=True)

git("init", "-q")
git("config", "user.name", "Scope Test")
git("config", "user.email", "scope@example.invalid")
git("config", "commit.gpgsign", "false")
git("config", "core.hooksPath", os.devnull)
for name in ("tracked", "staged", "restored", "renamed"):
    (workspace / name).write_text("committed")
git("add", "--", "tracked", "staged", "restored", "renamed")
git("commit", "-qm", "initial")
for name in ("tracked", "staged", "restored", "untracked"):
    (workspace / name).write_text("before")
git("add", "--", "staged")
(workspace / "staged").write_text("worktree")
base = workspace / "subdir"
base.mkdir()
allowed = ["docs/[oa]*.md", "src/**/allowed?.txt", str(tmp / "workspace [[]test[]]" / "abs-ok")]
os.environ.update(ASK_WORKSPACE=str(workspace), ASK_BASE=str(base), ASK_SPEC_FILES="\n".join(allowed))
os.environ["ASK_BASELINE"] = json.dumps(ask.scope_snapshot(workspace, base, allowed))
assert ask.scope_note() == "SCOPE ok\n"

for name in ("docs/ok.md", "subdir/src/allowed1.txt", "abs-ok"):
    path = workspace / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("in scope")
assert ask.scope_note() == "SCOPE ok\n"

for name in ("tracked", "staged", "untracked"):
    (workspace / name).write_text("second")
git("add", "--", "staged")
(workspace / "staged").write_text("worktree")  # Only the index content has changed from baseline.
(workspace / "restored").write_text("committed")
(workspace / "renamed").rename(workspace / "renamed\nfile")
(workspace / "docs" / "nested").mkdir()
(workspace / "docs" / "nested" / "not.md").write_text("single * cannot cross /")
assert ask.scope_note() == (
    "SCOPE: outside files[]: docs/nested/not.md, renamed, 'renamed\\nfile', restored, staged, tracked, untracked\n"
)
print("test-ask-scope: ok")

never = tmp / "not-run"
commands = ["while :; do :; done", f'touch "{never}"', "true"]
os.environ["ASK_ACCEPT"] = json.dumps(commands)
with patch.object(ask, "CHECK_SECONDS", 0.2):
    summary = ask.check_accept()
assert "CHECKS 0/3 (timed out: while" in summary
assert "not run: 2; deadline expired:" in summary and "touch" in summary
assert not never.exists()
assert ask.run_accept(["true"], timeout=0) == (0, [], ["true"])
passed, failed, skipped, timed_out, execution_errors, acceptance = ask._run_accept(
    ["true", "false", "while :; do :; done"], cwd=workspace, timeout=0.2
)
assert passed == 1
assert failed == ["false"]
assert skipped == []
assert timed_out == ["while :; do :; done"]
assert execution_errors == []
assert acceptance == {
    "passed": 1,
    "total": 3,
    "results": [
        {"index": 1, "status": "passed", "command": "true"},
        {"index": 2, "status": "failed", "command": "false"},
        {"index": 3, "status": "timed_out", "command": "while :; do :; done"},
    ],
}
_passed, _failed, _skipped, _timed_out, _execution_errors, skipped_acceptance = ask._run_accept(["never-run"], timeout=0)
assert skipped_acceptance == {
    "passed": 0,
    "total": 1,
    "results": [{"index": 1, "status": "skipped", "command": "never-run"}],
}
print("test-ask-deadline: ok")

now = 20_000
statuses = {
    "recent": {"status_ms": (now - 1799) * 1000},
    "stale": {"status_ms": (now - 1800) * 1000},
    "kept-label": {"status_ms": 1000, "labels": {"keep": "1"}},
    "kept-core": {"status_ms": 1000, "keep": True},
    "unknown": {"status_ms": None},
    "resumed": {"status_ms": 1000, "status": {"state": "working"}},
}
for name in statuses:
    ask.log("start", name, "delegated", at=1)

killed = []
def fake_hc(_hc, command, *args, **kwargs):
    if command == "ls":
        out = {"terminals": [{"name": name, "address": name, "state": "idle"} for name in statuses]}
    elif command == "get":
        out = {"state": "live", "status": {"state": "idle"}, **statuses[args[0]]}
    else:
        assert command == "kill"
        killed.append(args[0])
        out = {}
    return subprocess.CompletedProcess([], 0, stdout=json.dumps(out))

with patch.object(ask, "run", fake_hc), patch.object(ask.time, "time", return_value=now):
    ask.reap_stale_runs()
assert killed == ["stale"]
print("test-ask-reaper: ok")
PY

# Verify --prune and --done --all with and without HC_TERMINAL_ID
cat >"$tmp/hc" <<'EOS'
#!/bin/sh
echo "$@" >> "$MOCK_LOG"
case "$1:$2" in
  ls:--all) echo '{"terminals":[{"address":"t1"},{"address":"t2"},{"address":"t3"}]}' ;;
  ls:*) echo '{"terminals":[{"address":"t1"},{"address":"t2"}]}' ;;
  get:t1) echo '{"address":"t1","name":"done-child","parent":"p1","labels":{"ask":"1"},"status":{"state":"done"}}' ;;
  get:t2) echo '{"address":"t2","name":"busy-child","parent":"p1","labels":{"ask":"1"},"status":{"state":"running"}}' ;;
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
