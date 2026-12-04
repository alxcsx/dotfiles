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
