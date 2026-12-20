#!/bin/bash
# name:		systemd.sh
# desc:		Systemd unit enable/reload helpers

# --- systemd ---
# systemd_enable [--user] <unit>   enable and start the unit
# systemd_reload [--user] [unit]   daemon-reload, or reload one system unit
# --user variants are skipped when there is no user session bus (SSH, CI).
_systemd_user_bus() { systemctl --user show-environment >/dev/null 2>&1; }

systemd_enable() {
  local unit
  if [[ "$1" == "--user" ]]; then
    unit="$2"
    step --run-if '_systemd_user_bus' \
      --skip-if 'systemctl --user is-enabled --quiet "$unit" 2>/dev/null && systemctl --user is-active --quiet "$unit" 2>/dev/null' \
      "Enable $unit (user)" systemctl --user enable --now "$unit"
  else
    unit="$1"
    step --skip-if 'systemctl is-enabled --quiet "$unit" 2>/dev/null && systemctl is-active --quiet "$unit" 2>/dev/null' \
      "Enable $unit" sudo systemctl enable --now "$unit"
  fi
}

systemd_reload() {
  if [[ "$1" == "--user" ]]; then
    step --run-if '_systemd_user_bus' "Reload systemd user units" systemctl --user daemon-reload
  elif [[ -n "$1" ]]; then
    step "Reload $1" sudo systemctl reload "$1"
  else
    step "Reload systemd units" sudo systemctl daemon-reload
  fi
}
