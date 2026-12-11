#!/bin/bash
# name:		common_v2.sh
# desc:		Shared DSL executing install steps
# author:	Alex Candido <github:alxcsx>

## /From common_v1
# Initialize STATE_FILE if not set (must be at top level before any functions)
if [ -z "$STATE_FILE" ]; then
  STATE_FILE="${XDG_STATE_HOME:-$HOME/.local/state}/dotfiles/state.txt"
  mkdir -p "$(dirname "$STATE_FILE")"
  [ ! -f "$STATE_FILE" ] && touch "$STATE_FILE"
fi

OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
DISTRO=""
if [[ "$OS" == "linux" ]]; then
  if [[ -f /etc/os-release ]]; then
    source /etc/os-release
    DISTRO="$ID"
  fi
elif [[ "$OS" == "darwin" ]]; then
  DISTRO="macos"
fi

# is_os <linux|macos|darwin|distro-id>...  True when ANY argument matches.
# Works in assert and in --run-if/--skip-if conditions (e.g. `is_os arch`).
is_os() {
  local want
  for want in "$@"; do
    case "$want" in
    macos | darwin) [[ "$OS" == "darwin" ]] && return 0 ;;
    linux) [[ "$OS" == "linux" ]] && return 0 ;;
    *) [[ "$DISTRO" == "$want" ]] && return 0 ;;
    esac
  done
  return 1
}

if [ -t 1 ]; then
  RED='\033[0;31m'
  GREEN='\033[0;32m'
  YELLOW='\033[1;33m'
  BLUE='\033[0;34m'
  BOLD='\033[1m'
  NC='\033[0m' # No Color
else
  RED=''
  GREEN=''
  YELLOW=''
  BLUE=''
  BOLD=''
  NC=''
fi

printfln() {
  local format="$1"
  shift
  printf "%b\n" "$format" "$@" >&2
}

print_errorln() {
  local format="$1"
  shift
  local prefix="[${DOT_CURRENT_MODULE:-core}:${DOT_STEP_COUNT}]"
  printfln "${BOLD}${prefix}${NC} ${format}  ${YELLOW}->${NC} ${BASH_SOURCE[3]}:${BASH_LINENO[2]}" "$@"
}

## From common_v1/
run_remote_script() {
  local url="$1"
  shift
  curl -fsSL "$url" | sh -s -- "$@"
}

step() {
  ((DOT_STEP_COUNT++))
  case $DOT_ACTION in
  install)
    run_step "$@"
    ;;
  esac
}

