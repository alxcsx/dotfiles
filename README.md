# Dotfiles

This repository manages dotfiles for Arch Linux and macOS. Use `./dot` with one
of the commands below. If `bb` cannot run, the launcher
fetches it with `curl` into `.cache/bb/`; [dev/base](dev/base/README.md) installs `mise` and the
global Babashka. Set `DOT_NO_BOOTSTRAP=1` to skip the fetch.

## Terminal interface

`./dotsh` with no arguments opens an interface; with arguments it is `./dot`. `core/unix` links it
into `~/.local/bin`, so it also works as `dotsh` from any folder. Without a terminal it prints the
usage.

| Tab | What it does |
|---|---|
| Modules | Tick modules and yes/no options, tick "Dry run", then press Install or Doctor. Install shows its progress here |
| Doctor | What `./dot doctor` reports for this host; the Doctor button checks the ticked modules instead |
| Drift | `drift` |
| Log | Everything the last or running install printed |

Keys: `↑`/`↓` move or scroll, space or enter toggles or presses, `tab`, `←`/`→` or `1`-`4` change
tabs, `r` runs a report again, `q` quits. The mouse clicks tabs, checkboxes and buttons, and the
wheel scrolls. Hold shift to select text with the mouse in most terminals.

The ticked modules start as this host's selection or list. Install saves them as the selection (see
`select` below) and keeps every shown option's tick as the answer, like `--yes` and `--no`. A dry run
saves nothing.

Install runs inside the interface, with a progress bar by step, the current step and its last output
line. `Ctrl-C` stops it and quits.

- Popups ask for the Git name and email and the hardware profile before it starts, and for the
  admin password when a command needs it and it is not cached. `Esc` cancels. The Git identity is
  never saved, and the password only goes to the elevation command's input.
- Logins and other prompts get the plain terminal. The interface comes back by itself, after Enter
  only when the step failed.

The first start downloads [charm.clj](https://github.com/TimoKramer/charm.clj); `./dot` never needs
it.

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

On a new host, `init` creates `hosts/<host>/modules` (default: `dev/base core/zsh`) and
never overwrites an existing list.

```sh
./dot init
./dot init dev/base core/zsh ai/agents
```

`select` picks the modules of this host without editing the repo. The list is kept in the
dot state directory and replaces `hosts/<host>/modules` for `install`, `update`, `status`,
`doctor` and `--plan` until you reset it.

```sh
./dot select dev/base core/zsh ai/agents
./dot select --reset
```

Some steps ask a question. `options` lists the ones that apply now, with their ids, for the
given modules or this host's list. Answer them ahead with `--yes ID`, `--no ID` or
`--set ID=VALUE`. A real `install` or `update` saves these flags, and the answers typed at a
prompt (an empty line accepts the default), for the host and uses them again. `--dry-run`,
`--plan` and listing with `options` save nothing, nor does a default taken with no console.

```sh
./dot options ai/local
./dot --no sshd --set llama-profile=gpu-8gb install
```

The optional tracked file `hosts/<host>/answers.edn`, a map such as `{"sshd" false}`, answers
questions ahead of time. The first of these wins: flag, local saved answer, host file, console
prompt, default. `options` marks each answer as `local` or `from host file`.

```sh
./dot options --save-host  # merge this host's local answers into the tracked file
./dot options --reset      # delete the local answers, so the questions are asked again
```

Only `--save-host` writes the tracked file, rewriting it without comments. Read the diff
before you commit it. `--reset` leaves it alone, so its answers still apply.

`status` shows one state per module:

| State | Meaning |
|---|---|
| `missing` | in this host's list, not installed |
| `installed` | installed and unchanged since |
| `changed` | installed, but the module's files changed; install it again |
| `dependency` | installed, not listed, needed by a listed module |
| `extra` | installed, not listed and not needed |

`doctor` and `drift` only read: they write nothing and never use sudo. Neither takes
module names.

```sh
./dot doctor
./dot drift
```

- `doctor` checks this host's modules and their dependencies for dangling links into the
  repo, units that are not enabled or active, and pending manual steps. It exits 1 when it
  finds a problem.
- `drift` lists explicitly installed packages (`pacman -Qqe`, or `brew leaves` and casks)
  that no module declares for this OS. It exits 1 only when it fails.

Run the test suites affected by commits you haven't pushed, or run all of them.
`bb test:changed` ignores uncommitted changes, so commit first.

```sh
bb test:changed
bb test
```
