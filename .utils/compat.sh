#!/bin/bash
# name:		compat.sh
# desc:		macOS Homebrew + GNU userland compatibility for dot.sh scripts
# author:	Alex Candido <github:alxcsx>

_MACOS_GNU_PKGS=(gnu-sed coreutils grep gnu-tar findutils gawk make)

_compat_brew_prefix() {
  if [[ -x "/opt/homebrew/bin/brew" ]]; then
    echo "/opt/homebrew"
  elif [[ -x "/usr/local/bin/brew" ]]; then
    echo "/usr/local"
  elif command -v brew >/dev/null 2>&1; then
    brew --prefix
  fi
}

_compat_prepend_path() {
  local dir="$1"
  [[ -d "$dir" ]] || return 0
  case ":$PATH:" in
  *":$dir:"*) ;;
  *) PATH="$dir:$PATH" ;;
  esac
}

_compat_apply_path() {
  [[ "$(uname -s)" == "Darwin" ]] || return 0

  local brew_prefix pkg
  brew_prefix="$(_compat_brew_prefix)"
  [[ -n "$brew_prefix" ]] || return 0

  _compat_prepend_path "$brew_prefix/bin"
  for pkg in "${_MACOS_GNU_PKGS[@]}"; do
    _compat_prepend_path "$brew_prefix/opt/$pkg/libexec/gnubin"
  done

  export PATH
}

_compat_install_brew() {
  NONINTERACTIVE=1 /bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"
}

compat_ensure_deps() {
  [[ "$(uname -s)" == "Darwin" ]] || return 0

  step --skip-if 'command -v brew >/dev/null 2>&1' "Install Homebrew" _compat_install_brew
  _compat_apply_path
  require_pkgs "${_MACOS_GNU_PKGS[@]}"
  _compat_apply_path
}

_compat_apply_path
