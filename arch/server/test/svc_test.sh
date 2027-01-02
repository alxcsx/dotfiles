#!/usr/bin/env bash
# Test suite for arch/server/bin/svc using temp HOME/SVC_ROOT and fake CLI tools.
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
SVC="$REPO_ROOT/arch/server/bin/svc"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

export HOME="$TMP/home"
export SVC_ROOT="$HOME/services"
export SVC_DOMAIN="example.com"
export TAILNET_IP="100.64.0.10"
FAKE_BIN="$TMP/bin"
LOG="$TMP/calls.log"
mkdir -p "$HOME/.config/restic" "$SVC_ROOT" "$FAKE_BIN"
export PATH="$FAKE_BIN:$PATH"

# State files for fake commands
FAKE_SS="$TMP/ss.out"
FAKE_PODMAN_PORT="$TMP/podman_port.out"
FAKE_TS_SERVE="$TMP/ts_serve.out"
FAKE_UFW="$TMP/ufw.out"
FAKE_CF_FAIL="$TMP/cf_fail"
FAKE_SYSTEMCTL_ACTIVE="$TMP/systemctl_active"
: >"$FAKE_SS"; : >"$FAKE_PODMAN_PORT"; : >"$FAKE_TS_SERVE"; : >"$FAKE_UFW"; : >"$LOG"
echo "active" >"$FAKE_SYSTEMCTL_ACTIVE"

cat >"$FAKE_BIN/systemctl" <<EOF
#!/usr/bin/env bash
echo "systemctl \$*" >>"$LOG"
if [ "\${1:-}" = "--user" ]; then shift; fi
case "\${1:-}" in
  is-active) cat "$FAKE_SYSTEMCTL_ACTIVE" ;;
  status) echo "● \${2:-unit} - fake status" ;;
  daemon-reload|enable|start|stop|restart) exit 0 ;;
esac
EOF
cat >"$FAKE_BIN/podman" <<EOF
#!/usr/bin/env bash
echo "podman \$*" >>"$LOG"
case "\${1:-}" in
  exec) exit 0 ;;
  port) cat "$FAKE_PODMAN_PORT" ;;
