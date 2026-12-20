#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

export DOTFILES_DIR="$root"
# shellcheck source=/dev/null
source "$root/.utils/compat.sh"
source "$root/.utils/ui.sh"
source "$root/.utils/platform.sh"
source "$root/.utils/step.sh"
source "$root/.utils/link.sh"
source "$root/.utils/systemd.sh"
source "$root/.utils/system.sh"
source "$root/.utils/state.sh"
source "$root/.utils/packages.sh"

declare -F | awk '{print $3}' | LC_ALL=C sort >"$tmp/actual"
LC_ALL=C sort "$root/.tests/utils-api.baseline" >"$tmp/expected"
if ! diff -u "$tmp/expected" "$tmp/actual"; then
  printf 'test-utils-api: helper function set differs from .tests/utils-api.baseline\n' >&2
  exit 1
fi
