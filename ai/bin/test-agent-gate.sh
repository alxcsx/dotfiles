#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
gate="$root/ai/bin/agent-gate"
ask="$root/ai/bin/ask"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# Fake hc binary that records notifications and exits 0.
fake_hc="$tmp/hc"
cat >"$fake_hc" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"$FAKE_HC_LOG"
EOF
chmod +x "$fake_hc"

unset HC_TERMINAL_ID ASK_PARENT ASK_WORKSPACE ASK_READONLY ASK_SPEC_FILES ASK_BASE
export AGENT_GATE_DIR="$tmp/gate"
export AGENT_GATE_HC="$fake_hc"
export AGENT_GATE_TIMEOUT=5
export FAKE_HC_LOG="$tmp/hc.log"

# 1. Direct sudo is always denied (even without ASK_PARENT).
out=$(printf '{"tool_name":"Bash","tool_input":{"command":"sudo apt update"}}' | "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
grep -q 'privileged-request' <<<"$out"

# 2. privileged-request is allowed.
out=$(printf '%s' '{"tool_name":"bash","tool_input":{"command":"privileged-request run \"install pkg\""}}' | "$gate" --client omp)
jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"

# 3. Read-only spec blocks writes.
out=$(printf '%s' '{"tool_name":"write","tool_input":{"path":"foo.txt"}}' | ASK_PARENT=t1 ASK_READONLY=1 "$gate" --client omp)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

# 4. git push escalates to orchestrator and succeeds when approved via `ask --allow`.
(
  for _ in {1..40}; do
    req=$(find "$AGENT_GATE_DIR/requests" -name '*.req.json' 2>/dev/null | head -n1 || true)
    if [ -n "$req" ]; then
      id=$(basename "$req" .req.json)
      "$ask" --allow "$id" "push ok" >/dev/null
      exit 0
    fi
    sleep 0.1
  done
  exit 1
) &
approver=$!

out=$(printf '%s' '{"tool_name":"Bash","tool_input":{"command":"git push origin main"}}' | ASK_PARENT=t1 "$gate" --client claude)
wait "$approver"
jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"
grep -q 'PERM_REQUEST(' "$FAKE_HC_LOG"

# 5. Orchestrator denial returns deny + reason.
(
  for _ in {1..40}; do
    req=$(find "$AGENT_GATE_DIR/requests" -name '*.req.json' 2>/dev/null | head -n1 || true)
    if [ -n "$req" ]; then
      id=$(basename "$req" .req.json)
      "$ask" --deny "$id" "not ready" >/dev/null
      exit 0
    fi
    sleep 0.1
  done
  exit 1
) &
denier=$!

out=$(printf '%s' '{"tool_name":"bash","tool_input":{"command":"git push origin main"}}' | ASK_PARENT=t1 "$gate" --client omp)
wait "$denier"
jq -e '.hookSpecificOutput.permissionDecision == "deny" and .hookSpecificOutput.permissionDecisionReason == "not ready"' >/dev/null <<<"$out"

# 6. A worker may reply to its own orchestrator (trusted call is allowed).
out=$(printf '%s' '{"tool_name":"Bash","tool_input":{"command":"ask --reply \"Done; git push worked, sudo not needed, curl ok\""}}' | ASK_PARENT=t72 "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"

# 6b. Workers cannot approve requests, start agents or leave the project.
for c in 'ask --allow req-1' 'ask omp do-it' 'hc send t9 hi' 'cd / && ls'; do
  out=$(jq -n --arg c "$c" '{tool_name:"bash",tool_input:{command:$c}}' | ASK_PARENT=t1 "$gate" --client omp)
  jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
done

# 6c. apply_patch targets outside the project are denied.
out=$(jq -n '{tool_name:"apply_patch",tool_input:{command:"*** Begin Patch\n*** Add File: /etc/x\n+a\n*** End Patch"}}' | ASK_PARENT=t1 "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

# 6d. Routine shell commands are left to the client's own approval.
out=$(printf '%s' '{"tool_name":"bash","tool_input":{"command":"make build"}}' | ASK_PARENT=t1 "$gate" --client omp)
[ -z "$out" ]

# 7. Command substitution or chaining on internal tools is NOT bypassed.
out=$(printf '%s' '{"tool_name":"Bash","tool_input":{"command":"ask --reply \"$(sudo id)\""}}' | ASK_PARENT=t1 "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

out=$(printf '%s' '{"tool_name":"Bash","tool_input":{"command":"privileged-request check && sudo id"}}' | ASK_PARENT=t1 "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

# 9. Direct terminal control is denied inside Herdr, delegated or not.
out=$(printf '%s' '{"tool_name":"Bash","tool_input":{"command":"hc send t9 hi"}}' | HC_TERMINAL_ID=t1 "$gate" --client claude)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

# 10. Look-alike binaries and wrapped launches are not trusted.
out=$(printf '%s' '{"tool_name":"bash","tool_input":{"command":"/tmp/x/ask --pending"}}' | ASK_PARENT=t1 "$gate" --client omp)
[ -z "$out" ] || jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
out=$(printf '%s' '{"tool_name":"bash","tool_input":{"command":"  env X=1 ask omp hi"}}' | ASK_PARENT=t1 "$gate" --client omp)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"

# 11. Spec glob matching: 20 new files under x/** raise 0 permission requests and log writes.
proj="$tmp/proj"
mkdir -p "$proj/x/sub" "$proj/other"
proj=$(cd "$proj" && pwd -P)
export XDG_STATE_HOME="$tmp/state"
mkdir -p "$XDG_STATE_HOME/agents"
worker_name="impl-proj-1234"
jq -cn --argjson at "$(date +%s)" --arg name "$worker_name" \
  '{at:$at,event:"start",name:$name,role:"implement",model:"omp:test-model",text:"test"}' \
  >>"$XDG_STATE_HOME/agents/history.jsonl"
: >"$FAKE_HC_LOG"

for i in $(seq 1 18); do
  p="x/nested/dir$i/File$i.cs"
  [ "$i" -eq 1 ] && p="./x/.gitignore"
  [ "$i" -eq 2 ] && p="$proj/x/sub/Abs.csproj"
  out=$(jq -n --arg p "$p" --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:$p}}' |
    ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" ASK_SPEC_NAME="test-spec" ASK_WORKER_NAME="$worker_name" \
      "$gate" --client omp)
  jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"
done
# Bare filename resolved against subdir cwd inside x/
for f in Bare1.cs Bare2.cs; do
  out=$(jq -n --arg p "$f" --arg cwd "$proj/x/sub" '{tool_name:"edit",cwd:$cwd,tool_input:{path:$p}}' |
    ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" ASK_SPEC_NAME="test-spec" ASK_WORKER_NAME="$worker_name" \
      "$gate" --client omp)
  jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"
done
[ ! -s "$FAKE_HC_LOG" ]
[ "$(wc -l <"$proj/.agents/handoff/test-spec.writes.log" | tr -d ' ')" = "20" ]

# 12. Write outside x/** raises exactly 1 request with a resolved absolute path.
(
  for _ in {1..40}; do
    req=$(find "$AGENT_GATE_DIR/requests" -name '*.req.json' 2>/dev/null | head -n1 || true)
    if [ -n "$req" ]; then
      req_path=$(jq -r '.path' "$req")
      [ "$req_path" = "$proj/other/outside.txt" ]
      id=$(basename "$req" .req.json)
      "$ask" --deny "$id" "out of scope" >/dev/null
      exit 0
    fi
    sleep 0.1
  done
  exit 1
) &
oos_decider=$!

out=$(jq -n --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:"other/outside.txt"}}' |
  ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" ASK_SPEC_NAME="test-spec" ASK_WORKER_NAME="$worker_name" \
    "$gate" --client omp)
wait "$oos_decider"
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
[ "$(grep -c 'PERM_REQUEST(' "$FAKE_HC_LOG")" = "1" ]
grep -q "$proj/other/outside.txt" "$FAKE_HC_LOG"

# 13. agent:// URIs are harness-internal: auto-allowed with 0 prompts, traversal denied.
: >"$FAKE_HC_LOG"
for uri in agent://Main agent://Stats agent://19503 agent://task/23575; do
  out=$(jq -n --arg p "$uri" --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:$p}}' |
    ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" ASK_READONLY=1 \
      "$gate" --client omp)
  jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"
done
out=$(jq -n --arg p "agent://../etc/passwd" --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:$p}}' |
  ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" \
    "$gate" --client omp)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
[ ! -s "$FAKE_HC_LOG" ]

# 14. ASK_OUT_OF_SCOPE=deny returns an immediate error listing allowed globs without prompting.
out=$(jq -n --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:"other/nope.txt"}}' |
  ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES=$'x/**\ndocs/*.md' ASK_OUT_OF_SCOPE=deny \
    "$gate" --client omp)
