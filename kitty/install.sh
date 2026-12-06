#!/usr/bin/env bash
# name:		kitty.install.sh
# desc:		Configure the Kitty terminal emulator and apply the Gruber Darker theme
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

KITTY_DEST="${XDG_CONFIG_HOME:-$HOME/.config}/kitty"

# Symlink the configurations
link_files "$MODULE_DIR" "$KITTY_DEST" kitty.conf theme.conf kitty.app.png kitty.app.icns

link_shell_module kitty "$MODULE_DIR"
