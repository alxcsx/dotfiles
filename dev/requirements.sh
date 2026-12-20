#!/bin/bash
# name:		dev.requirements.sh
# desc:		requirements for dev module
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

export XDG_CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
export XDG_DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
export XDG_CACHE_HOME="${XDG_CACHE_HOME:-$HOME/.cache}"
export XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}"
source "$MODULE_DIR/shell/env.zsh"

# --- Tools ---
require_pkgs \
  git \
  podman \
  podman-compose \
  direnv \
  fd \
  ripgrep \
  openssl \
  pkgconf \
  xh \
  bash-language-server \
  wxwidgets \
  libffi \
  unixodbc \
  "linux:inotify-tools"

# The pacman package updates with the system; otherwise self-update or bootstrap.
pkg_installed mise ||
  install_or_update "mise" 'command -v mise' mise self-update -y -- https://mise.run
