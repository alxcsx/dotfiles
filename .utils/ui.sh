#!/bin/bash
# name:		ui.sh
# desc:		Colors, output and interactive prompts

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
