#!/bin/bash
# name:		arch.requirements.sh
# desc:		requirements for arch module
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

assert is_os linux -- \
  "Not on Linux" \
  "This Module Only Works on Linux Machines"

# --- Desktop Stack ---
require_pkgs \
  hyprland \
  uwsm \
  hyprpolkitagent \
  xdg-desktop-portal-hyprland \
  xdg-desktop-portal-gtk \
  grim \
  slurp \
  wl-clipboard \
  satty \
  playerctl \
  mpv \
  mpv-mpris \
  yt-dlp \
  gnome-keyring \
  glib2 \
  nemo \
  adw-gtk-theme \
  dunst \
  networkmanager-l2tp \
  networkmanager-strongswan \
  strongswan \
  aur:noctalia-git \
  aur:zen-browser-bin
