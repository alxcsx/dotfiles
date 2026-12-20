#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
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
ln -s "$tmp/gone" "$tmp/gate/requests/req-0.req.json"
echo '{"at":1,"event":"report","name":"quick-x","text":"done"}' >"$tmp/state/agents/history.jsonl"

for c in omp agy claude; do printf '#!/bin/sh\nexit 1\n' >"$tmp/$c" && chmod +x "$tmp/$c"; done

out=$(PATH="$tmp:$PATH" XDG_STATE_HOME="$tmp/state" AGENT_GATE_DIR="$tmp/gate" AGENT_GATE_HC="$tmp/hc" \
  "$root/ai/bin/agent-board" --json)
jq -e '.tasks[0].task == "say hi" and .waiting[0].message == "which file?"
  and .permissions[0].id == "req-1" and .history[0].event == "report"
  and .runs[0].address == "t1" and .runs[0].name == "quick-x"' >/dev/null <<<"$out"

cat >"$tmp/hc" <<'EOS'
#!/bin/sh
case "$1" in
ls) echo '{"terminals":[{"address":"t1"},{"address":"t2"},{"address":"ssh/x"}]}' ;;
get)
  if [ "$2" = t1 ]; then
    echo '{"address":"t1","name":"same","labels":{"ask":"1","run_id":"run-a","role":"worker","agent":"omp","model":"sonnet","project":"demo","project_id":"pid-a","worktree":"/repo/a","cwd":"/repo/a","task":"A task"},"parent":"p1","status":{"state":"working"},"created_ms":1700000000000}'
  else
    echo '{"address":"t2","name":"same","labels":{"ask":"1","run_id":"run-b","role":"reviewer","agent":"omp","model":"opus","task":"B task"},"parent":"p2","status":{"state":"blocked","kind":"question","msg":"wait"},"created_ms":1700000001000}'
  fi
  ;;
esac
EOS
chmod +x "$tmp/hc"
cat >"$tmp/state/agents/history.jsonl" <<'EOF'
not json
{"at":10,"event":"start","name":"same","run_id":"run-a","task":"A task","role":"worker","model":"omp:sonnet","project":"demo","project_id":"pid-a","worktree":"/repo/a","cwd":"/repo/a","parent":"p1","accept_n":2}
{"at":11,"event":"report","name":"same","run_id":"run-b","text":"old report B","acceptance":{"passed":1,"total":2,"results":[{"index":1,"status":"fail","command":"test one"}]},"delivered":true}
{"at":12,"event":"done","name":"same","run_id":"run-b","text":"closed"}
{"at":13,"event":"report","name":"same","text":"legacy report before start","delivered":false}
{"at":14,"event":"start","name":"same","run_id":"run-c","task":"C task","role":"worker","model":"omp:haiku","accept_n":3}
{"at":15,"event":"report","name":"same","run_id":"run-c","text":"CHECKS 3/3","checks":[3,3],"delivered":false}
{"at":16,"event":"exit","name":"same","run_id":"run-c","code":7}
{"at":17,"event":"start","name":"legacy-one","text":"old task","role":"worker","model":"omp:sonnet","project":"old","worktree":"/old","accept_n":4}
{"at":18,"event":"report","name":"legacy-one","text":"legacy done","checks":[2,2],"delivered":true}
EOF

out=$(PATH="$tmp:$PATH" XDG_STATE_HOME="$tmp/state" AGENT_GATE_DIR="$tmp/gate" AGENT_GATE_HC="$tmp/hc" \
  "$root/ai/bin/agent-board" --json)
jq -e '
  (.runs | length == 5) and
  (.runs[0].id == "run-a" and .runs[0].address == "t1" and .runs[0].state == "working") and
  (.runs[1].id == "run-b" and .runs[1].address == "t2" and .runs[1].state == "blocked") and
  ([.runs[] | select(.id == "run-c")][0].state == "exited") and
  ([.runs[] | select(.id == "run-c")][0].exit_code == 7) and
  ([.runs[] | select(.id == "run-c")][0].acceptance.passed == 3) and
  ([.runs[] | select(.id == "run-c")][0].acceptance.results == []) and
  ([.runs[] | select(.id == "legacy:legacy-one")][0].acceptance.passed == 2) and
  ([.runs[] | select(.id == "legacy:legacy-one")][0].acceptance.results == []) and
  ([.runs[] | select(.id == "legacy:legacy-one")][0].accept_n == null) and
  ([.runs[] | select(.id == "run-a")][0].started_at == 10) and
  ([.runs[] | select(.id == "run-b")][0].report == "old report B") and
  ([.runs[] | select(.id == "run-b")][0].state == "blocked") and
  ([.runs[] | select(.id == "run-b")][0].ended_at == null)
' >/dev/null <<<"$out"

jq -e '
  ([.runs[] | select(.id == "run-a" or .id == "run-b")] | all(.address != null)) and
  ([.runs[] | select(.id == "legacy:legacy-one" or .id == "legacy:same")] | all(.address == null)) and
  ([.runs[] | select(.name == "same") | .id] | sort == ["legacy:same","run-a","run-b","run-c"])
' >/dev/null <<<"$out"

# Sixteen distinct legacy starts exercise the recent-run limit and malformed-tail resilience.
cat >"$tmp/state/agents/history.jsonl" <<'EOF'
{"at":100,"event":"start","name":"old-1","task":"one"}
EOF
for i in $(seq 2 16); do
  printf '{"at":%s,"event":"start","name":"old-%s","task":"task-%s"}\n' "$((100 + i))" "$i" "$i" >>"$tmp/state/agents/history.jsonl"
done
printf '{"at":117,"event":"report","name":"old-16","text":"' >>"$tmp/state/agents/history.jsonl"

out=$(PATH="$tmp:$PATH" XDG_STATE_HOME="$tmp/state" AGENT_GATE_DIR="$tmp/gate" AGENT_GATE_HC="$tmp/hc" \
  "$root/ai/bin/agent-board" --json)
jq -e '(.runs | length == 17) and
  ([.runs[].id] | unique | length == 17) and
  ([.runs[] | select(.address != null)] | length == 2)' >/dev/null <<<"$out"

echo ok
