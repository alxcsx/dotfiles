#!/usr/bin/env bash
# name:		unix_base.install.sh
# desc:		Shared Unix base setup (Linux systemd-resolved stub).
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

if is_os linux; then
  systemd_enable systemd-resolved
  if [ "$(readlink -f /etc/resolv.conf)" != "/run/systemd/resolve/stub-resolv.conf" ]; then
    step --skip-if '[ "$(readlink -f /etc/resolv.conf 2>/dev/null)" = "/run/systemd/resolve/stub-resolv.conf" ]' \
      "Point /etc/resolv.conf to systemd-resolved stub" \
      sudo ln -sf /run/systemd/resolve/stub-resolv.conf /etc/resolv.conf
    step --run-if 'systemctl is-active --quiet tailscaled' \
      "Restart tailscaled for systemd-resolved DNS" \
      sudo systemctl restart tailscaled
    step --run-if 'systemctl is-active --quiet NetworkManager' \
      "Restart NetworkManager for systemd-resolved DNS" \
      sudo systemctl restart NetworkManager
  fi
fi
