#!/bin/bash
# name:		zsh.requirements.sh
# desc:		requirements for zsh module
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

require_pkgs \
  zsh \
  eza \
  bat \
  ripgrep \
  btop \
  fzf \
  fd \
  zoxide \
  arch:sshfs \
  macos:cask:macfuse \
  macos:gromgit/fuse/sshfs-mac
# ripgrep and fd stay here because zsh modules use them standalone (aliases.zsh and fzf.zsh),
# even though dev also owns them for the shared toolchain.

if ! pkg_installed starship; then
  install_or_update "starship" 'command -v starship' \
    run_remote_script https://starship.rs/install.sh -y -- https://starship.rs/install.sh -y
fi
