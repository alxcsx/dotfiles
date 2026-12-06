# shellcheck shell=bash
# Helper functions for dev/install.sh (sourced, not executed).

mise_install_step() {
  step "install $1@$2 through mise" mise use --global "$1@$2" || {
    printfln "${RED}[!]${NC} Failed to install $1"
    return 1
  }
}

dotnet_tool_step() {
  local tool="$1"
  local bin_dir="${XDG_BIN_HOME:-$HOME/.local/bin}"
  local tools_dir="${DOTNET_CLI_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/dotnet}/.dotnet/tools"

  if command -v "$tool" >/dev/null 2>&1; then
    step "Update $tool via dotnet tool" \
      bash -c 'dotnet tool update -g "$1" || echo "Warning: $1 update failed; keeping installed version" >&2' _ "$tool"
  else
    step "Install $tool via dotnet tool" \
      dotnet tool install -g "$tool" || return 1
  fi

  if [ -x "$tools_dir/$tool" ]; then
    mkdir -p "$bin_dir"
    ln -sf "$tools_dir/$tool" "$bin_dir/$tool"
  fi
}

install_omnisharp() {
  local bin_dir="${XDG_BIN_HOME:-$HOME/.local/bin}"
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
