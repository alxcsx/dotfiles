#!/bin/bash
# name:		dot.sh
# desc:		Dotfiles Manager
# author:	Alex Candido <github:alxcsx>

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export DOTFILES_DIR="$SCRIPT_DIR"

# LSP hint only — never executed, keeps bash-language-server aware of the helpers
if false; then
  source "./.utils/compat.sh"
  source "./.utils/ui.sh"
  source "./.utils/platform.sh"
  source "./.utils/step.sh"
  source "./.utils/link.sh"
  source "./.utils/systemd.sh"
  source "./.utils/system.sh"
  source "./.utils/state.sh"
  source "./.utils/packages.sh"
  source "./.utils/resolve.sh"
fi

source "$DOTFILES_DIR/.utils/compat.sh"
source "$DOTFILES_DIR/.utils/ui.sh"
source "$DOTFILES_DIR/.utils/platform.sh"
source "$DOTFILES_DIR/.utils/step.sh"
source "$DOTFILES_DIR/.utils/link.sh"
source "$DOTFILES_DIR/.utils/systemd.sh"
source "$DOTFILES_DIR/.utils/system.sh"
source "$DOTFILES_DIR/.utils/state.sh"
source "$DOTFILES_DIR/.utils/packages.sh"
source "$DOTFILES_DIR/.utils/resolve.sh"

export DOT_VERBOSE=0 DOT_DRY_RUN=0 DOT_HALT_ON_ERROR=1
export DOT_CURRENT_MODULE="" DOT_STEP_COUNT=0 DOT_ACTION=""
PLAN=0 NO_DEPS=0
MODULES=() STATE_ROWS=()

fail() {
  printf '[!] %s\n' "$*" >&2
  exit 1
}

warn() {
  printf '[WARNING] %s\n' "$*" >&2
}

read_state() {
  [[ -f "$STATE_FILE" ]] || return 0
  local row
  while IFS= read -r row || [[ -n "$row" ]]; do
    [[ -z "$row" ]] || STATE_ROWS+=("$row")
  done <"$STATE_FILE"
}

module_installed() {
  local row
  for row in "${STATE_ROWS[@]}"; do
    [[ "$row" == "$1|installed"* ]] && return 0
  done
  return 1
}

show_status() {
  local module row
  printf '%-14s | %s\n' module state
  for module in "${MODULES[@]}"; do
    printf '%-14s | %s\n' "$module" "$(module_installed "$module" && echo installed || echo missing)"
  done
  for row in "${STATE_ROWS[@]}"; do
    module=${row%%|*}
    contains_module "$module" "${MODULES[@]}" || printf '%-14s | extra\n' "$module"
  done
}

for arg; do
  case "$arg" in
  -v | --verbose) DOT_VERBOSE=1 ;;
  --dry-run) DOT_DRY_RUN=1 ;;
  --no-halt) DOT_HALT_ON_ERROR=0 ;;
  --plan) PLAN=1 ;;
  --no-deps) NO_DEPS=1 ;;
  install | update | status) DOT_ACTION="$arg" ;;
  -*) fail "Unknown global flag: $arg" ;;
  *) MODULES+=("$arg") ;;
  esac
done

