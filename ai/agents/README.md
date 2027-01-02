# Agents

Installs the coding agent CLIs and links their shared rules, permission gates and settings, plus
the scripts for running and coordinating them.

```sh
./dotsh install ai/agents
```

Runs on Linux and macOS and depends on [dev/base](../../dev/base/README.md). See
[module.clj](module.clj) for the step list.

## What install changes

- Packages: on Arch `arch:aur:claude-code` and `arch:aur:cc-switch` (AUR, needs `yay`), plus
  `jq`, `bubblewrap`, `socat`, `chromium`, `firefox`, `imagemagick` and `poppler`. On macOS the
  `claude-code` and `cc-switch` casks. Also installs `ast-grep`, `hyperfine`, `yq`,
  `difftastic`, `duckdb`, `scc` with `mise`, and `pgcli`, `sqlfluff`, `check-jsonschema` with
  `uv`.
- Remote installers:
  - `omp` from `https://omp.sh/install` into `${XDG_DATA_HOME:-~/.local/share}/omp/bin`
  - `opencode` from `https://opencode.ai/install --no-modify-path`, linked into `~/.local/bin/opencode`
  - `agy` (Antigravity CLI) from `https://antigravity.google/cli/install.sh` into `~/.local/bin`
  - `hc` (Herdr core) from `https://releases.herdr.dev/core/install.sh` into `~/.local/bin`
  - Existing installs are updated (`omp update`, `claude update`, `agy update`, `hc update`,
    `opencode upgrade`).
- Shared rules: [config/AGENTS.md](config/AGENTS.md) is linked to `~/.omp/agent/AGENTS.md`,
  `~/.gemini/GEMINI.md`, `${CLAUDE_CONFIG_DIR:-~/.claude}/CLAUDE.md` and
  `~/.config/opencode/AGENTS.md`. Linked files are backed up to
  `${XDG_STATE_HOME:-~/.local/state}/dotfiles/backups/` before being replaced.
- LLM settings:
  - `omp`: links `mcp.json`, `config.yml`, `models.yml`, `extensions/agent-gate.ts` and
    `extensions/agent-context.ts` into `~/.omp/agent/`, and creates `foreign-config-reviewed` so
    omp does not block on its first-run import question.
  - `agy`: merges [agy/hooks.json](agy/hooks.json) into `~/.gemini/config/hooks.json` and
    [agy/settings.json](agy/settings.json) into
    `~/.gemini/antigravity-cli/settings.json`.
  - Claude Code: merges [claude/settings.json](claude/settings.json) into
    `${CLAUDE_CONFIG_DIR:-~/.claude}/settings.json`, links
    [claude/agents/reviewer.md](claude/agents/reviewer.md) into `agents/`, and installs or updates
    the plugins listed in `enabledPlugins` from `anthropics/claude-plugins-official`.
  - OpenCode: links `opencode/plugins/agent-gate.ts` into `~/.config/opencode/plugins/`.
- Scripts linked into `~/.local/bin`: `omp`, `omp-ui`, `ask`, `agent-gate`, `agent-kit`,
  `agent-context`, `agent-ext`, `agent-board`, `agent-quota`, `agent-analytics`,
  `privileged-request`, `mcp-firefox-devtools`, `agents-index`, `agent-doctor`.
- Skills: runs `agent-kit sync`, which sparse-clones the upstream skills listed in
  [config/kits.json](config/kits.json) into `${XDG_DATA_HOME:-~/.local/share}/agent-kits`.
  Skills in `ai/agents/skills/` are already in this repository.
- Logins: at a terminal, it asks only for accounts that are not signed in:
  OpenCode Go (`omp login opencode-go`), Antigravity (`agy`), openai-codex (omp), and
  github-copilot (omp, skipped while `github-copilot` is in `config/disabled.json`).

## Configuration files

| File | Purpose |
|---|---|
| [config/AGENTS.md](config/AGENTS.md) | Shared rules linked as every agent's `AGENTS.md`/`CLAUDE.md`/`GEMINI.md` |
| [config/DELEGATING.md](config/DELEGATING.md) | Delegation guide printed by `ask --guide` |
| [overrides/ai/agents/config/roles.json](../../overrides/ai/agents/config/roles.json) | Roles (`implement`, `hard`, `review`, `review-deep`, `local`, `read`, `quick`, `explore`, `ui`), their candidate models, effort, kits and limits |
| [config/kits.json](config/kits.json) | Kits: skills, briefs and stop checks |
| [config/boosts.json](config/boosts.json) | Temporary quota boosts (`until`, `days`) |
| [config/disabled.json](config/disabled.json) | Agents, providers, models or providers/models switched off; currently `["github-copilot"]` |
| [config/task.schema.json](config/task.schema.json) | JSON schema for `ask --spec <file>` |

`ask --disable|--enable <id>` edits `config/disabled.json`, and `ask --disabled` lists what is off.
`ask --sync` regenerates omp's model roles from `roles.json`. `agent-doctor` checks models, kits,
local AI, rules and context on this machine.

## Commands

```sh
ask --guide                          # delegation guide
ask auto "task with several files" # let the judge choose a role
ask implement "fix the parser"      # choose a role: implement, hard, review, quick, explore, ui
ask --spec task.json                # run a spec from ai/agents/config/task.schema.json
ask --for <child> review "what to check"  # review a child's finished work
ask --ls                             # live children and their latest progress
ask --wait                           # wait until children stop
ask --done <child>                  # close a child
ask --stats --detail                # reports, duration and accept[] results per model

agent-kit list                      # kits, skills and checks
agent-kit sync                      # fetch upstream skills into the data directory
agent-kit check [kit...]            # run kit checks against current changes

agent-doctor                         # check tools, models, local AI, kits, rules, context, habits
agent-context handoff [terms]       # search pending handoff notes
agent-context save <topic>          # save a handoff note from stdin
agent-context review                # list all handoff notes

privileged-request check            # check for a Polkit/osascript dialog
privileged-request run "why this needs root" <<'EOF'
#!/bin/bash
systemctl restart some-service
EOF
```

`ask` starts children in Herdr core (`hc`) and needs a running Herdr session. `privileged-request`
runs one reviewed script with the system's elevation dialog and never caches sudo. `agent-context`
also runs as a hook on Stop, UserPromptSubmit and ExitPlanMode to enforce context limits and
suggest handoffs; thresholds are `AGENT_CONTEXT_WARN` (100000) and `AGENT_CONTEXT_URGENT` (150000).
`agent-gate` is the permission gate used by all four agents.
