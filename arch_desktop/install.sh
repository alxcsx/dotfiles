#!/usr/bin/env bash
# name:		arch_desktop.install.sh
# desc:		Configure the Linux desktop (Hyprland + Noctalia).
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

CONFIG_DIR="$DOT_CONFIG_DIR"

# arch_server enables sshd itself; on a desktop the OpenSSH server is optional.
if ! systemctl is-enabled --quiet sshd 2>/dev/null &&
  ask_yn "Configure the OpenSSH server (install openssh, enable and start sshd)?" n; then
  step --skip-if 'pkg_installed openssh' \
    "Install OpenSSH" sudo pacman -S --needed --noconfirm openssh
  systemd_enable sshd
fi

link_dir_content "$MODULE_DIR/hypr" "$CONFIG_DIR/hypr"
link_dir_content "$MODULE_DIR/noctalia" "$CONFIG_DIR/noctalia"
link_dir_content "$MODULE_DIR/satty" "$CONFIG_DIR/satty"
link_dir_content "$MODULE_DIR/fontconfig" "$CONFIG_DIR/fontconfig"
link_dir_content "$MODULE_DIR/mpv" "$CONFIG_DIR/mpv"

# Machine-specific overrides (monitors, workspaces) — <module>/hosts/<hostname>/hypr/
host_name="$(dot_host)"
if host_hypr=$(host_file "$MODULE_DIR" hypr); then
  link_dir_content "$host_hypr" "$CONFIG_DIR/hypr"
else
  printfln "${YELLOW}[!]${NC} No host overrides for '$host_name'; using generic defaults."
fi

# Mid-install auto-reloads can catch a half-linked state; end on the complete config.
step --skip-if '! command -v hyprctl >/dev/null 2>&1 || [ -z "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]' \
  "Reload Hyprland config" \
  hyprctl reload

# Noctalia rewrites its settings file itself, so seed it once and never overwrite it.
NOCTALIA_LIVE="${XDG_STATE_HOME:-$HOME/.local/state}/noctalia/settings.toml"
if host_noctalia=$(host_file "$MODULE_DIR" noctalia-settings.toml); then
  step --skip-if '[ -f "$NOCTALIA_LIVE" ]' \
    "Seed Noctalia settings for $host_name" \
    bash -c 'mkdir -p "$(dirname "$2")" && sed "s|{{HOME}}|$HOME|g" "$1" >"$2"' _ \
    "$host_noctalia" "$NOCTALIA_LIVE"
fi

# Links whose source left the repo (hypr/events.lua predates the arch -> arch_desktop move).
remove_stale_links "$CONFIG_DIR/hypr/events.lua"

# Retire the old noctalia-sync watcher and command.
remove_link_if "$DOT_BIN_DIR/noctalia-sync"
step --run-if 'systemctl --user is-active --quiet noctalia-sync.path 2>/dev/null || systemctl --user is-enabled --quiet noctalia-sync.path 2>/dev/null' \
  "Disable the old noctalia-sync.path watcher" \
  systemctl --user disable --now noctalia-sync.path
remove_link_if "$DOT_UNITS_DIR/noctalia-sync.path"
remove_link_if "$DOT_UNITS_DIR/noctalia-sync.service"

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
  --skip-if '(ok=1; for mime in "${VIDEO_MIMES[@]}"; do [ "$(xdg-mime query default "$mime" 2>/dev/null)" = "mpv.desktop" ] || ok=0; done; exit $((1 - ok)))' \
  "Set mpv as default video player" \
  xdg-mime default mpv.desktop "${VIDEO_MIMES[@]}"

systemd_reload --user
