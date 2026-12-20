#!/bin/bash
# name:		platform.sh
# desc:		Platform detection, host lookup and DOT_* directory defaults

export DOT_BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
export DOT_CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}"
export DOT_UNITS_DIR="$HOME/.config/systemd/user"

DOT_STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/dotfiles"
STATE_FILE="${STATE_FILE:-$DOT_STATE_DIR/state.txt}"

OS="${DOT_OS:-$(uname -s | tr '[:upper:]' '[:lower:]')}"
[[ "$OS" == "macos" ]] && OS="darwin"
# Tests and host-plan checks may set DOT_OS and DOT_DISTRO; normal installs derive both.
DISTRO="${DOT_DISTRO:-}"
if [[ "$OS" == "linux" && -z "$DISTRO" ]]; then
  if [[ -f /etc/os-release ]]; then
    source /etc/os-release
    DISTRO="$ID"
  fi
elif [[ "$OS" == "darwin" && -z "$DISTRO" ]]; then
  DISTRO="macos"
fi

# is_os <linux|macos|darwin|distro-id>...  True when ANY argument matches.
# Works in assert and in --run-if/--skip-if conditions (e.g. `is_os arch`).
is_os() {
  local want
  for want in "$@"; do
    case "$want" in
    macos | darwin) [[ "$OS" == "darwin" ]] && return 0 ;;
    linux) [[ "$OS" == "linux" ]] && return 0 ;;
    *) [[ "$DISTRO" == "$want" ]] && return 0 ;;
    esac
  done
  return 1
}

dot_host() {
  local host=${DOT_HOST:-}
  if [[ -z "$host" && -f "$DOT_STATE_DIR/host" ]]; then
    IFS= read -r host <"$DOT_STATE_DIR/host" || :
  fi
  if [[ -z "$host" ]] && is_os macos; then
    host=$(scutil --get LocalHostName 2>/dev/null) || host=
  fi
  if [[ -z "$host" ]]; then
    host=$(hostname -s 2>/dev/null) || host=$(uname -n) || return 1
  fi
  host=${host%%.*}
  printf '%s\n' "$host" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]'
}

# Print an existing module-specific host override, or fail without output.
host_file() {
  local path="$1/hosts/$(dot_host)/$2"
  [ -e "$path" ] || return 1
  printf '%s\n' "$path"
}

# Activate mise once per process. Missing mise is intentional on pre-requirements probes.
use_mise() {
  [ "${DOT_MISE_ACTIVATED:-0}" = 1 ] && return 0
  local bin_dir="${DOT_BIN_DIR:-${XDG_BIN_HOME:-$HOME/.local/bin}}"
  case ":$PATH:" in
  *":$bin_dir:"*) ;;
  *) export PATH="$bin_dir:$PATH" ;;
  esac
  command -v mise >/dev/null 2>&1 || return 0
  eval "$(mise activate bash)"
  export DOT_MISE_ACTIVATED=1
}

## From common_v1/
run_remote_script() {
  local url="$1"
  shift
  curl -fsSL "$url" | sh -s -- "$@"

}
pkg_installed() {
  command -v pacman >/dev/null 2>&1 && pacman -Qq "${1#aur:}" >/dev/null 2>&1
}
