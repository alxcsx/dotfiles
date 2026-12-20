#!/bin/bash
# name:		state.sh
# desc:		State file updates and legacy migrations

## State (from common_v1)

# Update state file: module|installed; drop rows whose module directory is gone.
update_state() {
  local module=$1 row
  mkdir -p "$(dirname "$STATE_FILE")" || return 1
  {
    if [[ -f "$STATE_FILE" ]]; then
      while IFS= read -r row || [[ -n "$row" ]]; do
        [[ -n "$row" ]] || continue
        [[ "${row%%|*}" == "$module" ]] && continue
        [[ -d "$DOTFILES_DIR/${row%%|*}" ]] || continue
        printf '%s\n' "$row"
      done <"$STATE_FILE"
    fi
    printf '%s|installed\n' "$module"
  } >"$STATE_FILE.tmp" && mv "$STATE_FILE.tmp" "$STATE_FILE"
}

# --- Migrations ---
# Run by dot.sh before installing modules. Each migration is guarded by --run-if
# and re-applies only if legacy state reappears.
run_migrations() {
  migrate_legacy_rc
}

# append_rc -> conf.d: drop legacy .dotsh/*.sh and the marker blocks in
# .zshrc.local. Only touches files the old mechanism generated.
migrate_legacy_rc() {
  local zdot="${ZDOTDIR:-${XDG_CONFIG_HOME:-$HOME/.config}/zsh}"
  local rc="$zdot/.zshrc.local"
  step --run-if '[ -d "$zdot/.dotsh" ]' "Remove legacy .dotsh snippets" rm -rf "$zdot/.dotsh"
  step --run-if '[ -f "$rc" ] && grep -q ">>> dotfiles .* module >>>" "$rc"' -b \
    "Strip legacy dotfiles blocks from .zshrc.local" \
    sed -i '/^# >>> dotfiles .* module >>>$/,/^# <<< dotfiles .* module <<<$/d' "$rc"
}
