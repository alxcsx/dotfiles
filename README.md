# Dotfiles

This repository manages dotfiles for Arch Linux and macOS. Use `./dot` with one
of the commands below. If `bb` cannot run, the launcher
fetches it with `curl` into `.cache/bb/`; `dev/base` installs `mise` and the
global Babashka. Set `DOT_NO_BOOTSTRAP=1` to skip the fetch.

## Modules

A module is any folder with a `module.clj`, named by its path from the repo root
(`core/unix`). The folders above it (`core/`, `ai/`) only group modules.

- `dev/base/` - What every host gets: Git, Podman, search tools, Python, Node, Deno, Babashka, Lua, Clojure and shell tooling, XDG environment variables
- `dev/backend/` - Erlang, Elixir, Java and Rust
- `dev/gamedev/` - .NET, C# and F# language servers, OmniSharp and gdtoolkit
- `dev/devops/` - kubectl, Tilt, minikube, Kustomize and just
- `core/zsh/` - Zsh configuration and aliases
- `extra/mntssh/` - `mntssh`, which mounts remote folders over sshfs under `~/mnt`
- `extra/syncthing/` - Syncthing folder sync between machines
- `extra/kitty/` - Kitty terminal configuration
- `dev/emacs/` - Emacs configuration and launchers
- `core/unix/` - Shared Unix host setup
- `arch/desktop/` - Arch Linux desktop environment (Hyprland, Noctalia)
- `arch/server/` - Arch Linux server helpers, including the tty1 `maint_console` (see [its README](arch/server/maint_console/README.md))
- `ai/agents/` - Tools for running and coordinating agents (`ask`, `agent-gate`, `agent-quota`, `omp`, `claude`, `agy`)
- `extra/herdr/` - Herdr terminal UI, desktop app with its mods, and its agent integrations
- `extra/backup/` - Restic off-site backup, btrfs snapshots and a hygiene scan (see [its README](extra/backup/README.md))
- `ai/local/` - Local `llama.cpp` router (`llamacpp-daemon.service`), presets for hosts and hardware, and a GGUF model downloader (`local-ai-pull`)
- `macos/desktop/` - macOS-specific setup
- `macos/emacs-client/` - Emacs Client app and LaunchAgent, added by `macos/desktop`

See [hosts/README.md](hosts/README.md) for hardware profiles, module lists, and
quick health checks for each machine.

## Dependencies

Each `<module>/module.clj` declares requirements, install steps, and dependencies.
Hard dependencies run on every install, unless you pass `--no-deps`. Ordering-only dependencies
set the order of modules already selected. See [Writing a dot module](src/dot/README.md).

## Host configuration

List a host's modules in `hosts/<host>/modules`. Put settings for one module and
host under `<module>/hosts/<host>/`.

## Usage

Install one or more modules:

```sh
./dot install dev/base core/zsh ai/agents ai/local
```

Print the current host's module order, preview install steps, or check which
modules the installer recorded as installed. `--plan` needs a working `bb` on
`PATH` and skips launcher setup. `--dry-run` previews the steps but does not
skip launcher setup.

```sh
./dot --plan
./dot --dry-run install ai/local
./dot status
```

Run the test suites affected by commits you haven't pushed, or run all of them.
`bb test:changed` ignores uncommitted changes, so commit first.

```sh
bb test:changed
bb test
```

The `ai/local` module installs Deno and llama.cpp through `pacman` on Arch or
Homebrew on macOS. The installed `llamacpp/llama-router.sh` in your XDG config
directory starts [`llama-proxy.ts`](ai/local/llamacpp/llama-proxy.ts) on
`127.0.0.1:58000`. The proxy runs `llama-server` on `127.0.0.1:58001`.
On Linux, start it with `systemctl --user start llamacpp-daemon.service`.
On macOS, run `${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/llama-router.sh`
with `deno` and `llama-server` on `PATH`.

Run the proxy tests without models or `llama-server`:

```sh
deno test --allow-net=127.0.0.1 --allow-run=deno ai/local/test/llama-proxy.test.ts
```

Download GGUF models for the current host or for a hardware profile:

```bash
local-ai-pull --host
local-ai-pull --profile gpu-16gb
```

On Linux, `gpu-mode.service` stops the local AI while a Steam game, Blender or Unity runs, and starts it again 30 seconds after.
`gpu-mode gaming` holds the GPU free by hand, `gpu-mode halt` also stops the alexshub runner and its jobs, `gpu-mode auto` returns to
detection and `gpu-mode status` shows the state. Set `GPU_MODE_APPS` (comma-separated program names) in the service to watch others.
