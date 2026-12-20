#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

export HOME="$tmp/home"
# shellcheck source=/dev/null
source "$root/.utils/ui.sh"
source "$root/.utils/step.sh"

DOT_ACTION=install
DOT_STEP_COUNT=1
DOT_VERBOSE=0
DOT_DRY_RUN=0
DOT_CURRENT_MODULE=test

dir_a="$HOME/one/a"
dir_b="$HOME/two/b"

first=$(ensure_dir "$dir_a" "$dir_b" 2>&1)
[[ -d "$dir_a" && -d "$dir_b" ]]
[[ "$first" != *"[SKIP]"* ]]

second=$(ensure_dir "$dir_a" "$dir_b" 2>&1)
[[ -d "$dir_a" && -d "$dir_b" ]]
[[ "$second" == *"[SKIP]"* ]]

echo "test-ensure-dir: ok"
