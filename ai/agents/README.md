# Agents

This module installs omp, Claude Code, Antigravity CLI (`agy`) and OpenCode. It gives them shared instructions and a permission gate. The `ask` command delegates work to child agents in Herdr core (`hc`).

## Layout

| Path | What it contains |
|---|---|
| [module.clj](module.clj) | Packages, client installers, settings, links and login steps |
| [config/AGENTS.md](config/AGENTS.md) | Shared instructions linked into all four clients |
| [config/DELEGATING.md](config/DELEGATING.md) | Delegation guide, also available with `ask --guide` |
| [config/roles.json](config/roles.json) | Roles, candidate models and settings such as effort and sandbox |
| [config/kits.json](config/kits.json) | Kits that attach instructions, skills and checks to tasks |
| [config/disabled.json](config/disabled.json), [config/boosts.json](config/boosts.json) | Disabled agents, providers and models; temporary quota boosts |
| [config/task.schema.json](config/task.schema.json) | Schema for JSON task specs |
| [omp/](omp/), [claude/](claude/), [agy/](agy/), [opencode/](opencode/) | Client settings, hooks and extensions |
| [bin/](bin/), [src/](src/), [skills/](skills/) | Command entry points, implementations and bundled skills |

## Usage

From the repository root on Arch Linux or macOS:

```sh
./dotsh install ai/agents
```

The module depends on [dev/base](../../dev/base/README.md). On Arch, install `yay` first for the Claude Code and CC Switch AUR packages. The module runs upstream installers for omp, OpenCode, Antigravity CLI and Herdr core, or updates existing installations. It links wrappers and tools into `~/.local/bin`, links the shared instructions, merges Claude Code and Antigravity settings, and runs `agent-kit sync` to fetch upstream skills. At a terminal it can prompt for OpenCode Go, Antigravity, OpenAI Codex and GitHub Copilot logins. GitHub Copilot is disabled by default.

### Delegate a task

Run `ask` from your project's terminal in an active Herdr session:

```sh
ask --guide
ask auto "Find where the parser handles empty input"
ask implement "Add a regression test for empty input"
ask implement --spec task.json
ask --ls
ask --wait
ask --stats --detail
```

Use `ask --done "$child"` to close a child by name, or `ask --for "$child" review "Check the empty-input behavior"` to review its finished work. The [delegation guide](config/DELEGATING.md) covers task specs, roles and sandbox options. The `local` and `read` roles need matching models from [Local AI](../local/README.md).

To change candidate models checkout-wide, copy `config/roles.json` to `overrides/ai/agents/config/roles.json` and edit the copy. For one host, use `hosts/<host>/ai/agents/config/roles.json` or `overrides/ai/agents/hosts/<host>/config/roles.json` instead; the `hosts/` copy at the checkout root takes precedence. Run `ask --sync` after changing the roles to regenerate omp's model roles. Use `ask --disable ID`, `ask --enable ID` and `ask --disabled` to manage `config/disabled.json`.

### Manage kits and sessions

```sh
agent-kit list
agent-kit sync
agent-kit check
agent-doctor
agent-context review
agent-context handoff parser
privileged-request check
```

`agent-kit sync` stores upstream skills in `${XDG_DATA_HOME:-$HOME/.local/share}/agent-kits`. Pass kit names to `agent-kit check` or let it use `ASK_KIT`. `agent-doctor` checks tools, models, local AI, kits and agent configuration. `agent-context save TOPIC` reads a handoff note from stdin. The Claude Code and omp context hooks use `AGENT_CONTEXT_WARN` and `AGENT_CONTEXT_URGENT`, which default to 100000 and 150000 tokens.

`privileged-request run "reason for elevation" < script.sh` displays one script for review before requesting elevation with Polkit on Linux or the administrator dialog on macOS. It does not cache sudo credentials.

## Licence

[AGPL-3.0](../../LICENSE). Clients, plugins and skills fetched from other projects retain their upstream licences.
