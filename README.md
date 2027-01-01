# Dotfiles

This repository manages dotfiles for Arch Linux and macOS. Use `./dot` with one
of the commands below. If `bb` cannot run, the launcher
fetches it with `curl` into `.cache/bb/`; [dev/base](dev/base/README.md) installs `mise` and the
global Babashka. Set `DOT_NO_BOOTSTRAP=1` to skip the fetch.

## Modules

A module is any folder with a `module.clj`, named by its path from the repo root
(`core/unix`). The folders above it only group modules. Each module's README says what it does.

- dev: [dev/base](dev/base/README.md), [dev/backend](dev/backend/README.md), [dev/gamedev](dev/gamedev/README.md), [dev/devops](dev/devops/README.md), [dev/emacs](dev/emacs/README.md)
- core: [core/zsh](core/zsh/README.md), [core/unix](core/unix/README.md)
- extra: [extra/mntssh](extra/mntssh/README.md), [extra/syncthing](extra/syncthing/README.md), [extra/kitty](extra/kitty/README.md), [extra/herdr](extra/herdr/README.md), [extra/backup](extra/backup/README.md)
- ai: [ai/agents](ai/agents/README.md), [ai/local](ai/local/README.md)
- arch: [arch/desktop](arch/desktop/README.md), [arch/server](arch/server/README.md)
- macos: [macos/desktop](macos/desktop/README.md), [macos/emacs-client](macos/emacs-client/README.md)

[hosts/README.md](hosts/README.md) covers each machine. [Writing a dot module](src/dot/README.md)
covers dependencies and the module format.

## Host configuration

List a host's modules in `hosts/<host>/modules`. Put settings for one module and
host under `<module>/hosts/<host>/`.

## Usage

Install one or more modules. Hard dependencies run on every install unless you pass `--no-deps`.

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
