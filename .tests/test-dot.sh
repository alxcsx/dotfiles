#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export HOME="$tmp/home" XDG_STATE_HOME="$tmp/state" DOT_HOST=DERBY.example
unset STATE_FILE

plan() {
  "$repo/dot.sh" --plan "$@"
}

expect_plan() {
  local expected=$1 actual
  shift
  actual=$(plan "$@")
  if [[ "$actual" != "$expected" ]]; then
    printf 'Expected plan:\n%s\nActual plan:\n%s\n' "$expected" "$actual" >&2
    exit 1
  fi
}

expect_failure() {
  local expected=$1 output
  shift
  if output=$("$@" 2>&1) || [[ "$output" != *"$expected"* ]]; then
    printf 'Expected failure containing %s; got:\n%s\n' "$expected" "$output" >&2
    exit 1
  fi
}

# Hard dependency ordering and auto-add, including the transitive dependency.
expect_plan $'dev\nlocal-ai' install local-ai

expect_plan 'ai' install --no-deps ai

expect_failure 'Unknown module: does-not-exist' plan install does-not-exist

# Host list ordering (DOT_HOST normalizes DERBY.example to derby).
expect_plan $'zsh\ndev\nai\nlocal-ai\nunix_base\narch_server' install

DOT_HOST=janga expect_plan $'zsh\ndev\nkitty\nemacs\nunix_base\narch_desktop\nai\nlocal-ai' install

# An ordering-only dependency orders selected modules but is never added.
expect_plan 'dev' install dev
expect_plan $'zsh\ndev' install dev zsh

# Copy the driver, helpers and relevant modules; never modify the checkout.
cycle="$tmp/cycle"
mkdir -p "$cycle/ai" "$cycle/dev"
cp "$repo/dot.sh" "$cycle/"
cp -R "$repo/.utils" "$cycle/"
cp "$repo/ai/install.sh" "$repo/ai/depends" "$cycle/ai/"
cp "$repo/dev/install.sh" "$cycle/dev/"
printf '  ai # cycle with ai -> dev\n' >"$cycle/dev/depends"
expect_failure 'Dependency cycle' "$cycle/dot.sh" --plan install ai

# OS constraints and conditional edges run against a copied driver with DOT_OS/DOT_DISTRO overrides.
os_tree="$tmp/os-tree"
mkdir -p "$os_tree"
cp "$repo/dot.sh" "$os_tree/"
cp -R "$repo/.utils" "$os_tree/"
for module in linux_only mac_only arch_only dep1 soft_dep cond_hard mac_cond cond_soft bad; do
  mkdir -p "$os_tree/$module"
  printf '#!/bin/sh\n' >"$os_tree/$module/install.sh"
done
printf '@linux\n' >"$os_tree/linux_only/depends"
printf '@macos\n' >"$os_tree/mac_only/depends"
printf '@arch\n' >"$os_tree/arch_only/depends"
printf 'linux:dep1\n' >"$os_tree/cond_hard/depends"
printf 'macos:dep1\n' >"$os_tree/mac_cond/depends"
printf 'linux:~soft_dep\n' >"$os_tree/cond_soft/depends"
printf 'linux:\n' >"$os_tree/bad/depends"

expect_os_plan() {
  local expected=$1 os=$2 distro=$3 actual
  shift 3
  actual=$(DOT_OS="$os" DOT_DISTRO="$distro" DOT_HOST=testhost "$os_tree/dot.sh" --plan "$@")
  if [[ "$actual" != "$expected" ]]; then
    printf 'Expected plan (os=%s distro=%s):\n%s\nActual plan:\n%s\n' "$os" "$distro" "$expected" "$actual" >&2
    exit 1
  fi
}

expect_os_failure() {
  local expected=$1 os=$2 distro=$3 output
  shift 3
  if output=$(DOT_OS="$os" DOT_DISTRO="$distro" DOT_HOST=testhost "$os_tree/dot.sh" --plan "$@" 2>&1) ||
    [[ "$output" != *"$expected"* ]]; then
    printf 'Expected failure containing %s (os=%s distro=%s); got:\n%s\n' "$expected" "$os" "$distro" "$output" >&2
    exit 1
  fi
}

expect_os_plan 'linux_only' linux arch install linux_only
expect_os_failure 'Module linux_only only works on linux' macos macos install linux_only
expect_os_plan 'mac_only' macos macos install mac_only
expect_os_failure 'Module mac_only only works on macos' linux arch install mac_only
expect_os_plan 'arch_only' linux arch install arch_only
expect_os_failure 'Module arch_only only works on arch' linux ubuntu install arch_only

expect_os_plan $'dep1\ncond_hard' linux arch install cond_hard
expect_os_plan 'cond_hard' macos macos install cond_hard
expect_os_plan $'dep1\nmac_cond' macos macos install mac_cond
expect_os_plan 'mac_cond' linux arch install mac_cond
expect_os_plan $'soft_dep\ncond_soft' linux arch install cond_soft soft_dep
expect_os_plan $'cond_soft\nsoft_dep' macos macos install cond_soft soft_dep
expect_os_failure 'Invalid dependency entry' linux arch install bad

DOT_HOST=unlisted expect_failure 'hosts/unlisted/modules' plan install

# Every module with shell snippets declares its zsh ordering edge (zsh itself excepted).
for shell_dir in "$repo"/*/shell; do
  [ -d "$shell_dir" ] || continue
  module_dir=${shell_dir%/shell}
  module=${module_dir##*/}
  [ "$module" = zsh ] && continue
  if [ ! -f "$module_dir/depends" ] ||
    ! grep -Eq '^[[:space:]]*([[:alnum:]_.-]+:)?~?zsh([[:space:]]|#|$)' "$module_dir/depends"; then
    printf 'Module %s has shell/ but does not declare ~zsh or zsh in depends\n' "$module" >&2
    exit 1
  fi
done

# Every host module list resolves without a dependency cycle.
for host_modules in "$repo"/hosts/*/modules; do
  host_dir=${host_modules%/modules}
  host=${host_dir##*/}
  if ! output=$(DOT_HOST="$host" "$repo/dot.sh" --plan install 2>&1); then
    printf 'Host %s failed to plan:\n%s\n' "$host" "$output" >&2
    exit 1
  fi
done

# Plan leaves even the state directory absent, and honors existing installed deps.
[[ ! -e "$XDG_STATE_HOME" ]]
mkdir -p "$XDG_STATE_HOME/dotfiles"
printf 'dev|installed\n' >"$XDG_STATE_HOME/dotfiles/state.txt"
expect_plan 'ai' install ai
[[ ! -e "$XDG_STATE_HOME/dotfiles/host" ]]