run_step() {

  local backup=0
  local skip_condition=""
  local run_condition=""
  local strict_exit=0
  local interactive=0
  local verbose="$DOT_VERBOSE"
  local err_log=""

  # Parse DSL Flags
  while [[ $# -gt 0 ]]; do
    case "$1" in
    -b | --backup)
      backup=1
      shift 1
      ;;
    --run-if)
      run_condition="$2"
      shift 2
      ;;
    --skip-if)
      skip_condition="$2"
      shift 2
      ;;
    -e | --exit)
      strict_exit=1
      shift 1
      ;;
    -I | --interactive)
      interactive=1
      shift 1
      ;;
    -v | --verbose)
      verbose=1
      shift 1
      ;;
    -*)
      print_errorln "\t${RED}[!]${prefix}${NC} Invalid flag: $1"
      exit 1
      ;;
    *) break ;; # End of flags, move to positional args
    esac
  done

  local description="$1"
  shift
  local cmd=("$@")
  local prefix="[${DOT_CURRENT_MODULE:-core}:${DOT_STEP_COUNT}]"
  printfln "${BLUE}${prefix}${YELLOW}[|>]${NC} ${BOLD}${description}.${NC}"

  # skip_condition to execute
  if [[ -n "$skip_condition" ]]; then
    if eval "$skip_condition"; then
      printfln "\t${GREEN}[SKIP]${NC} ${prefix} Skiping step \"${description}\". Condition already met."
      [[ $verbose -eq 1 ]] && printfln "\t\t${RED}[VERBOSE]${NC} condition: $skip_condition"
      return 0
    fi
  fi

  #run_condition
  if [[ -n "$run_condition" ]]; then
    if ! eval "$run_condition"; then
      printfln "\t${YELLOW}[NOOP]${NC} Skiping step \"${description}\". Condition to run not met."
      [[ $verbose -eq 1 ]] && printfln "\t\t${RED}[VERBOSE]${NC} condition: $run_condition"
      return 0
    fi
  fi

  # Handle DRY-RUN
  if [[ "$DOT_DRY_RUN" == "1" ]]; then
    printfln "\t${YELLOW}[DRY-RUN]${NC} Would execute: ${cmd[*]}"
    [[ $backup -eq 1 ]] && printfln "\t${YELLOW}[DRY-RUN]${NC} Would backup target."
    return 0
  fi

  local payload=""
  if [[ ! -t 0 ]]; then
    payload=$(cat)
  fi
  # If there's any data in STDIN (heredocs, for example), then substitute the first "-" on the called command.
  if [[ -n "$payload" ]]; then
    for i in "${!cmd[@]}"; do
      if [[ "${cmd[i]}" == "-" ]]; then
        cmd[i]="$payload"
        break # Only replace the first instance
      fi
    done
  fi

  # Handle backups
  if [[ $backup -eq 1 ]]; then
    local target_file=""
    local base_cmd="${cmd[0]}"

    case "$base_cmd" in
    git) # git clone <url> <target_dir>`
      target_file="${cmd[2]}"
      ;;
    *) # Default fallback: Assume the last argument is the target
      target_file="${cmd[${#cmd[@]} - 1]}"
      ;;
    esac
    # Only proceed if we found a target and it actually exists
    if [[ -n "$target_file" && (-f "$target_file" || -L "$target_file") ]]; then
      local abs_target
      abs_target="$(cd "$(dirname "$target_file")" >/dev/null 2>&1 && pwd)/$(basename "$target_file")"
      local state_dir="${XDG_STATE_HOME:-$HOME/.local/state}"
      local backup_path="$state_dir/dotfiles/backups${abs_target}"
      mkdir -p "$(dirname "$backup_path")"
      cp "$target_file" "$backup_path"
      printfln "${BLUE}[BACKUP]${NC} Saved ${YELLOW}${target_file}${NC} to .backups/"
    fi
  fi

  # Execute action
  if [[ $interactive -eq 1 ]]; then # Prompt the user for something
    "${cmd[@]}"
    status=$?
  elif [[ $verbose -eq 1 || "$DOT_VERBOSE" == "1" ]]; then # Verbose Execution
    printfln "\t${YELLOW}--- Verbose Output ---${NC}"
    "${cmd[@]}" </dev/null
    status=$?
    printfln "\t${YELLOW}----------------------${NC}"
  else # Quiet Execution (Default)
    err_log=$(mktemp)
    status=0
    "${cmd[@]}" >/dev/null 2>"$err_log" || status=$?
  fi

  # Results
  local prefix="[${DOT_CURRENT_MODULE:-*}:${DOT_STEP_COUNT}]"
  if [[ $status -eq 0 ]]; then
    printfln "\t${GREEN}[OK]${NC} ${prefix} Success"
    [[ -f "$err_log" ]] && rm -f "$err_log"
    return 0
  else
    printfln "\t${RED}[!]${NC} ${prefix} Step failed!"
    if [[ -f "$err_log" ]]; then
      local err_msg
      err_msg=$(cat "$err_log")
      if [[ -n "$err_msg" ]]; then
        echo "$err_msg" | while read -r line; do
          printfln "\t\t${RED}$line${NC}"
        done
      fi
      rm -f "$err_log"
    fi
    if [[ $strict_exit -eq 1 || "$DOT_HALT_ON_ERROR" == "1" ]]; then
      exit 1
    fi
    return 1
  fi
}

assert() {
  case $DOT_ACTION in
  install)
    run_assert "$@"
    ;;
  esac
}

