#!/usr/bin/env bash

if false; then
  source "../dot.sh"
fi

systemd_enable tailscaled

TS_OPERATOR="${SUDO_USER:-$USER}"
TS_FLAGS=(--operator="$TS_OPERATOR" --ssh --hostname="$(dot_host)")

if tailscale status >/dev/null 2>&1; then
  step --skip-if '(prefs=$(tailscale debug prefs 2>/dev/null) || exit 1; printf "%s" "$prefs" | grep -Eq "\"OperatorUser\"[[:space:]]*:[[:space:]]*\"$TS_OPERATOR\"" && printf "%s" "$prefs" | grep -Eq "\"RunSSH\"[[:space:]]*:[[:space:]]*true")' \
    "Sync Tailscale configuration" sudo tailscale set --operator="$TS_OPERATOR" --ssh
elif [[ -n "$TAILSCALE_AUTHKEY" ]]; then
  step --skip-if 'tailscale status >/dev/null 2>&1' \
    "Authenticate Tailscale via auth-key" sudo tailscale up --auth-key="$TAILSCALE_AUTHKEY" "${TS_FLAGS[@]}"
else
  step --skip-if 'tailscale status >/dev/null 2>&1' -I \
    "Authenticate Tailscale via login URL" sudo tailscale up "${TS_FLAGS[@]}"
fi

systemd_enable sshd

step --skip-if 'cmp -s "$MODULE_DIR/10-server-lid.conf" /etc/systemd/logind.conf.d/10-server-lid.conf 2>/dev/null' \
  "Install logind server power config" \
  sudo install -Dm644 "$MODULE_DIR/10-server-lid.conf" /etc/systemd/logind.conf.d/10-server-lid.conf

systemd_reload systemd-logind

if [[ -f /etc/kernel/cmdline ]] && ! grep -q "consoleblank=" /etc/kernel/cmdline; then
  step --skip-if 'grep -q "consoleblank=" /etc/kernel/cmdline' \
    "Add consoleblank=60 to /etc/kernel/cmdline" \
    sudo sed -i 's/$/ consoleblank=60/' /etc/kernel/cmdline
  step "Regenerate UKI initramfs" sudo mkinitcpio -P
fi

SERVER_BIN_DIR="$DOT_BIN_DIR"
SERVER_UNITS="$DOT_UNITS_DIR"

submodule_ready() {
  local sub="$1" file unit
  shift
  for file in "$@"; do
    [ "$SERVER_BIN_DIR/$file" -ef "$MODULE_DIR/$sub/$file" ] || return 1
  done
  shopt -s nullglob
  local units=("$MODULE_DIR/$sub"/*.service "$MODULE_DIR/$sub"/*.timer)
  shopt -u nullglob
  for unit in "${units[@]}"; do
    [ "$SERVER_UNITS/$(basename "$unit")" -ef "$unit" ] || return 1
  done
}

install_server_submodule() {
  local sub="$1" label="$2"
  shift 2
  submodule_ready "$sub" "$@" && return 0
  ask_yn "Install $sub submodule ($label)?" n || return 0

  link_files "$MODULE_DIR/$sub" "$SERVER_BIN_DIR" "$@"
  link_units "$MODULE_DIR/$sub" --user
}

install_server_submodule "network" "Cloudflare DDNS, WAN check, file share" \
  cloudflare-ddns.py wan-check share

install_server_submodule "backup" "Restic off-site backup, btrfs snapshots, weekly scan" \
  backup.sh btrfs-snapshot.sh maintenance-scan.sh

static_sites_ready() {
  local q
  shopt -s nullglob
  local quadlets=("$MODULE_DIR/static-sites"/*.container)
  shopt -u nullglob
  ((${#quadlets[@]})) || return 1
  for q in "${quadlets[@]}"; do
    [ "$DOT_CONFIG_DIR/containers/systemd/$(basename "$q")" -ef "$q" ] || return 1
  done
}

if ! static_sites_ready; then
  if ask_yn "Install static-sites submodule (Caddy + File Browser Quadlets)?" n; then
    QUADLET_DIR="$DOT_CONFIG_DIR/containers/systemd"
    for q in "$MODULE_DIR/static-sites"/*.container; do
      [ -e "$q" ] || continue
      link_file "$q" "$QUADLET_DIR/$(basename "$q")"
    done
    systemd_reload --user
  fi
fi

# The public domain is machine-local (never committed): Caddy reads it from this env file.
static_sites_env="$DOT_CONFIG_DIR/static-sites/env"
if static_sites_ready && [ ! -f "$static_sites_env" ]; then
  static_sites_domain=$(ask_input "Static sites domain (sites served at <name>.<domain>)" "")
  if [ -n "$static_sites_domain" ]; then
    mkdir -p "$(dirname "$static_sites_env")"
    printf 'STATIC_SITES_DOMAIN=%s\n' "$static_sites_domain" >"$static_sites_env"
    chmod 600 "$static_sites_env"
  else
    warn "Create $static_sites_env with STATIC_SITES_DOMAIN=<domain>; static-sites.service will not start without it"
  fi
fi

# Maintenance console: tty1 login runs the tmux `maint` session (see maint_console/README.md).
link_files "$MODULE_DIR/maint_console/bin" "$DOT_BIN_DIR" maint
link_shell_module maint_console "$MODULE_DIR/maint_console"
