#!/bin/bash
# name:		system.sh
# desc:		macOS defaults and btrfs subvolume helpers

## MACOS SPECIFIC
macos_defaults() {
  local domain="$1"
  shift

  assert [ -n "$domain" ] -- "macos_defaults requires a domain as the first argument"

  while [ $# -ge 3 ]; do
    local key="$1"
    local type="$2"
    local val="$3"
    shift 3

    case "$DOT_ACTION" in
    revert)
      step -v "Restore macOS default: $domain -> $key" defaults delete "$domain" "$key" 2>/dev/null || true
      ;;
    install)
      local current_val
      current_val=$(defaults read "$domain" "$key" 2>/dev/null || echo "__UNSET__")

      if [ "$DOT_DRY_RUN" == "1" ]; then
        printfln "    ${YELLOW}[DRY-RUN]${NC} defaults write \"$domain\" \"$key\" -$type \"$val\" (Current: $current_val)"
      else
        step --skip-if '(match="$current_val"; expected="$val"; case "$type" in bool) case "$match" in 1 | true) match=true ;; 0 | false) match=false ;; esac ;; array | array-add) match=$(printf "%s" "$match" | tr -d "[:space:]()"); expected=$(printf "%s" "$expected" | tr -d "[:space:]()") ;; esac; [ "$match" = "$expected" ])' \
          "Set macOS default: $domain -> $key ($val)" \
          defaults write "$domain" "$key" "-$type" "$val"
      fi
      ;;
    *)

      ;;
    esac
  done
}

# --- Btrfs subvolumes (snapshot exclusions) ---
# ensure_btrfs_subvol <dir>
# Converts or creates <dir> as a btrfs subvolume on Linux + btrfs so snapshots
# (e.g. snapper on @home) do not recurse into it. Safe no-op on macOS or non-btrfs.
_btrfs_probe_fs() {
  local p="$1"
  while [ ! -e "$p" ] && [ "$p" != "/" ]; do
    p=$(dirname "$p")
  done
  [ "$(stat -f -c '%T' "$p" 2>/dev/null)" = "btrfs" ]
}

_btrfs_is_subvol() {
  [ -d "$1" ] && [ ! -L "$1" ] && [ "$(stat -c '%i' "$1" 2>/dev/null)" = "256" ]
}

_ensure_btrfs_subvol() {
  local dir="$1"
  [ -L "$dir" ] && return 0
  _btrfs_is_subvol "$dir" && return 0
  if [ ! -e "$dir" ]; then
    mkdir -p "$(dirname "$dir")"
    btrfs subvolume create "$dir" >/dev/null
    return 0
  fi
  local tmp="${dir}.btrfs-tmp-$$"
  mv "$dir" "$tmp" || return 1
  if ! btrfs subvolume create "$dir" >/dev/null; then
    mv "$tmp" "$dir" 2>/dev/null || true
    return 1
  fi
  (
    shopt -s dotglob nullglob
    local entries=("$tmp"/*)
    if [ "${#entries[@]}" -gt 0 ]; then
      mv "${entries[@]}" "$dir"/
    fi
  ) || {
    print_errorln "Partial migration in $tmp -> $dir; finish moving remaining files manually"
    return 1
  }
  rmdir "$tmp"
}

ensure_btrfs_subvol() {
  local dir="$1" qdir
  qdir=$(printf '%q' "$dir")
  step \
    --run-if "is_os linux && command -v btrfs >/dev/null 2>&1 && _btrfs_probe_fs $qdir" \
    --skip-if "_btrfs_is_subvol $qdir" \
    "Ensure btrfs subvolume $dir" \
    _ensure_btrfs_subvol "$dir"
}