case "$DOT_ACTION" in
update)
  ((${#MODULES[@]} == 0)) || fail 'update does not accept module names; use install instead.'
  DOT_ACTION=install
  ;;
install | status) ;;
*)
  printf 'Usage: dot.sh [FLAGS] <install [module...]|update|status>\n' >&2
  printf 'Flags: -v/--verbose, --dry-run, --no-halt, --plan, --no-deps\n' >&2
  exit 1
  ;;
esac

[[ "$DOT_ACTION" == install ]] || ((! PLAN)) || fail '--plan requires install or update.'

host=$(dot_host) || fail 'Cannot determine the host name; set DOT_HOST.'
[[ -n "$host" ]] || fail 'Cannot determine the host name; set DOT_HOST.'
host_modules="$DOTFILES_DIR/hosts/$host/modules"
if [[ "$DOT_ACTION" == status ]] || ((${#MODULES[@]} == 0)); then
  MODULES=()
  if [[ -f "$host_modules" ]]; then
    entries=$(read_module_list "$host_modules") || fail "Cannot read $host_modules"
    while IFS= read -r module; do
      [[ -z "$module" ]] || MODULES+=("$module")
    done <<<"$entries"
  elif [[ "$DOT_ACTION" == install ]]; then
    fail "No module list for $host; create $host_modules"
  else
    warn "No module list for $host; create $host_modules"
  fi
fi

read_state
if [[ "$DOT_ACTION" == status ]]; then
  show_status
  exit 0
fi

resolve_modules
if ((PLAN)); then
  for module in "${MODULES[@]}"; do
    printf '%s\n' "$module"
  done
  exit 0
fi

if ((! DOT_DRY_RUN)) && [[ ! -e "$DOT_STATE_DIR/host" ]]; then
  if ! { mkdir -p "$DOT_STATE_DIR" && printf '%s\n' "$host" >"$DOT_STATE_DIR/host"; }; then
    fail "Cannot write $DOT_STATE_DIR/host"
  fi
fi

printfln "\n${BLUE}[i]${NC} Starting dotfiles manager in ${YELLOW}${DOT_ACTION}${NC} mode..."
[[ "$DOT_DRY_RUN" == 1 ]] && printfln "    ${YELLOW}[!] DRY RUN ENABLED - No changes will be made to the system.${NC}"

if ((${#MODULES[@]})); then
  if ((! DOT_DRY_RUN)); then
    printfln "${BLUE}[i]${NC} Authenticating sudo access for installation..."
    assert sudo -v -- "\tSudo authentication failed." "\tYou need admin rights to install dotfiles."
    (
      trap 'if [[ -n ${!:-} ]]; then kill "$!" 2>/dev/null; wait "$!"; fi; exit 0' TERM
      while true; do
        sudo -n true
        sleep 60 &
        wait "$!"
        kill -0 "$$" || exit
      done
    ) </dev/null >/dev/null 2>&1 &
    sudo_keepalive=$!
    trap 'kill "$sudo_keepalive" 2>/dev/null; wait "$sudo_keepalive" 2>/dev/null || true' EXIT
    printfln "${GREEN}[OK]${NC} Sudo credentials cached."
  fi

  if is_os macos; then
    export DOT_CURRENT_MODULE="core" DOT_STEP_COUNT=0
    printfln "${BLUE}=== [ macOS Requirements ] ===${NC}"
    compat_ensure_deps
  fi

  export DOT_CURRENT_MODULE="migrations" DOT_STEP_COUNT=0
  printfln "${BLUE}=== [ Migrations ] ===${NC}"
  run_migrations

  failed_modules=()
  for module in "${MODULES[@]}"; do
    export MODULE_DIR="$DOTFILES_DIR/$module" DOT_CURRENT_MODULE="$module" DOT_STEP_COUNT=0
    printfln "${BLUE}=== [ Module: ${module} ] ===${NC}"
    printfln "${BLUE}[i]${NC} Verifying Module Requirements:"
    if (
      # shellcheck source=/dev/null
      DOT_STEP_FAILED=0
      [[ ! -f "$MODULE_DIR/requirements.sh" ]] || source "$MODULE_DIR/requirements.sh" || exit $?
      # shellcheck source=/dev/null
      source "$MODULE_DIR/install.sh" || exit $?
      # A step that failed under --no-halt must still fail the module.
      ((DOT_STEP_FAILED == 0)) || exit 1
    ); then
      if ((! DOT_DRY_RUN)); then
        update_state "$module" || fail "Cannot update $STATE_FILE"
      fi
    else
      module_status=$?
      failed_modules+=("$module")
      if [[ "$DOT_HALT_ON_ERROR" == 1 ]]; then
        fail "Module '$module' failed (exit status $module_status); halting."
      fi
      warn "Module '$module' failed (exit status $module_status); continuing."
    fi
  done
  if ((${#failed_modules[@]})); then
    printfln "${RED}[!]${NC} Failed modules: ${failed_modules[*]}"
    exit 1
  fi
fi

printfln "${GREEN}[OK]${NC} All tasks complete! 🎉\n"
