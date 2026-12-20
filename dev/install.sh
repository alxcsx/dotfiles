#!/bin/bash
# name:		dev.install.sh
# desc:		Configure base dev environment with mise-en-place
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

use_mise

source "$MODULE_DIR/helpers.sh"

step --run-if '[ -z "$(git config --global user.name)" ]' -I \
  "Set default Git name" \
  bash -c 'read -r -p "  -> Enter your full name for Git: " git_name && git config --global user.name "$git_name"'

step --run-if '[ -z "$(git config --global user.email)" ]' -I \
  "Set global Git email" \
  bash -c 'read -r -p "  -> Enter your email for Git: " git_email && git config --global user.email "$git_email"'

step --run-if '[ -f "$HOME/.gitconfig" ]' \
  "Move Existing Git Config to $HOME/.config/git" \
  bash -c 'mkdir -p "$HOME/.config/git" && mv "$HOME/.gitconfig" "$HOME/.config/git/config"'

# Python
mise_install_step python latest
mise_install_step uv latest
mise_install_step ruff latest
# DOTNET
mise_install_step dotnet 10
dotnet_tool_step csharp-ls
step "Install or update OmniSharp language server" install_omnisharp
dotnet_tool_step fsautocomplete
# JVM
mise_install_step java lts
# JS
mise_install_step node lts
mise_install_step deno latest
mise_install_step pnpm latest
step --skip-if 'command -v typescript-language-server >/dev/null 2>&1' \
  "Install typescript-language-server (npm)" \
  npm install -g typescript-language-server typescript
# BEAM
mise_install_step erlang 29.0.4
mise_install_step elixir latest
mise_install_step elixir-ls latest

CONFIG_DIR="$DOT_CONFIG_DIR"
link_files "$MODULE_DIR/elixir_ls" "$CONFIG_DIR/elixir_ls" setup.sh
step --skip-if '[ -L "$HOME/.local/share/mise/current-elixir" ] && [ "$(readlink "$HOME/.local/share/mise/current-elixir" 2>/dev/null)" = "$(mise where elixir 2>/dev/null)" ]' \
  "Run elixir_ls setup hook" "$CONFIG_DIR/elixir_ls/setup.sh"

if is_os linux; then
  step --skip-if '[ -d /home/runner/work/elixir ]' \
    "Create Elixir runner work directory" \
    sudo mkdir -p /home/runner/work/elixir

  step --skip-if '[ -L /home/runner/work/elixir/elixir ] && [ "$(readlink /home/runner/work/elixir/elixir 2>/dev/null)" = "'"$HOME/.local/share/mise/current-elixir"'" ]' \
    "Symlink Elixir runner path for elixir-ls" \
    sudo ln -sfn "$HOME/.local/share/mise/current-elixir" /home/runner/work/elixir/elixir
fi

# OTHERS
mise_install_step rust latest
mise_install_step just latest
mise_install_step tilt latest
# KUBERNETES
mise_install_step kubectl latest
mise_install_step minikube latest
mise_install_step kustomize latest
# LUA
mise_install_step lua latest
mise_install_step lua-language-server latest
# SHELL
mise_install_step shellcheck latest
mise_install_step shfmt latest

if is_os macos; then
  if ! podman machine list | grep -q "podman-machine-default"; then
    step --skip-if 'podman machine list 2>/dev/null | grep -q "podman-machine-default"' \
      "Init Podman Machine" mise exec podman -- podman machine init
  fi
else
  systemd_enable --user podman.socket
fi

link_shell_module dev "$MODULE_DIR"