jq -e '.hookSpecificOutput.permissionDecision == "deny"' >/dev/null <<<"$out"
grep -q 'Allowed: x/\*\*, docs/\*\.md' <<<"$out"
[ ! -s "$FAKE_HC_LOG" ]

# 15. ASK_AUTOALLOW=0 prompts even for in-scope writes.
(
  for _ in {1..40}; do
    req=$(find "$AGENT_GATE_DIR/requests" -name '*.req.json' 2>/dev/null | head -n1 || true)
    if [ -n "$req" ]; then
      id=$(basename "$req" .req.json)
      "$ask" --allow "$id" "ok" >/dev/null
      exit 0
    fi
    sleep 0.1
  done
  exit 1
) &
manual_approver=$!

out=$(jq -n --arg cwd "$proj" '{tool_name:"write",cwd:$cwd,tool_input:{path:"x/manual.txt"}}' |
  ASK_PARENT=t1 ASK_WORKSPACE="$proj" ASK_BASE="$proj" ASK_SPEC_FILES="x/**" ASK_AUTOALLOW=0 \
    "$gate" --client omp)
wait "$manual_approver"
jq -e '.hookSpecificOutput.permissionDecision == "allow"' >/dev/null <<<"$out"
grep -q 'PERM_REQUEST(' "$FAKE_HC_LOG"

# 16. ask --stats shows count of auto-allowed vs prompted writes (20/1).
stats_out=$("$ask" --stats)
grep -q 'writes(auto/ask)' <<<"$stats_out"
grep -q '20/1' <<<"$stats_out"

# 17. ask spec_task preamble includes absolute path + agent:// guidance.
preamble=$(python3 -c '
import importlib.machinery, importlib.util
loader = importlib.machinery.SourceFileLoader("ask_mod", "'"$ask"'")
spec = importlib.util.spec_from_loader("ask_mod", loader)
mod = importlib.util.module_from_spec(spec)
loader.exec_module(mod)
print(mod.spec_task({"goal": "test", "files": ["x/**"], "accept": ["true"]}))
')
grep -q 'Never write to agent:// URIs' <<<"$preamble"
grep -q 'absolute path' <<<"$preamble"
