#!/usr/bin/env bash
# name:		ai.install.sh
# desc:		Configure AI agents (omp, Claude Code, agy) and their orchestration.
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}"
BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
OMP_HOME="$HOME/.omp/agent"
OMP_BIN_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/omp/bin"
CLAUDE_HOME="${CLAUDE_CONFIG_DIR:-$CONFIG_DIR/claude}"
AGENTS_MD="$MODULE_DIR/agents/AGENTS.md"

# Installers drop binaries here; make them resolvable in this shell too.
export PATH="$BIN_DIR:$PATH"

# Deep-merge repo defaults into a settings file that tools (and Herdr's hooks)
# also write to, so it can't be a symlink. --check exits 0 when up to date.
merge_json() {
  node - "$@" <<'JS'
const fs = require("fs");
const args = process.argv.slice(2);
const check = args[0] === "--check";
const [src, dest] = check ? args.slice(1) : args;
const read = (f) => (fs.existsSync(f) ? JSON.parse(fs.readFileSync(f, "utf8")) : {});
const isObj = (v) => v && typeof v === "object" && !Array.isArray(v);
const merge = (a, b) => {
  for (const [k, v] of Object.entries(b)) a[k] = isObj(v) && isObj(a[k]) ? merge(a[k], v) : v;
  return a;
};
const before = read(dest);
const after = merge(structuredClone(before), read(src));
const changed = JSON.stringify(before) !== JSON.stringify(after);
if (check) process.exit(changed ? 1 : 0);
if (changed) fs.writeFileSync(dest, JSON.stringify(after, null, 2) + "\n");
JS
}

## - omp + Herdr cross-agent orchestration (omp, agy, claude over hc) --
install_or_update_omp() {
  if [ -x "$OMP_BIN_DIR/omp" ]; then
    PATH="$OMP_BIN_DIR:$PATH" "$OMP_BIN_DIR/omp" update
  else
    PI_INSTALL_DIR="$OMP_BIN_DIR" run_remote_script "https://omp.sh/install"
  fi
}

install_or_update_herdr() {
  if command -v herdr >/dev/null 2>&1; then
    herdr update
  else
    HERDR_INSTALL_DIR="$BIN_DIR" run_remote_script "https://herdr.dev/install.sh"
  fi
}

install_or_update_hc() {
  if command -v hc >/dev/null 2>&1; then
    hc update
  else
    HC_INSTALL_DIR="$BIN_DIR" run_remote_script "https://releases.herdr.dev/core/install.sh"
  fi
}

install_or_update_opencode() {
  local bin
  bin=$(command -v opencode || echo "$HOME/.opencode/bin/opencode")
  if [ -x "$bin" ]; then
    "$bin" upgrade || true
  else
    run_remote_script "https://opencode.ai/install"
  fi
  if [ -x "$HOME/.opencode/bin/opencode" ] && [ ! -e "$BIN_DIR/opencode" ]; then
    ln -s "$HOME/.opencode/bin/opencode" "$BIN_DIR/opencode"
  fi
}

install_herdr_app() {
  run_remote_script "https://releases.herdr.dev/app/install.sh"
}

step "Install or update omp" install_or_update_omp
step "Install or update opencode" install_or_update_opencode
step "Install or update herdr TUI" install_or_update_herdr
step "Install or update herdr-core (hc)" install_or_update_hc
step "Install or update Herdr app (GUI)" install_herdr_app

HERDR_APP_DIR="${HERDR_APP_HOME:-$CONFIG_DIR/herdr-app}"

link_files "$MODULE_DIR/herdr-app" "$HERDR_APP_DIR" \
  mods/agents-tabs/{mod.json,main.js,foot-left.svg,foot-right.svg,preview.svg,board.svg,status.svg,extensions.svg} \
  mods/agent-ext/{mod.json,main.js} \
  mods/agent-board/{mod.json,main.js} \
  mods/agents-strip/{mod.json,main.js} \
  mods/machine-stats/{mod.json,main.js} \
  themes/gruber-darker.json layouts/agents.json
