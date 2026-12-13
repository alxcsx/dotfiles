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
echo ok
