#!/usr/bin/env bash
# name:		arch.install.sh
# desc:		Configure the Linux desktop (Hyprland + Noctalia).
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

assert is_os linux -- \
  "Not on Linux" \
  "This Module Only Works on Linux Machines"

CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}"

if ask_yn "Configure the OpenSSH server (install openssh, enable and start sshd)?" n; then
  step "Install OpenSSH" sudo pacman -S --needed --noconfirm openssh
  systemd_enable sshd
fi

systemd_enable systemd-resolved
if [ "$(readlink -f /etc/resolv.conf)" != "/run/systemd/resolve/stub-resolv.conf" ]; then
  step "Point /etc/resolv.conf to systemd-resolved stub" \
    sudo ln -sf /run/systemd/resolve/stub-resolv.conf /etc/resolv.conf
  step --run-if 'systemctl is-active --quiet tailscaled' \
    "Restart tailscaled for systemd-resolved DNS" \
    sudo systemctl restart tailscaled
  step --run-if 'systemctl is-active --quiet NetworkManager' \
    "Restart NetworkManager for systemd-resolved DNS" \
    sudo systemctl restart NetworkManager
fi

link_dir_content "$MODULE_DIR/hypr" "$CONFIG_DIR/hypr"
link_dir_content "$MODULE_DIR/noctalia" "$CONFIG_DIR/noctalia"
link_dir_content "$MODULE_DIR/satty" "$CONFIG_DIR/satty"
link_dir_content "$MODULE_DIR/fontconfig" "$CONFIG_DIR/fontconfig"
link_dir_content "$MODULE_DIR/mpv" "$CONFIG_DIR/mpv"

# Machine-specific overrides (monitors, workspaces) — hosts/<hostname>/hypr/
HOST_DIR="$MODULE_DIR/hosts/$(uname -n)"
if [[ -d "$HOST_DIR/hypr" ]]; then
  link_dir_content "$HOST_DIR/hypr" "$CONFIG_DIR/hypr"
else
  printfln "${YELLOW}[!]${NC} No host overrides for '$(uname -n)'; using generic defaults."
fi

# Mid-install auto-reloads can catch a half-linked state; end on the complete config.
step --skip-if '! command -v hyprctl >/dev/null 2>&1 || [ -z "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]' \
  "Reload Hyprland config" \
  hyprctl reload

step "Sync Noctalia settings (base + host override)" \
  "$MODULE_DIR/noctalia-state/noctalia-sync" push

link_file -m "Link noctalia-sync" \
  "$MODULE_DIR/noctalia-state/noctalia-sync" "$HOME/.local/bin/noctalia-sync"
link_dir_content "$MODULE_DIR/noctalia-state/systemd" "$CONFIG_DIR/systemd/user"

link_dir_content "$MODULE_DIR/environment.d" "$CONFIG_DIR/environment.d"
link_file -m "Link XCompose" "$MODULE_DIR/XCompose" "$HOME/.XCompose"

VIDEO_MIMES=(
  video/mp4
  video/x-matroska
  video/mkv
  video/webm
  video/x-msvideo
  video/avi
  video/quicktime
  video/mpeg
  video/x-mpeg2
  video/x-mpeg3
  video/x-m4v
  video/ogg
  video/x-theora
  video/x-theora+ogg
  video/x-flv
  video/x-ms-wmv
  video/mp2t
  video/3gpp
  video/3gpp2
  application/x-matroska
)
step --run-if 'command -v xdg-mime >/dev/null 2>&1 && [ -f /usr/share/applications/mpv.desktop ]' \
  "Set mpv as default video player" \
  xdg-mime default mpv.desktop "${VIDEO_MIMES[@]}"

systemd_reload --user
systemd_enable --user noctalia-sync.path