esac
EOF
cat >"$FAKE_BIN/ss" <<EOF
#!/usr/bin/env bash
echo "ss \$*" >>"$LOG"
cat "$FAKE_SS"
EOF
cat >"$FAKE_BIN/tailscale" <<EOF
#!/usr/bin/env bash
if [ "\${1:-}" = "ip" ]; then echo "$TAILNET_IP"; exit 0; fi
if [ "\${1:-}" = "serve" ] && [ "\${2:-}" = "status" ]; then cat "$FAKE_TS_SERVE"; exit 0; fi
EOF
cat >"$FAKE_BIN/ufw" <<EOF
#!/usr/bin/env bash
echo "ufw \$*" >>"$LOG"
if [ "\${1:-}" = "status" ]; then cat "$FAKE_UFW"; exit 0; fi
echo "ERROR: ufw should never be mutated by svc" >&2
exit 99
EOF
cat >"$FAKE_BIN/cloudflared" <<EOF
#!/usr/bin/env bash
echo "cloudflared \$*" >>"$LOG"
[ ! -f "$FAKE_CF_FAIL" ]
EOF
chmod +x "$FAKE_BIN"/*

pass=0 fail=0
ok()   { pass=$((pass + 1)); echo "ok: $1"; }
bad()  { fail=$((fail + 1)); echo "FAIL: $1" >&2; }
assert_ok()   { local m=$1; shift; if "$@" >/dev/null 2>&1; then ok "$m"; else bad "$m"; fi; }
assert_fail() { local m=$1; shift; if "$@" >/dev/null 2>&1; then bad "$m (expected fail)"; else ok "$m"; fi; }
assert_grep() { local m=$1 pat=$2 file=$3; if grep -qE "$pat" "$file"; then ok "$m"; else bad "$m (missing '$pat')"; fi; }

# --- 0.2: svc new uses PORTS and site.caddy, no PORT/HOST/EXPOSE ---
"$SVC" new notes systemd 58140 notes.example.com >/dev/null
assert_grep "new writes PORTS" '^PORTS="web:58140/tcp:tailnet"' "$SVC_ROOT/notes/service.conf"
if grep -qE '^(PORT|HOST|EXPOSE)=' "$SVC_ROOT/notes/service.conf"; then
  bad "new still writes legacy PORT/HOST/EXPOSE"
else
  ok "new omits legacy PORT/HOST/EXPOSE"
fi
sed -i 's/TODO one line/Personal notes/; s|ExecStart=TODO|ExecStart=/bin/true|' "$SVC_ROOT/notes/service.conf" "$SVC_ROOT/notes/units/notes.service"
"$SVC" link notes >/dev/null
assert_ok "check passes on valid notes service" "$SVC" check
assert_grep "list shows PORTS and HOSTS" 'notes.*web:58140/tcp:tailnet.*notes\.example\.com' <("$SVC" list)
"$SVC" link notes >/dev/null
[ "$(grep -cxF '~/services/notes/data' "$HOME/.config/restic/paths" || true)" = 1 ] && ok "relink does not duplicate backup path" || bad "relink duplicated backup path"

# Legacy keys rejected
cp "$SVC_ROOT/notes/service.conf" "$TMP/notes.conf.bak"
echo "PORT=58140" >>"$SVC_ROOT/notes/service.conf"
assert_fail "check rejects legacy PORT key" "$SVC" check
mv "$TMP/notes.conf.bak" "$SVC_ROOT/notes/service.conf"

# Duplicate port/proto rejected
"$SVC" new dup systemd 58140 dup.example.com >/dev/null
sed -i 's/TODO one line/Dup/; s|ExecStart=TODO|ExecStart=/bin/true|' "$SVC_ROOT/dup/service.conf" "$SVC_ROOT/dup/units/dup.service"
"$SVC" link dup >/dev/null
[ -L "$HOME/.config/systemd/user/dup.service" ] && ok "link symlinks service unit" || bad "dup.service not linked"
assert_fail "check rejects duplicate port/proto" "$SVC" check
"$SVC" unlink dup >/dev/null
[ ! -e "$HOME/.config/systemd/user/dup.service" ] && ok "unlink removes service symlink" || bad "dup.service still linked"
[ "$(grep -cxF '~/services/dup/data' "$HOME/.config/restic/paths" || true)" = 1 ] && ok "unlink keeps backup entry" || bad "unlink removed backup entry"
rm -rf "$SVC_ROOT/dup"

# --- 0.1: RUN and TIMERS lists; up/down/status act on all ---
"$SVC" new stack systemd 58141 >/dev/null
cat >"$SVC_ROOT/stack/service.conf" <<C
NAME=stack
DESC="Multi-unit stack"
KIND=systemd
RUN="stack-app stack-db"
TIMERS="stack-backup"
PORTS="app:58141/tcp:loopback"
BACKUP="data"
C
cat >"$SVC_ROOT/stack/units/stack-app.service" <<C
[Service]
ExecStart=/bin/true
C
cat >"$SVC_ROOT/stack/units/stack-db.service" <<C
[Service]
ExecStart=/bin/true
C
cat >"$SVC_ROOT/stack/units/stack-backup.service" <<C
[Service]
Type=oneshot
TimeoutStartSec=120
ExecStart=/bin/true
C
cat >"$SVC_ROOT/stack/units/stack-backup.timer" <<C
[Timer]
OnCalendar=daily
C
rm -f "$SVC_ROOT/stack/units/stack.service"
"$SVC" link stack >/dev/null
: >"$LOG"
"$SVC" up stack >/dev/null
assert_grep "up starts stack-app.service" 'systemctl --user start stack-app\.service' "$LOG"
assert_grep "up starts stack-db.service" 'systemctl --user start stack-db\.service' "$LOG"
assert_grep "up starts stack-backup.timer" 'systemctl --user start stack-backup\.timer' "$LOG"
: >"$LOG"
"$SVC" status stack >/dev/null
assert_grep "status checks all RUN+TIMERS" 'systemctl --user --no-pager status stack-backup\.timer' "$LOG"
: >"$LOG"
"$SVC" down stack >/dev/null
assert_grep "down stops stack-backup.timer" 'systemctl --user stop stack-backup\.timer' "$LOG"
assert_grep "down stops stack-app.service" 'systemctl --user stop stack-app\.service' "$LOG"
assert_grep "down stops stack-db.service" 'systemctl --user stop stack-db\.service' "$LOG"

# --- 0.6: env and env.* must be 0600 ---
install -m644 /dev/null "$SVC_ROOT/stack/env.db"
assert_fail "check fails when env.db is 0644" "$SVC" check
"$SVC" link stack >/dev/null
assert_ok "link fixes env.db to 0600 and check passes" "$SVC" check

# --- 0.8: Type=oneshot or timer-run service needs TimeoutStartSec or RuntimeMaxSec ---
cat >"$SVC_ROOT/stack/units/stack-backup.service" <<C
[Service]
Type=oneshot
ExecStart=/bin/true
C
assert_fail "check fails oneshot/timer service without timeout" "$SVC" check
cat >"$SVC_ROOT/stack/units/stack-backup.service" <<C
[Service]
Type=oneshot
RuntimeMaxSec=300
ExecStart=/bin/true
C
assert_ok "check passes when RuntimeMaxSec is set" "$SVC" check

# --- 0.5: Template symlink + *.d/ drop-in dir (glance-like service) ---
TPL_DIR="$TMP/dotfiles/arch/server/demo"
mkdir -p "$TPL_DIR"
cat >"$TPL_DIR/demo.container" <<C
[Unit]
Description=Demo dashboard
[Container]
Image=ghcr.io/example/demo:v1.0.0
PublishPort=127.0.0.1:58150:8080
C
mkdir -p "$SVC_ROOT/demo/units/demo.container.d" "$SVC_ROOT/demo/data"
install -m600 /dev/null "$SVC_ROOT/demo/env"
ln -s "$TPL_DIR/demo.container" "$SVC_ROOT/demo/units/demo.container"
cat >"$SVC_ROOT/demo/units/demo.container.d/10-instance.conf" <<C
[Container]
Volume=%h/services/demo/data:/config:Z
C
cat >"$SVC_ROOT/demo/service.conf" <<C
NAME=demo
DESC="Demo container with template and drop-in"
KIND=container
RUN=demo
PORTS="web:58150/tcp:tailnet"
BACKUP="data"
C
cat >"$SVC_ROOT/demo/site.caddy" <<C
https://demo.example.com:8446 {
	import tailnet
	reverse_proxy 127.0.0.1:58150
}
C
"$SVC" link demo >/dev/null
[ -L "$HOME/.config/containers/systemd/demo.container" ] && ok "link symlinks template unit to quadlet dir" || bad "demo.container not linked"
[ -L "$HOME/.config/containers/systemd/demo.container.d" ] && ok "link symlinks .d drop-in dir to quadlet dir" || bad "demo.container.d not linked"
assert_ok "check passes for glance-like template+drop-in service" "$SVC" check

# Broken symlink in units/ caught
ln -s "$TMP/nonexistent.service" "$SVC_ROOT/demo/units/broken.service"
assert_fail "check catches broken symlink in units/" "$SVC" check
rm -f "$SVC_ROOT/demo/units/broken.service"

# --- 0.3 & 0.4: svc audit ---
"$SVC" new game container >/dev/null
cat >"$SVC_ROOT/game/service.conf" <<C
NAME=game
DESC="Game server"
KIND=container
RUN=game
PORTS="play:25565/tcp:world voice:24454/udp:world"
BACKUP="data"
C
cat >"$SVC_ROOT/game/units/game.container" <<C
[Container]
Image=ghcr.io/example/game:v1
C
"$SVC" link game >/dev/null

cat >"$FAKE_SS" <<EOF
tcp   LISTEN 0 128 0.0.0.0:22 0.0.0.0:* users:(("sshd",pid=1,fd=3))
tcp   LISTEN 0 128 [::]:9090 [::]:* users:(("cockpit-ws",pid=2,fd=4))
tcp   LISTEN 0 128 127.0.0.1:58140 0.0.0.0:* users:(("notes",pid=3,fd=5))
tcp   LISTEN 0 128 0.0.0.0:25565 0.0.0.0:* users:(("conmon",pid=4,fd=6))
udp   UNCONN 0 0   0.0.0.0:24454 0.0.0.0:* users:(("conmon",pid=4,fd=7))
EOF
cat >"$FAKE_TS_SERVE" <<EOF
https://demo.example.com (tailnet only)
|-- / proxy tcp://127.0.0.1:8446
EOF
cat >"$FAKE_UFW" <<EOF
Status: active
25565/tcp ALLOW IN Anywhere
EOF
# 24454/udp lacks ufw rule -> audit prints privileged-request, never mutates ufw
: >"$LOG"
audit_out=$("$SVC" audit 2>&1)
if echo "$audit_out" | grep -q 'privileged-request run "ufw allow 24454/udp'; then
  ok "audit prints privileged-request for world port lacking ufw rule"
else
  bad "audit did not print privileged-request for 24454/udp: $audit_out"
fi
if grep -qE '^ufw (allow|delete)' "$LOG"; then
  bad "audit mutated ufw"
else
  ok "audit never mutates ufw"
fi

# Add missing ufw rule -> audit is completely clean
echo "24454/udp ALLOW IN Anywhere" >>"$FAKE_UFW"
assert_ok "audit passes when all listeners/serves/ufw match" "$SVC" audit

# Undeclared non-loopback listener -> fail
echo 'tcp LISTEN 0 128 0.0.0.0:9999 0.0.0.0:* users:(("rogue",pid=9,fd=3))' >>"$FAKE_SS"
assert_fail "audit flags undeclared non-loopback listener" "$SVC" audit
sed -i '/9999/d' "$FAKE_SS"

# Podman port wider than declared -> fail
echo -e "stack-db\t5432/tcp -> 0.0.0.0:58141" >"$FAKE_PODMAN_PORT"
assert_fail "audit flags podman port wider than declared loopback" "$SVC" audit
: >"$FAKE_PODMAN_PORT"

# Undeclared tailscale serve target -> fail
echo '|-- /secret proxy http://127.0.0.1:7777' >>"$FAKE_TS_SERVE"
assert_fail "audit flags undeclared tailscale serve target" "$SVC" audit
sed -i '/7777/d' "$FAKE_TS_SERVE"

# Never-expose port (58000) exposed -> fail
echo 'tcp LISTEN 0 128 0.0.0.0:58000 0.0.0.0:* users:(("llama",pid=8,fd=3))' >>"$FAKE_SS"
assert_fail "audit flags never-expose port on 0.0.0.0" "$SVC" audit
sed -i '/58000/d' "$FAKE_SS"

# --- 0.9: svc ingress ---
mkdir -p "$SVC_ROOT/cloudflared"
cat >"$SVC_ROOT/cloudflared/base.yml" <<EOF
tunnel: 00000000-0000-0000-0000-000000000000
credentials-file: /home/user/.cloudflared/tunnel.json
EOF
cat >"$SVC_ROOT/notes/ingress.yml" <<EOF
  - hostname: public.example.com
    service: http://127.0.0.1:58140
EOF
: >"$LOG"
assert_ok "ingress assembles, validates, and restarts cloudflared" "$SVC" ingress
assert_grep "config.yml includes fragment" 'hostname: public\.example\.com' "$SVC_ROOT/cloudflared/config.yml"
assert_grep "config.yml includes catch-all 404" 'service: http_status:404' "$SVC_ROOT/cloudflared/config.yml"
assert_grep "ingress validates config" 'cloudflared tunnel --config .*config\.yml(\.tmp)? ingress validate' "$LOG"
assert_grep "ingress restarts cloudflared" 'systemctl --user restart cloudflared\.service' "$LOG"

# Validation failure preserves existing config.yml and does not restart
echo "OLD_GOOD" >"$SVC_ROOT/cloudflared/config.yml"
touch "$FAKE_CF_FAIL"
: >"$LOG"
assert_fail "ingress fails when cloudflared validate fails" "$SVC" ingress
assert_grep "failed ingress preserves old config.yml" '^OLD_GOOD$' "$SVC_ROOT/cloudflared/config.yml"
if grep -q 'restart cloudflared' "$LOG"; then
  bad "failed ingress restarted cloudflared"
else
  ok "failed ingress did not restart cloudflared"
fi

# --- link keeps ~/dotfiles backed up; link/unlink leave others' units alone ---
rm -r "$HOME/.config/restic"
"$SVC" new empty external >/dev/null
sed -i 's/^BACKUP=.*/BACKUP=""/' "$SVC_ROOT/empty/service.conf"
assert_ok "link creates the missing restic directory" "$SVC" link empty
assert_grep "link keeps ~/dotfiles in restic paths" '^~/dotfiles$' "$HOME/.config/restic/paths"

"$SVC" new own systemd >/dev/null
unit="$HOME/.config/systemd/user/own.service"
echo "hand written" >"$unit"
assert_fail "link refuses a real unit file" "$SVC" link own
assert_grep "link leaves the real file" '^hand written$' "$unit"
"$SVC" unlink own >/dev/null
assert_grep "unlink leaves the real file" '^hand written$' "$unit"
echo other >"$TMP/other.service"
ln -sfn "$TMP/other.service" "$unit"
assert_fail "link refuses another service's link" "$SVC" link own
"$SVC" unlink own >/dev/null
[ "$(readlink "$unit")" = "$TMP/other.service" ] && ok "unlink leaves another link" || bad "unlink removed another link"

echo ""
echo "Summary: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
