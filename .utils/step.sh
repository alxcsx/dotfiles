#!/bin/bash
# name:		step.sh
# desc:		Step DSL, assertions and shared install helpers

# install_or_update <label> <installed-check> <update-cmd...> -- <install-url-or-cmd...>
install_or_update() {
  local label="$1" check="$2" arg
  shift 2
  local update_cmd=() install_cmd=() side=update
  for arg in "$@"; do
    if [ "$side" = update ] && [ "$arg" = -- ]; then
      side=install
      continue
    fi
    if [ "$side" = update ]; then update_cmd+=("$arg"); else install_cmd+=("$arg"); fi
  done
  [ ${#update_cmd[@]} -gt 0 ] && [ ${#install_cmd[@]} -gt 0 ] || {
    print_errorln "install_or_update requires update and install commands"
    return 1
  }
  if eval "$check" >/dev/null 2>&1; then
    step "Install or update $label" "${update_cmd[@]}"
  elif [[ "${install_cmd[0]}" == http://* || "${install_cmd[0]}" == https://* ]]; then
    step "Install or update $label" run_remote_script "${install_cmd[@]}"
  else
    step "Install or update $label" "${install_cmd[@]}"
  fi
}

mise_install_step() {
  local tool="$1" version="$2" flags=()
  if [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    flags=(--skip-if 'mise where "$tool@$version" >/dev/null 2>&1')
  fi
  step "${flags[@]}" "install $tool@$version through mise" mise use --global "$tool@$version" || {
    printfln "${RED}[!]${NC} Failed to install $tool"
    return 1
  }
}

dotnet_tool_step() {
  local tool="$1"
  local bin_dir="${DOT_BIN_DIR:-${XDG_BIN_HOME:-$HOME/.local/bin}}"
  local tools_dir="${DOTNET_CLI_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/dotnet}/.dotnet/tools"
  if command -v "$tool" >/dev/null 2>&1; then
    step "Update $tool via dotnet tool" \
      bash -c 'dotnet tool update -g "$1" || echo "Warning: $1 update failed; keeping installed version" >&2' _ "$tool"
  else
    step --skip-if '[ -x "$tools_dir/$tool" ]' "Install $tool via dotnet tool" \
      dotnet tool install -g "$tool" || return 1
  fi
  [ ! -x "$tools_dir/$tool" ] || link_file "$tools_dir/$tool" "$bin_dir/$tool"
}

uv_tool_step() {
  local tool="$1"
  step "Install or update $tool (uv)" uv tool install --upgrade "$tool"
}

# ensure_dir <dir...>  create directories; skip when every directory exists
ensure_dir() {
  local dirs=("$@") d skip="" label=""
  ((${#dirs[@]})) || return 0
  for d in "${dirs[@]}"; do
    skip+="${skip:+ && }[ -d $(printf '%q' "$d") ]"
    label+="${label:+ }$d"
  done
  if ((${#label} > 60)); then
    label=""
    for d in "${dirs[@]}"; do
      label+="${label:+ }$(basename "$d")"
    done
  fi
  step --skip-if "$skip" "Create directories: $label" mkdir -p "${dirs[@]}"
}
# Step idempotency rule: every step is one of
# (a) naturally idempotent through its helper (link_file, link_files, require_pkgs, systemd_enable),
# (b) guarded by a cheap, read-only, offline --skip-if that proves the work is done, or
# (c) an updater/reload step (self-update, @latest install, curl installer, uv tool upgrade,
#     reloads/compiles) that has no --skip-if and so simply runs whenever its module runs.
# A step that is neither idempotent nor an updater is a defect: add a --skip-if.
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

  local payload="" arg uses_stdin=0
  for arg in "${cmd[@]}"; do
    if [[ "$arg" == "-" ]]; then
      uses_stdin=1
      break
    fi
  done
  if [[ $uses_stdin -eq 1 && ! -t 0 ]]; then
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
    DOT_STEP_FAILED=1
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
