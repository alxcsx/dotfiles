#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
hook() { env -u ASK_PARENT XDG_STATE_HOME="$tmp/state" HC_TERMINAL_ID=t "$root/ai/bin/agent-context" "$@"; }
prompt() {
  hook <<<"{\"hook_event_name\":\"UserPromptSubmit\",\"session_id\":\"$1\",\"tokens\":${2:-1},\"cwd\":\"$PWD\",\"prompt\":\"continue with the handoff\"}"
}
echo '{"message":{"usage":{"input_tokens":5,"cache_read_input_tokens":120000}}}' >"$tmp/t.jsonl"
stop='{"hook_event_name":"Stop","session_id":"s","transcript_path":"'$tmp'/t.jsonl"}'

[[ $(hook <<<"$stop") == *120k* ]]
[ -z "$(hook <<<"$stop")" ]
git init -q "$tmp/project"
cd "$tmp/project"
mkdir -p frontend/src backend .agents/handoff
echo '# Report from implement-1234' >.agents/handoff/implement-1234.md
[ -z "$(prompt empty)" ]
[[ $(hook handoff) == *'No matching'* ]]
[[ $(prompt urgent 160000) == *'agent-context save'* ]]
[[ $(prompt urgent 160000) == *'agent-context save'* ]]

# A single old note remains discoverable until the task is finished.
echo '# Migrate billing' >.agents/handoff/session.md
touch -t 202001010000 .agents/handoff/session.md
single=$(cd frontend && prompt one)
default='Default for an unspecified continuation: '
[[ $single == *"$default../.agents/handoff/session.md"* ]]
[ -z "$(prompt one)" ]
rm .agents/handoff/session.md

# Concurrent sessions may even choose the same task slug.
(cd frontend && hook save login <<<$'# Login screen\nFix focus trap') >"$tmp/ui" &
ui=$!
(cd backend && hook save login <<<$'# Login API\nRefresh cookie') >"$tmp/api" &
api=$!
wait "$ui"
wait "$api"
[ ! "frontend/$(<"$tmp/ui")" -ef "backend/$(<"$tmp/api")" ]
both=$(prompt both)
[[ $both == *'Pending handoffs: 2'* && $both != *"$default"* && $both != *'Refresh cookie'* ]]
near=$(cd frontend/src && prompt near)
[[ $near == *"$default../$(<"$tmp/ui")"* && $near == *'Login screen'*'Login API'* ]]
search=$(cd frontend && hook handoff LOGIN cookie)
[[ $search == *'Login API'* && $search != *'Login screen'* ]]
[[ $(hook handoff 'FoCuS trap') == *'Login screen'* ]]
[[ $(hook handoff absent) == *'No matching'* ]]
git init -q frontend/nested
[ -z "$(cd frontend/nested && prompt nested)" ]
if hook save ../outside <<<bad 2>/dev/null; then exit 1; fi
rm "backend/$(<"$tmp/api")"
[[ $(prompt remaining) == *"$default.agents/handoff/"*'Login screen'* ]]
(cd frontend && hook save profile <<<'# Edit profile') >/dev/null
ambiguous=$(cd frontend && prompt ambiguous)
[[ $ambiguous == *'ask which task'* && $ambiguous != *"$default"* ]]
[[ $(hook <<<'{"hook_event_name":"PostToolUse","tool_name":"ExitPlanMode"}') == *'ask auto'* ]]

# Only pending notes appear on startup. A flag needs a reason and is reversible.
ui_path=$(cd frontend && realpath "$(<"$tmp/ui")")
id=${ui_path%.md}
id=${id##*-}
cp "$ui_path" "$tmp/original"
for state in stale invalid unknown; do
  if hook mark "$id" "$state" 2>/dev/null; then exit 1; fi
done
if hook mark implement-1234 'done' 2>/dev/null; then exit 1; fi
hook mark "$id" stale 'API changed' >/dev/null
[[ $(prompt flagged) == *"$default"*'Edit profile'* ]]
[[ $(hook handoff login) == *'No matching'* ]]
review=$(hook review)
[[ $review == *'[stale '* && $review == *'API changed'* && $review == *'[pending]'* && $review != *'Report from'* ]]
[[ $(hook cleanup) == *'Nothing eligible'* ]]
hook mark "$ui_path" pending >/dev/null
cmp "$ui_path" "$tmp/original"
[[ $(hook handoff login) == *'Login screen'* ]]

# Age starts at completion, not at creation or the last filesystem touch.
touch -t 202001010000 "$ui_path"
hook mark "$id" 'done' >/dev/null
touch -t 202001010000 "$ui_path"
[[ $(hook cleanup) == *'Nothing eligible'* ]]
old=$(hook save old <<<'# Retired feature')
hook mark "$old" 'done' >/dev/null
sed -i 's/^Handoff status: done .*/Handoff status: done 1600000000/' "$old"
hook mark "$old" 'done' >/dev/null
invalid=$(hook save duplicate <<<'# Duplicate task')
hook mark "$invalid" invalid 'Already covered' >/dev/null
stale=$(hook save investigate <<<'# Recheck')
hook mark "$stale" stale 'Needs review' >/dev/null
preview=$(hook cleanup <<<DELETE)
[[ $preview == *'Retired feature'* && $preview == *'Already covered'* && $preview == *'Preview only'* ]]
[[ $preview != *'Login screen'* && $preview != *'Recheck'* && $preview != *'Edit profile'* ]]
[[ -f $old && -f $invalid ]]

# Exercise real terminal confirmation, including a restore during the preview.
env -u ASK_PARENT python3 - "$root/ai/bin/agent-context" "$invalid" <<'PY'
import os, pty, select, subprocess, sys
from pathlib import Path

tool, path = sys.argv[1:]
for answer in (b"no\n", b"DELETE\n"):
    master, slave = pty.openpty()
    with subprocess.Popen([tool, "cleanup"], stdin=slave, stdout=slave) as proc:
        try:
            preview = b""
            while b"Type DELETE" not in preview:
                assert select.select([master], [], [], 3)[0], preview
                preview += os.read(master, 4096)
            assert b"Duplicate task" in preview and b"Retired feature" in preview
            if answer == b"DELETE\n":
                subprocess.run([tool, "mark", path, "pending"], check=True, stdout=subprocess.DEVNULL)
            os.write(master, answer)
            assert proc.wait(timeout=3) == 0
        finally:
            if proc.poll() is None:
                proc.kill()
            os.close(master)
            os.close(slave)
    assert Path(path).exists()
PY
[[ ! -e $old && -f $ui_path && -f $stale && -f $invalid ]]
[[ $(hook handoff) == *'Duplicate task'* ]]
[[ $(hook cleanup) == *'Nothing eligible'* ]]
echo ok