run_assert() {
  local error_msg="Assertion failed."
  local hint=""
  local cmd=()

  while [[ $# -gt 0 ]]; do
    if [[ "$1" == "--" ]]; then
      shift 1
      break
    fi
    cmd+=("$1")
    shift 1
  done

  [[ -n "$1" ]] && error_msg="$1"
  [[ -n "$2" ]] && hint="$2"

  if ! "${cmd[@]}"; then
    printfln "${RED}[FATAL]${NC} ${error_msg}"
    [[ -n "$hint" ]] && printfln "${YELLOW}[HINT]${NC} ${hint}"
    printfln "${RED}[!] Halting dotfiles execution.${NC}\n"
    exit 1
  fi
}

link_file() {
  local description=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
    -m | --msg)
      description="$2"
      shift 2
      ;;
    -*)
      printfln "${RED}[!]${NC} Invalid flag for link_file: $1"
      exit 1
      ;;
    *)
      break
      ;;
    esac
  done
  local target="$1"
  local dest="$2"

  [[ -z "$description" ]] && description="Symlink $(basename "$target")"

  local parent
  parent="$(dirname "$dest")"
  [[ -d "$parent" ]] || step "Create dir $parent" mkdir -p "$parent"

  step --skip-if '[[ "$target" -ef "$dest" ]]' \
    -b "$description" \
    ln -sfn "$target" "$dest"
}

# link_files <src_dir> <dest_dir> <entry>...
# Links each entry from src_dir into dest_dir. An entry is `name` (same name on
# both sides, may include subdirs) or `src=dest` to rename. Parent directories
# are created by link_file.
link_files() {
  local src_dir="$1" dest_dir="${2%/}" entry
  shift 2
  for entry in "$@"; do
    link_file "$src_dir/${entry%%=*}" "$dest_dir/${entry#*=}"
  done
}

link_dir_content() {
  local backup=0
  local prune=0
  local src_dir=""
  local dest_dir=""

  while [[ $# -gt 0 ]]; do
    case "$1" in
    -b | --backup)
      backup=1
      shift 1
      ;;
    --prune)
      prune=1
      shift 1
      ;;
    -*)
      printfln "${RED}[!]${NC} Invalid flag for link_dir_content: $1"
      exit 1
      ;;
    *)
      break
      ;;
    esac
  done
  src_dir="$1"
  dest_dir="$2"
  src_dir="$(cd "$src_dir" 2>/dev/null && pwd)"
  dest_dir="${dest_dir%/}"

  if [[ -z "$src_dir" || -z "$dest_dir" ]]; then
    printfln "    ${RED}[!]${NC} Usage: link_dir_content [-b] [--prune] <src> <dest>"
    exit 1
  fi

  printfln "${BLUE}[i]${NC} Syncing directory ${src_dir} -> ${dest_dir}"

  while IFS= read -u 9 -r src_file; do
    local rel_path="${src_file#$src_dir/}"
    local target_dest="$dest_dir/$rel_path"
    local target_parent
    target_parent="$(dirname "$target_dest")"

    if [[ ! -d "$target_parent" ]]; then
      step "Create dir $target_parent" mkdir -p "$target_parent"
    fi

    link_file -m "Link $rel_path ($src_file -> $target_dest)" "$src_file" "$target_dest"

  done 9< <(find "$src_dir" -type f)

  # 2. Prune dead symlinks in destination (Optional)
  if [[ $prune -eq 1 && -d "$dest_dir" ]]; then
    find "$dest_dir" -type l | while read -r symlink; do
      if [[ ! -e "$symlink" ]]; then
        step "Remove dead link $symlink" rm "$symlink"
      fi
    done
  fi
}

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
        step --skip-if '[ "$current_val" == "$val" ]' \
          "Set macOS default: $domain -> $key ($val)" \
          defaults write "$domain" "$key" "-$type" "$val"
      fi
      ;;
    *)

      ;;
    esac
  done
}

## State (from common_v1)

# Get short git commit hash of the dotfiles repo
get_git_hash() {
  (cd "$DOTFILES_DIR" && git rev-parse --short HEAD 2>/dev/null) || echo "unknown"
}

# Update state file: module|status|version
update_state() {
  local module=$1
  local status=$2
  local version=$3
  # Remove old entry if exists, then append new one
  grep -v "^${module}|" "$STATE_FILE" >"$STATE_FILE.tmp" 2>/dev/null
  echo "${module}|${status}|${version}" >>"$STATE_FILE.tmp"
  mv "$STATE_FILE.tmp" "$STATE_FILE"
}

