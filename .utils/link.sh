#!/bin/bash
# name:		link.sh
# desc:		Symlink, directory sync and shell-module helpers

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

  if [[ -d "$dest" && ! -L "$dest" ]]; then
    printfln "${RED}[!]${NC} Refusing to replace directory $dest with a symlink to $target"
    exit 1
  fi

  local parent
  parent="$(dirname "$dest")"
  [[ -d "$parent" ]] || step --skip-if '[[ -d "$parent" ]]' "Create dir $parent" mkdir -p "$parent"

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
      step --skip-if '[[ -d "$target_parent" ]]' "Create dir $target_parent" mkdir -p "$target_parent"
    fi

    link_file -m "Link $rel_path ($src_file -> $target_dest)" "$src_file" "$target_dest"

  done 9< <(find "$src_dir" -type f)

  # 2. Prune dead symlinks in destination (Optional)
  if [[ $prune -eq 1 && -d "$dest_dir" ]]; then
    find "$dest_dir" -type l | while read -r symlink; do
      if [[ ! -e "$symlink" ]]; then
        step --skip-if '[ ! -L "$symlink" ] || [ -e "$symlink" ]' \
          "Remove dead link $symlink" rm "$symlink"
      fi
    done
  fi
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
    return 1
  fi

  for kind in env rc; do
    [ -f "$src_dir/$kind.zsh" ] || continue
    link_file -m "Shell module '$name' ($kind)" "$src_dir/$kind.zsh" "$confd/$kind/$name.zsh"
  done
}

# Link *.service and *.timer files, then reload systemd in their scope.
link_units() {
  local src_dir="$1" mode=""
  shift
  [ "${1:-}" = "--user" ] && mode="--user"
  local unit
  shopt -s nullglob
  local units=("$src_dir"/*.service "$src_dir"/*.timer)
  shopt -u nullglob
  for unit in "${units[@]}"; do
    link_file "$unit" "${DOT_UNITS_DIR:-$HOME/.config/systemd/user}/$(basename "$unit")"
  done
  if [ ${#units[@]} -gt 0 ]; then
    if [ "$mode" = "--user" ]; then systemd_reload --user; else systemd_reload; fi
  fi
}

# remove_stale_links <path>...  remove the paths that are dangling symlinks
# remove_link_if <path>         remove the path if it is a symlink (valid or not)
remove_stale_links() {
  local paths=("$@")
  step --skip-if '(for p in "${paths[@]}"; do [ -L "$p" ] && [ ! -e "$p" ] && exit 1; done; exit 0)' \
    "Remove stale links" _remove_stale_links "${paths[@]}"
}

_remove_stale_links() {
  local f
  for f in "$@"; do
    if [ -L "$f" ] && [ ! -e "$f" ]; then rm "$f"; fi
  done
}

remove_link_if() {
  # run-if is eval'd inside run_step, where $1 is no longer this path; use a
  # variable (bash locals are dynamically scoped) instead of a positional.
  local link_path="$1"
  step --run-if '[ -L "$link_path" ]' "Remove link $link_path" rm "$link_path"
}
