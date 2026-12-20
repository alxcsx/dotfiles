#!/bin/bash
# name:		arch_desktop.requirements.sh
# desc:		requirements for arch_desktop module
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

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
  strongswan \
  aur:noctalia-git \
  aur:zen-browser-bin
