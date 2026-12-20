# shellcheck shell=bash
# Helper functions for dev/install.sh (sourced, not executed).

install_omnisharp() {
  local bin_dir="${DOT_BIN_DIR:-${XDG_BIN_HOME:-$HOME/.local/bin}}"
  local dest_dir="${XDG_DATA_HOME:-$HOME/.local/share}/omnisharp"

  local os_target arch_target
  case "$OS" in
  linux) os_target="linux" ;;
  darwin) os_target="osx" ;;
  *)
    printfln "${RED}[!]${NC} Unsupported OS for OmniSharp"
    return 1
    ;;
  esac

  case "$(uname -m)" in
  x86_64 | amd64) arch_target="x64" ;;
  aarch64 | arm64) arch_target="arm64" ;;
  *)
    printfln "${RED}[!]${NC} Unsupported architecture for OmniSharp"
    return 1
    ;;
  esac

  local url="https://github.com/OmniSharp/omnisharp-roslyn/releases/latest/download/omnisharp-${os_target}-${arch_target}.tar.gz"
  mkdir -p "$dest_dir" "$bin_dir" || return 1
  curl -sSL "$url" | tar -xz -C "$dest_dir" || return 1
  chmod +x "$dest_dir/OmniSharp" || return 1

  local omnisharp_bin="$dest_dir/OmniSharp"
  if [ -x "$omnisharp_bin" ]; then
    mkdir -p "$bin_dir"
    ln -sf "$omnisharp_bin" "$bin_dir/omnisharp"
    ln -sf "$omnisharp_bin" "$bin_dir/OmniSharp"
  fi
}
