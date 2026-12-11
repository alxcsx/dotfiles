#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
bin="$root/ai/bin/agent-analytics"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

cat >"$tmp/history.jsonl" <<'EOF'
{"at":1000,"event":"start","name":"imp-1","role":"implement","model":"omp:test/a","quota":{"5h":0.80}}
{"at":1120,"event":"report","name":"imp-1","text":"CHECKS 2/2\nok","checks":[2,2],"turns":6,"accept_s":4.2,"quota":{"5h":0.75}}
{"at":1200,"event":"start","name":"imp-2","role":"implement","model":"omp:test/a","quota":{"5h":0.75}}
{"at":1300,"event":"done","name":"imp-2","text":"closed","turns":2}
{"at":1400,"event":"start","name":"imp-3","role":"implement","model":"omp:test/a"}
{"at":1410,"event":"gate","name":"imp-3","client":"omp","tool":"bash","decision":"deny","reason":"Project boundary","wait_s":0}
{"at":1420,"event":"gate","name":"imp-3","client":"omp","tool":"bash","decision":"deny","reason":"Project boundary","wait_s":0}
{"at":1430,"event":"gate","name":"imp-3","client":"omp","tool":"bash","decision":"deny","reason":"Project boundary","wait_s":0}
{"at":1450,"event":"start","name":"imp-4","role":"implement","model":"omp:test/a","routed":"auto"}
{"at":1460,"event":"exit","name":"imp-4","text":"exit 1","code":1}
{"at":1445,"event":"grade","name":"imp-1","grade":"partial","by":"rev-1","text":"missing test"}
{"at":1440,"event":"verify","name":"spec-1","text":"1/1","passed":1,"total":1,"duration_s":2.5,"failed":[]}
EOF

json_out=$(AGENT_ANALYTICS_HISTORY="$tmp/history.jsonl" "$bin" --json)
python3 - "$json_out" <<'PY'
import json, sys
d = json.loads(sys.argv[1])
m = d["models"][0]
assert m["started"] == 4 and m["exited"] == 1 and m["reported"] == 1 and m["done"] == 1, m
assert m["p50_s"] == 120 and m["avg_turns"] == 6.0 and m["avg_accept_s"] == 4.2, m
assert abs(m["avg_quota_drop_pct"]["5h"] - 5.0) < 0.01, m
assert m["grades"] == {"partial": 1} and m["quality_pct"] == 0.0, m
assert d["gate"]["denied"] == 3 and d["verify"]["passed"] == 1, d
assert d["gate"]["avg_wait_s"] == 0.0 and d["gate"]["max_wait_s"] == 0, d["gate"]
assert len(d["suggestions"]) >= 2, d["suggestions"]
print("test-agent-analytics: ok")
PY