# --- Shell modules (zsh) ---
# Each module ships tracked snippets in <module>/shell/{env,rc}.zsh. Installing
# symlinks them into $ZDOTDIR/conf.d/{env,rc}/<name>.zsh, which .zshenv/.zshrc
# glob-source. conf.d lives OUTSIDE the repo, so which modules are active stays
# per-machine and untracked. Usage: link_shell_module <name> <module_dir>
link_shell_module() {
  local name="$1" src_dir="$2/shell"
  local zdot="${ZDOTDIR:-${XDG_CONFIG_HOME:-$HOME/.config}/zsh}"
  local confd="$zdot/conf.d" kind real
  [ -d "$src_dir" ] || return 0

  # Never write through a symlink into the repo (e.g. $zdot/modules -> repo).
  mkdir -p "$confd"
  real="$(cd "$confd" && pwd -P)"
  if [ -L "$confd" ] || [[ "$real/" == "$(cd "$DOTFILES_DIR" && pwd -P)/"* ]]; then
    printfln "${RED}[!]${NC} $confd resolves inside the repo ($real); refusing to link shell modules"
    exit 1
  fi

  for kind in env rc; do
    [ -f "$src_dir/$kind.zsh" ] || continue
    link_file -m "Shell module '$name' ($kind)" "$src_dir/$kind.zsh" "$confd/$kind/$name.zsh"
  done
}

# --- Migrations ---
# Run by dot.sh before every install. Each one is guarded by --run-if, so it is
# a no-op once the machine is migrated and re-applies if legacy state reappears.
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

# --- systemd ---
# systemd_enable [--user] <unit>   enable and start the unit
# systemd_reload [--user] [unit]   daemon-reload, or reload one system unit
# --user variants are skipped when there is no user session bus (SSH, CI).
_systemd_user_bus() { systemctl --user show-environment >/dev/null 2>&1; }

systemd_enable() {
  if [[ "$1" == "--user" ]]; then
    step --run-if '_systemd_user_bus' "Enable $2 (user)" systemctl --user enable --now "$2"
  else
    step "Enable $1" sudo systemctl enable --now "$1"
  fi
}

systemd_reload() {
  if [[ "$1" == "--user" ]]; then
    step --run-if '_systemd_user_bus' "Reload systemd user units" systemctl --user daemon-reload
  elif [[ -n "$1" ]]; then
    step "Reload $1" sudo systemctl reload "$1"
  else
    step "Reload systemd units" sudo systemctl daemon-reload
  fi
}

# --- Stale links ---
# remove_stale_links <path>...  remove the paths that are dangling symlinks
# remove_link_if <path>         remove the path if it is a symlink (valid or not)
remove_stale_links() {
  step "Remove stale links" _remove_stale_links "$@"
}

_remove_stale_links() {
  local f
  for f in "$@"; do
    if [ -L "$f" ] && [ ! -e "$f" ]; then rm "$f"; fi
  done
}

remove_link_if() {
  step --run-if '[ -L "$1" ]' "Remove link $1" rm "$1"
}

# Prompt yes/no during interactive install; returns 0 for yes, 1 for no.
# Respects DOT_DRY_RUN and non-interactive stdin by returning the default.
# Usage: ask_yn "Question?" [y|n]
ask_yn() {
  local prompt="$1" default="${2:-n}" hint="[y/N]" answer=""
  [ "$default" = "y" ] && hint="[Y/n]"
  if [ "${DOT_DRY_RUN:-0}" = "1" ] || [ ! -t 0 ]; then
    [ "$default" = "y" ]
    return $?
  fi
  printf '%b%s %s ' "${BLUE}[?]${NC}" "$prompt" "$hint" >&2
  read -r answer
  [ -z "$answer" ] && answer="$default"
  case "$answer" in
  [yY] | [yY][eE][sS]) return 0 ;;
  *) return 1 ;;
  esac
}

# Prompt for a string value with a default; prints the chosen value to stdout.
# Usage: val=$(ask_input "Label" "default")
ask_input() {
  local prompt="$1" default="${2:-}" answer=""
  if [ "${DOT_DRY_RUN:-0}" = "1" ] || [ ! -t 0 ]; then
    printf '%s' "$default"
    return 0
  fi
  printf '%b%s [%s]: ' "${BLUE}[?]${NC}" "$prompt" "$default" >&2
  read -r answer
  printf '%s' "${answer:-$default}"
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
