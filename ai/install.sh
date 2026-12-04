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

install_herdr_app() {
  run_remote_script "https://releases.herdr.dev/app/install.sh"
}

step "Install or update omp" install_or_update_omp
step "Install or update herdr TUI" install_or_update_herdr
step "Install or update herdr-core (hc)" install_or_update_hc
step "Install or update Herdr app (GUI)" install_herdr_app

HERDR_APP_DIR="${HERDR_APP_HOME:-$CONFIG_DIR/herdr-app}"
step "Create Herdr app config directories" mkdir -p \
  "$HERDR_APP_DIR/themes" "$HERDR_APP_DIR/layouts" \
  "$HERDR_APP_DIR/mods/agent-board" "$HERDR_APP_DIR/mods/agent-ext" \
  "$HERDR_APP_DIR/mods/agents-strip" "$HERDR_APP_DIR/mods/agents-tabs"
for file in mod.json main.js foot-left.svg foot-right.svg preview.svg board.svg status.svg extensions.svg; do
  link_file "$MODULE_DIR/herdr-app/mods/agents-tabs/$file" "$HERDR_APP_DIR/mods/agents-tabs/$file"
done
link_file "$MODULE_DIR/herdr-app/mods/agent-ext/mod.json" "$HERDR_APP_DIR/mods/agent-ext/mod.json"
link_file "$MODULE_DIR/herdr-app/mods/agent-ext/main.js" "$HERDR_APP_DIR/mods/agent-ext/main.js"
link_file -m "Link Herdr app theme (Gruber Darker)" \
  "$MODULE_DIR/herdr-app/themes/gruber-darker.json" "$HERDR_APP_DIR/themes/gruber-darker.json"
step --skip-if 'merge_json --check "$MODULE_DIR/herdr-app/settings.json" "$HERDR_APP_DIR/settings.json"' \
  "Merge Herdr app settings" \
  merge_json "$MODULE_DIR/herdr-app/settings.json" "$HERDR_APP_DIR/settings.json"
step --skip-if 'merge_json --check "$MODULE_DIR/herdr-app/keys.json" "$HERDR_APP_DIR/keys.json"' \
  "Merge Herdr app keybindings" \
  merge_json "$MODULE_DIR/herdr-app/keys.json" "$HERDR_APP_DIR/keys.json"
link_file "$MODULE_DIR/herdr-app/mods/agent-board/mod.json" "$HERDR_APP_DIR/mods/agent-board/mod.json"
link_file "$MODULE_DIR/herdr-app/mods/agent-board/main.js" "$HERDR_APP_DIR/mods/agent-board/main.js"
link_file "$MODULE_DIR/herdr-app/layouts/agents.json" "$HERDR_APP_DIR/layouts/agents.json"
link_file "$MODULE_DIR/herdr-app/mods/agents-strip/mod.json" "$HERDR_APP_DIR/mods/agents-strip/mod.json"
link_file "$MODULE_DIR/herdr-app/mods/agents-strip/main.js" "$HERDR_APP_DIR/mods/agents-strip/main.js"

step --skip-if '[ "$(git -C "$MODULE_DIR" config core.hooksPath)" = .githooks ]' \
  "Enable repository git hooks (format, lint, tests)" \
  git -C "$MODULE_DIR" config core.hooksPath .githooks

# Strips AI co-author lines from every repository's commits. An existing global
# hooksPath of the person's own is left alone.
step --run-if '[ -z "$(git config --global core.hooksPath)" ]' \
  "Install global git hooks (no AI co-authors)" \
  git config --global core.hooksPath "$MODULE_DIR/git-hooks"

step "Create omp agent directory" mkdir -p "$OMP_HOME/extensions"
link_file "$MODULE_DIR/omp/config.yml" "$OMP_HOME/config.yml"
link_file "$MODULE_DIR/omp/models.yml" "$OMP_HOME/models.yml"
link_file "$MODULE_DIR/mcp.json" "$OMP_HOME/mcp.json"
link_file -m "Link omp permission gate extension" \
  "$MODULE_DIR/omp/extensions/agent-gate.ts" "$OMP_HOME/extensions/agent-gate.ts"