step --skip-if 'merge_json --check "$MODULE_DIR/herdr-app/settings.json" "$HERDR_APP_DIR/settings.json"' \
  "Merge Herdr app settings" \
  merge_json "$MODULE_DIR/herdr-app/settings.json" "$HERDR_APP_DIR/settings.json"
step --skip-if 'merge_json --check "$MODULE_DIR/herdr-app/keys.json" "$HERDR_APP_DIR/keys.json"' \
  "Merge Herdr app keybindings" \
  merge_json "$MODULE_DIR/herdr-app/keys.json" "$HERDR_APP_DIR/keys.json"

step --skip-if '[ "$(git -C "$MODULE_DIR" config core.hooksPath)" = .githooks ]' \
  "Enable repository git hooks (format, lint, tests)" \
  git -C "$MODULE_DIR" config core.hooksPath .githooks

# Strips AI co-author lines from every repository's commits. An existing global
# hooksPath of the person's own is left alone.
step --run-if '[ -z "$(git config --global core.hooksPath)" ]' \
  "Install global git hooks (no AI co-authors)" \
  git config --global core.hooksPath "$MODULE_DIR/git-hooks"

link_files "$MODULE_DIR" "$OMP_HOME" mcp.json \
  omp/config.yml=config.yml omp/models.yml=models.yml \
  omp/extensions/agent-gate.ts=extensions/agent-gate.ts \
  omp/extensions/agent-context.ts=extensions/agent-context.ts

# One instruction file for every agent (omp skips the other agents' copies
# via disabledExtensions in omp/config.yml).
link_file -m "Link agent rules for omp" "$AGENTS_MD" "$OMP_HOME/AGENTS.md"

step "Create Antigravity config directory" mkdir -p "$HOME/.gemini/config"
link_file -m "Link agent rules for agy" "$AGENTS_MD" "$HOME/.gemini/GEMINI.md"
step --skip-if 'merge_json --check "$MODULE_DIR/agy/hooks.json" "$HOME/.gemini/config/hooks.json"' \
  "Merge Antigravity permission gate hook" \
  merge_json "$MODULE_DIR/agy/hooks.json" "$HOME/.gemini/config/hooks.json"
step --skip-if 'merge_json --check "$MODULE_DIR/agy/settings.json" "$HOME/.gemini/antigravity-cli/settings.json"' \
  "Merge Antigravity CLI settings" \
  merge_json "$MODULE_DIR/agy/settings.json" "$HOME/.gemini/antigravity-cli/settings.json"

step "Create Claude Code config directory" mkdir -p "$CLAUDE_HOME/agents"
step --skip-if 'merge_json --check "$MODULE_DIR/claude/settings.json" "$CLAUDE_HOME/settings.json"' \
  "Merge Claude Code settings" \
  merge_json "$MODULE_DIR/claude/settings.json" "$CLAUDE_HOME/settings.json"
link_file -m "Link agent rules for Claude Code" "$AGENTS_MD" "$CLAUDE_HOME/CLAUDE.md"
link_files "$MODULE_DIR/claude/agents" "$CLAUDE_HOME/agents" reviewer.md

# enabledPlugins (claude/settings.json) only switches plugins on; fetch them too.
install_claude_plugins() {
  command -v claude >/dev/null 2>&1 || return 0
  local p installed
  claude plugin marketplace update >/dev/null 2>&1 || true # stale copy => "not found in marketplace"
  installed=$(claude plugin list 2>/dev/null || true)
  for p in $(node -e 'console.log(Object.keys(require(process.argv[1]).enabledPlugins).join(" "))' \
    "$MODULE_DIR/claude/settings.json"); do
    if grep -qF "$p" <<<"$installed"; then
      claude plugin update "$p" >/dev/null 2>&1 || true
    else
      claude plugin install "$p" || return 1
    fi
  done
}
step "Install Claude Code plugins" install_claude_plugins

