# Dotfiles

Modular dotfiles manager for Arch Linux and macOS, orchestrated via `dot.sh`.

## Modules

- `dev/` - Core development toolchain (`mise`, `uv`, XDG env)
- `zsh/` - Zsh configuration and aliases
- `kitty/` - Kitty terminal configuration
- `emacs/` - Emacs configuration and launchers
- `unix_base/` - Shared Unix host setup
- `arch_desktop/` - Arch Linux desktop environment (Hyprland, Noctalia)
- `arch_server/` - Arch Linux server helpers (including the tty1 `maint_console`, see [its README](arch_server/maint_console/README.md))
- `ai/` - Cross-agent orchestration (`ask`, `agent-gate`, `agent-quota`, `omp`, `claude`, `agy`)
- `local-ai/` - Local `llama.cpp` router (`llamacpp-daemon.service`), hardware/host presets, and on-demand GGUF puller (`local-ai-pull`)
- `macos/` - macOS-specific setup

See [MACHINES.md](MACHINES.md) for per-machine hardware profiles, installed modules, and quick health checks.

## Dependencies

Each module declares its graph in `<module>/depends` (comments allowed):

- `module` is a hard dependency; `~module` orders modules without installing them.
- `<os>:<entry>` applies a hard or ordering-only edge only on `<os>` (for example `macos:~emacs`).
- `@<os>` restricts the module to an OS accepted by `is_os`; several `@` lines are any-of.

## Host configuration

Global host selection lives in `hosts/<host>/modules`; module-specific host files live under `<module>/hosts/<host>/`.

## Helpers

- `.utils/compat.sh` - macOS Homebrew and GNU userland compatibility.
- `.utils/ui.sh`, `.utils/platform.sh` - colors, output, prompts, and OS/host/directory setup.
- `.utils/step.sh`, `.utils/link.sh` - step DSL, assertions, and symlink/linking helpers.
- `.utils/systemd.sh`, `.utils/system.sh` - systemd units plus macOS defaults and btrfs helpers.
- `.utils/state.sh` - installed-module state updates and legacy migrations.
- `.utils/packages.sh`, `.utils/resolve.sh` - package management and module dependency resolution.

## Usage

Install one or more modules:

```bash
./dot.sh install dev zsh ai local-ai
```

Preview without making changes:

```bash
./dot.sh --dry-run install local-ai
```

Check installed module status:

```bash
./dot.sh status
```

Run the tests (only those touching commits ahead of upstream, or all):

```bash
.tests/run
.tests/run --all
```

Download local GGUF models on demand (for the current host manifest or a hardware profile):

```bash
local-ai-pull --host
local-ai-pull --profile gpu-16gb
```
