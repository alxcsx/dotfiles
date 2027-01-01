#!/usr/bin/env bash
# Tests arch/server/healthguard/healthguard with a fake podman.
set -euo pipefail
HG="$(cd "$(dirname "$0")/.." && pwd)/healthguard/healthguard"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin"; LOG="$TMP/calls"; : >"$LOG"
cat >"$TMP/bin/podman" <<'P'
#!/usr/bin/env bash
case "$1" in
  ps) shift; echo "$*" >>"$LOG"; echo demo1; echo demo2; echo stopped1 ;;
  inspect)
    for a; do n=$a; done
    if [ "$n" = stopped1 ]; then echo "exited unhealthy"; else echo "running ${HEALTH:-unhealthy}"; fi ;;
  restart) echo "restart $2" >>"$LOG" ;;
esac
P
chmod +x "$TMP/bin/podman"
run() { PATH="$TMP/bin:$PATH" LOG="$LOG" STATE="$TMP/state" CAP=2 HEALTH="${1:-unhealthy}" bash -c "sed 's#^export PATH=.*#export PATH=\"$TMP/bin:\$PATH\"#' '$HG' | bash"; }
fail() { echo "FAIL: $1"; exit 1; }
run >/dev/null; grep -q 'label=io.server.healthguard=true' "$LOG" || fail "label filter"
[ "$(grep -c '^restart' "$LOG")" = 2 ] || fail "unhealthy -> restart"
if grep -q '^restart stopped1' "$LOG"; then fail "stopped container restarted"; fi
: >"$LOG"; run >/dev/null; run >/dev/null
[ "$(grep -c '^restart' "$LOG")" = 2 ] || fail "cap (2/h per container) not enforced"
: >"$LOG"; run healthy >/dev/null; [ "$(grep -c '^restart' "$LOG")" = 0 ] || fail "healthy restarted"
: >"$LOG"; run >/dev/null; [ "$(grep -c '^restart' "$LOG")" = 2 ] || fail "healthy did not reset cap"
echo "healthguard_test: ok"