# unset PI_CODING_AGENT_DIR (stale in shells started before pi was retired)
# so herdr installs into omp's default agent dir.
step --skip-if '[ -f "$OMP_HOME/extensions/herdr-omp-agent-state.ts" ]' \
  "Install Herdr omp integration" \
  env -u PI_CODING_AGENT_DIR herdr integration install omp

step --skip-if '[ -f "$HOME/.gemini/config/hooks/herdr-agent-state.sh" ]' \
  "Install Herdr antigravity-cli integration" \
  herdr integration install antigravity-cli

step --skip-if '[ -f "$CLAUDE_HOME/hooks/herdr-agent-state.sh" ]' \
  "Install Herdr Claude Code integration" \
  env CLAUDE_CONFIG_DIR="$CLAUDE_HOME" herdr integration install claude

OPENCODE_HOME="$CONFIG_DIR/opencode"
step "Create OpenCode config directory" mkdir -p "$OPENCODE_HOME/plugins"
link_file -m "Link agent rules for OpenCode" "$AGENTS_MD" "$OPENCODE_HOME/AGENTS.md"
link_file -m "Link agent-gate plugin for OpenCode" "$MODULE_DIR/opencode/plugins/agent-gate.ts" "$OPENCODE_HOME/plugins/agent-gate.ts"
step --skip-if '[ -f "$OPENCODE_HOME/plugins/herdr-agent-state.js" ]' \
  "Install Herdr OpenCode integration" \
  herdr integration install opencode

link_files "$MODULE_DIR/bin" "$BIN_DIR" omp omp-ui ask agent-gate agent-context agent-ext \
  agent-board agent-quota agent-analytics privileged-request mcp-chrome-devtools agents-index
# Links into this module whose source was removed (Codex/Copilot configs, old helpers).
remove_stale_links "$BIN_DIR"/{quota,codex-quota.py,orch} \
  "${HERDR_APP_HOME:-$CONFIG_DIR/herdr-app}"/mods/agent-gate/{mod.json,main.js} \
  "${CODEX_HOME:-$HOME/.codex}"/{AGENTS.md,hooks.json,rules/internal.rules} \
  "${XDG_DATA_HOME:-$HOME/.local/share}/copilot"/{copilot-instructions.md,hooks/agent-gate.json}
remove_link_if "$BIN_DIR/quota"
remove_link_if "$BIN_DIR/dev-orch"

## - Interactive account setup ------------------------------------------------
# Runs after every install step. Skipped when stdin is not a terminal (CI).
omp_logged_in() { omp models find deepseek-v4-pro 2>/dev/null | grep -q "deepseek-v4-pro"; }
agy_logged_in() { command -v agy >/dev/null 2>&1 && agy models >/dev/null 2>&1; }

step --run-if '[[ -t 0 ]] && ! omp_logged_in' -I \
  "Log in to OpenCode Go (omp)" \
  omp login opencode-go

step --run-if '[[ -t 0 ]] && command -v agy >/dev/null 2>&1 && ! agy_logged_in' -I \
  "Sign in to Antigravity CLI (agy), then run /exit" \
  agy

# Add extra openai-codex accounts anytime with: omp login openai-codex (or omp auth-broker login openai-codex).
# agent-quota tracks each account separately (codex:<id>) and keeps an aggregate codex row.
omp_has_account() { omp usage --json 2>/dev/null | jq -e --arg p "$1" 'any(.reports[]; .provider == $p)' >/dev/null; }
for provider in openai-codex github-copilot; do
  step --run-if "[[ -t 0 ]] && ! omp_has_account $provider" -I \
    "Log in to $provider (omp)" \
    omp login "$provider"
done

# Pi is superseded by omp. Existing Pi config and credentials are left intact.