link_file "$MODULE_DIR/omp/extensions/agent-context.ts" "$OMP_HOME/extensions/agent-context.ts"
link_file -m "Install omp launcher" "$MODULE_DIR/bin/omp" "$BIN_DIR/omp"

# One instruction file for every agent (omp skips the other agents' copies
# via disabledExtensions in omp/config.yml).
link_file -m "Link agent rules for omp" "$AGENTS_MD" "$OMP_HOME/AGENTS.md"

step "Create Antigravity config directory" mkdir -p "$HOME/.gemini/config"
link_file -m "Link agent rules for agy" "$AGENTS_MD" "$HOME/.gemini/GEMINI.md"
step --skip-if 'merge_json --check "$MODULE_DIR/agy/hooks.json" "$HOME/.gemini/config/hooks.json"' \
  "Merge Antigravity permission gate hook" \
  merge_json "$MODULE_DIR/agy/hooks.json" "$HOME/.gemini/config/hooks.json"

step "Create Claude Code config directory" mkdir -p "$CLAUDE_HOME/agents"
step --skip-if 'merge_json --check "$MODULE_DIR/claude/settings.json" "$CLAUDE_HOME/settings.json"' \
  "Merge Claude Code settings" \
  merge_json "$MODULE_DIR/claude/settings.json" "$CLAUDE_HOME/settings.json"
link_file -m "Link agent rules for Claude Code" "$AGENTS_MD" "$CLAUDE_HOME/CLAUDE.md"
link_file "$MODULE_DIR/claude/agents/reviewer.md" "$CLAUDE_HOME/agents/reviewer.md"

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

link_file -m "Install ask (agent delegation)" "$MODULE_DIR/bin/ask" "$BIN_DIR/ask"
link_file -m "Install agent-gate (permission hook)" "$MODULE_DIR/bin/agent-gate" "$BIN_DIR/agent-gate"
link_file -m "Install agent-context (session reminders)" "$MODULE_DIR/bin/agent-context" "$BIN_DIR/agent-context"
link_file -m "Install agent-ext (skills and plugins)" "$MODULE_DIR/bin/agent-ext" "$BIN_DIR/agent-ext"
link_file -m "Install agent-board snapshot" "$MODULE_DIR/bin/agent-board" "$BIN_DIR/agent-board"
link_file -m "Install agent-quota board" "$MODULE_DIR/bin/agent-quota" "$BIN_DIR/agent-quota"
link_file -m "Install privileged request helper" "$MODULE_DIR/bin/privileged-request" "$BIN_DIR/privileged-request"
link_file -m "Install Chrome DevTools MCP launcher" "$MODULE_DIR/bin/mcp-chrome-devtools" "$BIN_DIR/mcp-chrome-devtools"
# Links into this module whose source was removed (Codex/Copilot configs, old helpers).
remove_stale_links() {
  local f
  for f in "$BIN_DIR"/{quota,codex-quota.py,orch} \
    "${HERDR_APP_HOME:-$CONFIG_DIR/herdr-app}"/mods/agent-gate/{mod.json,main.js} \
    "${CODEX_HOME:-$HOME/.codex}"/{AGENTS.md,hooks.json,rules/internal.rules} \
    "${XDG_DATA_HOME:-$HOME/.local/share}/copilot"/{copilot-instructions.md,hooks/agent-gate.json}; do
    if [ -L "$f" ] && [ ! -e "$f" ]; then rm "$f"; fi
  done
}
step "Remove links to retired agent configs" remove_stale_links
step --run-if '[ -L "$BIN_DIR/quota" ]' "Remove old quota link" rm "$BIN_DIR/quota"
link_file -m "Install agents-index" "$MODULE_DIR/bin/agents-index" "$BIN_DIR/agents-index"
step --run-if '[ -L "$BIN_DIR/dev-orch" ]' "Remove old dev-orch link" rm "$BIN_DIR/dev-orch"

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

omp_has_account() { omp usage --json 2>/dev/null | jq -e --arg p "$1" 'any(.reports[]; .provider == $p)' >/dev/null; }
for provider in openai-codex github-copilot; do
  step --run-if "[[ -t 0 ]] && ! omp_has_account $provider" -I \
    "Log in to $provider (omp)" \
    omp login "$provider"
done

# Pi is superseded by omp. Existing Pi config and credentials are left intact.
