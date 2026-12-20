#!/usr/bin/env bash

if false; then
  source "../dot.sh"
fi

use_mise

# Match dev/shell/env.zsh install locations without relying on its exports leaking.
export CARGO_HOME="${CARGO_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/cargo}"
export RUSTUP_HOME="${RUSTUP_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/rustup}"
export NPM_CONFIG_PREFIX="${NPM_CONFIG_PREFIX:-$HOME/.local}"

EMACS_CONFIG_DIR="$DOT_CONFIG_DIR/emacs"

# Cargo is provided by mise in your dev module
step --skip-if 'command -v emacs-lsp-booster >/dev/null 2>&1 || [ -x "${CARGO_HOME:-$HOME/.cargo}/bin/emacs-lsp-booster" ]' \
  "Install Rust LSP Booster" \
  cargo install emacs-lsp-booster

# Mermaid CLI (`mmdc`) for inline flowchart/diagram rendering in Emacs Markdown view mode
step --run-if 'command -v npm >/dev/null 2>&1' \
  --skip-if 'command -v mmdc >/dev/null 2>&1' \
  "Install Mermaid CLI (mmdc)" \
  npm install -g @mermaid-js/mermaid-cli@latest

ensure_dir "$EMACS_CONFIG_DIR"

step --run-if '[ -d "$HOME/.emacs.d" ] && [ ! -L "$HOME/.emacs.d" ]' -b \
  "Clear Existing ~/.emacs.d" \
  rm -rf "${HOME}/.emacs.d"

link_dir_content -b "$MODULE_DIR/config" "$EMACS_CONFIG_DIR"

# Unity wrapper script
BIN_DIR="$DOT_BIN_DIR"

ensure_dir "$BIN_DIR"

link_file "$MODULE_DIR/bin/unity-emacs" "$BIN_DIR/unity-emacs"
link_file "$MODULE_DIR/bin/notes-sync" "$BIN_DIR/notes-sync"

_setup_gdrive_remote() {
  local cid="${RCLONE_GDRIVE_CLIENT_ID:-}"
  local csec="${RCLONE_GDRIVE_CLIENT_SECRET:-}"

  if [[ -z "$cid" || -z "$csec" ]]; then
    printfln "${BLUE}[i]${NC} Create a Desktop OAuth client_id & client_secret in Google Cloud:"
    printfln "    Credentials: https://console.cloud.google.com/apis/credentials"
    printfln "    Guide:       https://rclone.org/drive/#making-your-own-client-id"
    [[ -z "$cid" ]] && read -r -p "Google OAuth client_id: " cid
    if [[ -z "$csec" ]]; then
      read -r -s -p "Google OAuth client_secret: " csec
      printf '\n'
    fi
  fi

  local args=(config create gdrive drive scope=drive)
  [[ -n "$cid" ]] && args+=(client_id="$cid")
  [[ -n "$csec" ]] && args+=(client_secret="$csec")
  rclone "${args[@]}"
}

if command -v rclone >/dev/null 2>&1 && ! rclone listremotes 2>/dev/null | grep -qx 'gdrive:'; then
  if ask_yn "Configure Google Drive OAuth for ~/Notes sync (rclone gdrive:)?" y; then
    step -I --skip-if 'rclone listremotes 2>/dev/null | grep -qx "gdrive:"' \
      "Authenticate rclone Google Drive remote (gdrive:)" _setup_gdrive_remote
    step -I --run-if 'rclone listremotes 2>/dev/null | grep -qx "gdrive:"' \
      "Initialize ~/Notes sync with Google Drive" \
      "$BIN_DIR/notes-sync" --resync
  fi
fi

# Directory handler (Dired/Dirvish) - Linux FreeDesktop / XDG
if [[ "$OS" == "linux" ]]; then
  link_file "$MODULE_DIR/bin/emacs-dired" "$BIN_DIR/emacs-dired"

  APPS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"

  ensure_dir "$APPS_DIR"

  link_file "$MODULE_DIR/applications/emacs-dired.desktop" "$APPS_DIR/emacs-dired.desktop"

  step --run-if 'command -v update-desktop-database >/dev/null 2>&1' \
    --skip-if '[[ -f "$APPS_DIR/mimeinfo.cache" ]] && grep -q "emacs-dired.desktop" "$APPS_DIR/mimeinfo.cache"' \
    "Update desktop database" \
    update-desktop-database "$APPS_DIR"

  step --run-if 'command -v xdg-mime >/dev/null 2>&1' \
    --skip-if '[ "$(xdg-mime query default inode/directory 2>/dev/null)" = "emacs-dired.desktop" ]' \
    "Set Emacs Dired as default directory handler" \
    xdg-mime default emacs-dired.desktop inode/directory
fi

EMACS_APP="$(brew --prefix 2>/dev/null)/opt/emacs-plus/Emacs.app"
step --run-if '[[ "$OS" == "darwin" ]] && [ -d "'"$EMACS_APP"'" ] && xattr -p com.apple.quarantine "'"$EMACS_APP"'" >/dev/null 2>&1' \
  "Allow emacs through MacOs quarantine" \
  sudo xattr -r -d com.apple.quarantine "$EMACS_APP"

link_shell_module emacs "$MODULE_DIR"
