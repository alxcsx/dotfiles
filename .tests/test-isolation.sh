#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unset STATE_FILE

tree="$tmp/tree"
mkdir -p "$tree/a" "$tree/b" "$tree/bad" "$tmp/bin" "$tmp/home"
cp "$repo/dot.sh" "$tree/"
cp -R "$repo/.utils" "$tree/"

cat >"$tree/a/install.sh" <<'EOF'
LEAKED=from-a
echo 'module a ran'
exit 0
EOF
cat >"$tree/b/install.sh" <<'EOF'
if [ -n "${LEAKED:-}" ]; then
  echo 'module b saw LEAKED' >&2
  exit 1
fi
echo 'module b ran'
EOF
cat >"$tree/bad/install.sh" <<'EOF'
echo 'module bad ran'
exit 1
EOF

# Stub sudo so the non-dry-run state check never prompts or escalates.
printf '#!/bin/sh\nexit 0\n' >"$tmp/bin/sudo"
chmod +x "$tmp/bin/sudo"

run_driver() {
  DOT_OS=linux DOT_DISTRO=arch DOT_HOST=testhost HOME="$tmp/home" \
    XDG_STATE_HOME="$tmp/state" PATH="$tmp/bin:$PATH" "$tree/dot.sh" "$@"
}

fail() {
  printf 'test-isolation: %s\n' "$*" >&2
  exit 1
}

# a's variable must not leak into b.
out=$(run_driver --dry-run install a b 2>&1) || fail "a b failed: $out"
grep -q 'module a ran' <<<"$out" || fail "a did not run: $out"
grep -q 'module b ran' <<<"$out" || fail "b did not run: $out"

# --no-halt continues past the failing module, reports it, and exits non-zero.
set +e
out=$(run_driver --dry-run --no-halt install a bad b 2>&1)
status=$?
set -e
[[ $status -ne 0 ]] || fail "--no-halt exit status was zero"
grep -q 'module b ran' <<<"$out" || fail "--no-halt did not run b: $out"
grep -q 'Failed modules:.*bad' <<<"$out" || fail "--no-halt did not list bad: $out"

# Halting stops the run at the failing module.
set +e
out=$(run_driver --dry-run install bad a 2>&1)
status=$?
set -e
[[ $status -ne 0 ]] || fail "halting exit status was zero"
grep -q 'module bad ran' <<<"$out" || fail "bad did not run: $out"
if grep -q 'module a ran' <<<"$out"; then
  fail "halting did not stop before a: $out"
fi

# State is written only for modules whose subshell exits 0. Dry-run skips
# state updates, so stub sudo and run the echo-only fake modules without it.
rm -rf "$tmp/state"
set +e
out=$(run_driver install a bad 2>&1)
status=$?
set -e
[[ $status -ne 0 ]] || fail "state run exit status was zero: $out"
state="$tmp/state/dotfiles/state.txt"
[[ -f "$state" ]] || fail "state file was not written: $out"
[[ "$(cat "$state")" == 'a|installed' ]] || fail "unexpected state: $(cat "$state")"

# A step failing mid-module under --no-halt must not record the module as installed.
mkdir -p "$tree/stepfail"
cat >"$tree/stepfail/install.sh" <<'EOS'
run_step "Failing step" false
run_step "Later step" true
EOS
rm -rf "$tmp/state"
set +e
out=$(run_driver --no-halt install stepfail a 2>&1)
status=$?
set -e
[[ $status -ne 0 ]] || fail "step-failure run exit status was zero: $out"
grep -q 'Failed modules:.*stepfail' <<<"$out" || fail "stepfail not listed: $out"
[[ "$(cat "$state")" == 'a|installed' ]] || fail "stepfail recorded in state: $(cat "$state")"
