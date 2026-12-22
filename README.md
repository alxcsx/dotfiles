# Dotfiles

Babashka dotfiles manager for Arch Linux and macOS. Just run `./dot`: the launcher
installs `mise` (needs `curl`) and Babashka if they are missing. Set
`DOT_NO_BOOTSTRAP=1` to disable this.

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

See [hosts/README.md](hosts/README.md) for per-machine hardware profiles, installed modules, and quick health checks.

## Dependencies

Each `<module>/module.clj` declares requirements, install steps, and dependencies.
Hard dependencies add missing modules; ordering-only dependencies reorder modules
already selected. See [Writing a dot module](src/dot/README.md).

## Host configuration

Global host selection lives in `hosts/<host>/modules`; module-specific host files live under `<module>/hosts/<host>/`.

## Usage

Install one or more modules:

```sh
./dot install dev zsh ai local-ai
```

Print the current host's module order (`--plan` needs `bb` already on `PATH`), preview
install steps without making changes, or check installed modules:

```sh
./dot --plan
./dot --dry-run install local-ai
./dot status
```

Run the tests (only those touching commits ahead of upstream, or all):

```sh
bb test:changed
bb test
```

The `local-ai` module installs Deno and llama.cpp through `pacman` on Arch or
Homebrew on macOS. The installed `llamacpp/llama-router.sh` in your XDG config
directory starts [`llama-proxy.ts`](local-ai/llamacpp/llama-proxy.ts) on
`127.0.0.1:58000` and supervises `llama-server` on `127.0.0.1:58001`.
On Linux, start it with `systemctl --user start llamacpp-daemon.service`.
On macOS, run `${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/llama-router.sh`
with `deno` and `llama-server` on `PATH`.

Run the proxy tests without models or `llama-server`:

```sh
deno test --allow-net=127.0.0.1 --allow-run=deno local-ai/test/llama-proxy.test.ts
```

Download local GGUF models on demand (for the current host manifest or a hardware profile):

```bash
local-ai-pull --host
local-ai-pull --profile gpu-16gb
```
