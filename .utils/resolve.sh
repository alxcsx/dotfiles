#!/bin/bash
# name:		resolve.sh
# desc:		Module list validation and dependency resolution
# Contract: dot.sh provides fail, is_os, read_state and module_installed;
# globals are MODULES (in/out), STATE_ROWS (via module_installed), NO_DEPS
# and DOTFILES_DIR. Source from dot.sh after the helper files.

contains_module() {
  local wanted=$1 item
  shift
  for item; do
    [[ "$item" == "$wanted" ]] && return 0
  done
  return 1
}

validate_module() {
  [[ "$1" =~ ^[[:alnum:]_][[:alnum:]_.-]*$ && -f "$DOTFILES_DIR/$1/install.sh" ]] ||
    fail "Unknown module: $1${2:+ (required by $2)}"
}

read_module_list() {
  awk '{ sub(/#.*/, ""); sub(/^[[:space:]]+/, ""); sub(/[[:space:]]+$/, ""); if (length) print }' "$1"
}

# Dependency grammar (comments may follow any entry):
#   module / ~module             hard dependency / ordering-only edge
#   <os>:module / <os>:~module  edge only when is_os <os>
#   @<os>                       module is valid on this OS; several @ lines are any-of
module_matches_os() {
  local module=$1 lines line constraint saw=0 matched=0
  local constraints=()
  [[ -f "$DOTFILES_DIR/$module/depends" ]] || return 0
  lines=$(read_module_list "$DOTFILES_DIR/$module/depends") || fail "Cannot read $module/depends"
  while IFS= read -r line; do
    [[ "$line" == @* ]] || continue
    constraint=${line#@}
    [[ "$constraint" =~ ^[[:alnum:]_][[:alnum:]_.-]*$ ]] || fail "Invalid dependency entry in $module/depends: $line"
    constraints+=("$constraint")
    saw=1
    is_os "$constraint" && matched=1
  done <<<"$lines"
  if ((saw && !matched)); then
    local allowed="${constraints[0]}"
    for constraint in "${constraints[@]:1}"; do
      allowed+=" or $constraint"
    done
    fail "Module $module only works on $allowed"
  fi
}

resolve_modules() {
  local module dep entry entries edge i ready os_prefix
  local selected=() added=() edges=()
  for module in "${MODULES[@]}"; do
    validate_module "$module"
    module_matches_os "$module"
    contains_module "$module" "${selected[@]}" || selected+=("$module")
  done

  # Discover the hard dependency closure, keeping new dependencies near their consumer.
  for ((i = 0; i < ${#selected[@]}; i++)); do
    module=${selected[i]}
    [[ -f "$DOTFILES_DIR/$module/depends" ]] || continue
    entries=$(read_module_list "$DOTFILES_DIR/$module/depends") || fail "Cannot read $module/depends"
    added=()
    while IFS= read -r entry; do
      [[ -n "$entry" && "$entry" != @* ]] || continue
      os_prefix=""
      if [[ "$entry" == *:* ]]; then
        os_prefix=${entry%%:*}
        entry=${entry#*:}
        [[ "$os_prefix" =~ ^[[:alnum:]_][[:alnum:]_.-]*$ ]] || fail "Invalid dependency entry in $module/depends: $os_prefix:$entry"
      fi
      [[ "$entry" =~ ^~?[[:alnum:]_][[:alnum:]_.-]*$ ]] || fail "Invalid dependency entry in $module/depends: $entry"
      dep=${entry#\~}
      validate_module "$dep" "$module"
      if [[ -n "$os_prefix" ]] && ! is_os "$os_prefix"; then
        continue
      fi
      edges+=("$module $dep")
      if [[ "$entry" == \~* ]] || ((NO_DEPS)) ||
        contains_module "$dep" "${selected[@]}" "${added[@]}"; then
        continue
      fi
      module_installed "$dep" && continue
      module_matches_os "$dep"
      printf '+ %s (required by %s)\n' "$dep" "$module" >&2
      added+=("$dep")
    done <<<"$entries"
    if ((${#added[@]})); then
      selected=("${selected[@]:0:i+1}" "${added[@]}" "${selected[@]:i+1}")
    fi
  done

  # Take the first ready module each time. Only still-selected deps block it.
  MODULES=()
  while ((${#selected[@]})); do
    ready=0
    for i in "${!selected[@]}"; do
      module=${selected[i]}
      for edge in "${edges[@]}"; do
        if [[ "${edge%% *}" == "$module" ]] && contains_module "${edge#* }" "${selected[@]}"; then
          continue 2
        fi
      done
      MODULES+=("$module")
      unset 'selected[i]'
      ready=1
      break
    done
    ((ready)) || fail "Dependency cycle prevents ordering: ${selected[*]}"
  done
}
