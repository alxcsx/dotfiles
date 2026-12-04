#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
hook() { env -u ASK_PARENT XDG_STATE_HOME="$tmp/state" HC_TERMINAL_ID=t "$root/ai/bin/agent-context"; }
echo '{"message":{"usage":{"input_tokens":5,"cache_read_input_tokens":120000}}}' >"$tmp/t.jsonl"
stop='{"hook_event_name":"Stop","session_id":"s","transcript_path":"'$tmp'/t.jsonl"}'

hook <<<"$stop" | grep -q '120k'
[ -z "$(hook <<<"$stop")" ]
mkdir -p "$tmp/.agents/handoff" && touch "$tmp/.agents/handoff/session.md"
prompt='{"hook_event_name":"UserPromptSubmit","session_id":"p","tokens":160000,"cwd":"'$tmp'"}'
hook <<<"$prompt" | grep -q 'previous session'
hook <<<"$prompt" | grep -q 'start a new session'
hook <<<'{"hook_event_name":"PostToolUse","tool_name":"ExitPlanMode"}' | grep -q 'ask auto'
echo ok
