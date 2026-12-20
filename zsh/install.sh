#!/bin/bash
# name:		zsh.install.sh
# desc:		Install Zsh configuration and set as default shell
# author:	Alex Candido <github:alxcsx>

# LSP hint only — never executed, resolves dot.sh helpers for bash-language-server
if false; then
  source "../dot.sh"
fi

ZSH_DEST="${XDG_CONFIG_HOME:-$HOME/.config}/zsh"
XDG_CACHE_HOME="${XDG_CACHE_HOME:-$HOME/.cache}"
XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}"
ZSH_SRC="$DOTFILES_DIR/zsh"
MODULES_LINK="$ZSH_DEST/modules"

ZSHENV_PATH="/etc/zshenv"
! is_os macos && [[ -d "/etc/zsh" ]] && ZSHENV_PATH="/etc/zsh/zshenv"

ZSH_PATH=$(grep -m 1 -E '/zsh$' /etc/shells)
assert [ -n "$ZSH_PATH" ] -- "ZSH path not found in /etc/shells" "Ensure ZSH is installed"

step \
  --skip-if '[[ -f "$ZSHENV_PATH" ]] && grep -qs "export ZDOTDIR=" "$ZSHENV_PATH"' \
  "Configure global zsh ($ZSHENV_PATH) to use XDG standard" \
  bash -c "printf '%s\n' \
    '# Custom Zsh directory configuration' \
    'export XDG_CONFIG_HOME=\"\${XDG_CONFIG_HOME:-\$HOME/.config}\"' \
    'export ZDOTDIR=\"\$XDG_CONFIG_HOME/zsh\"' | sudo tee -a '$ZSHENV_PATH' > /dev/null"

ensure_btrfs_subvol "$XDG_CACHE_HOME"
step "Create XDG directories" mkdir -p "$ZSH_DEST" "$XDG_CACHE_HOME/zsh" "$XDG_STATE_HOME/zsh"

for file in .zshrc .zshenv .zprofile .zlogin .zlogout; do
  SOURCE="$ZSH_SRC/$file"
  LINK="$ZSH_DEST/$file"
  if [ ! -f "$SOURCE" ]; then
    continue
  fi
  link_file "$SOURCE" "$LINK"
done

link_file -m "Symlink Custom Modules Dir" "$ZSH_SRC/modules" "$MODULES_LINK"

BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
step "Create local bin and mount directories" mkdir -p "$BIN_DIR" "$HOME/mnt"
step --skip-if '[ -x "$ZSH_SRC/bin/mntssh" ]' \
  "Make mntssh executable" \
  chmod +x "$ZSH_SRC/bin/mntssh"
link_file "$ZSH_SRC/bin/mntssh" "$BIN_DIR/mntssh"

step -b \
  --skip-if '[[ "$SHELL" == *"/zsh" ]]' \
  "Set ZSH as default shell" \
  sudo chsh -s "$ZSH_PATH" "${SUDO_USER:-$USER}"

export SHELL="$ZSH_PATH"

has_ssh_key=0
for key in "$HOME/.ssh"/id_*.pub; do
  if [ -f "$key" ]; then
    has_ssh_key=1
    break
  fi
done

if [ "$has_ssh_key" -eq 0 ] && ask_yn "No SSH key found in ~/.ssh. Create an ed25519 SSH key?" y; then
  ssh_passphrase=""
  if [ "${DOT_DRY_RUN:-0}" != "1" ] && [ -t 0 ]; then
    printf '%b%s ' "${BLUE}[?]${NC}" "SSH key passphrase (leave empty for none):" >&2
    read -r -s ssh_passphrase
    printf '\n' >&2
  fi
  step "Create ~/.ssh directory" bash -c 'mkdir -p "$HOME/.ssh" && chmod 700 "$HOME/.ssh"'
  _create_ssh_key() {
    ssh-keygen -q -t ed25519 -f "$HOME/.ssh/id_ed25519" -N "$ssh_passphrase"
  }
  step "Generate ed25519 SSH key" _create_ssh_key
  unset ssh_passphrase
fi
