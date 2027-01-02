# Dotfiles

This repository manages dotfiles for Arch Linux and macOS. Use `./dotsh` with one
of the commands below. If `bb` cannot run, it
fetches it with `curl` into `.cache/bb/`; [dev/base](dev/base/README.md) installs `mise` and the
global Babashka. Set `DOT_NO_BOOTSTRAP=1` to skip the fetch.

## Terminal interface

`./dotsh` with no arguments opens an interface; with arguments it runs that command. `core/unix`
links it into `~/.local/bin`, so it also works as `dotsh` from any folder. Without a terminal, no
arguments prints the usage.

| Tab | What it does |
|---|---|
| Modules | Tick modules and yes/no options, tick "Dry run", then press Install or Doctor. Install shows a table of the modules, a progress bar and a summary here |
| Doctor | What `./dotsh doctor` reports for this host; the Doctor button checks the ticked modules instead |
| Drift | Packages installed by hand that no module declares, so a fresh install would not have them. Add them to a module's `:packages` or uninstall them |
| Log | Everything the last or running install printed, in colour, with search |

Modules are a tree by folder (`core`, `dev`, …). Beside it are the `README.md` of the row under the
cursor, and the options.

Keys: `tab` or `1`-`4` change tabs, `↑`/`↓` move or scroll, `q` quits.

- Modules: space ticks a module or a whole group, enter folds or unfolds a group (and ticks a
  module), `←`/`→` collapse and expand, `PgUp`/`PgDn` scroll the README.
- Doctor and Drift: `r` runs the report again.
- Log: `g` or `Home` goes to the top, `G` or `End` to the bottom, `/` searches (type, enter),
  `n`/`N` move between matches, `Esc` clears.

The mouse clicks tabs, checkboxes, buttons and group names, and the wheel scrolls, over the README
too. Hold shift to select text with the mouse in most terminals.

The ticked modules start as this host's selection or list. Install saves them as the selection (see
`select` below) when they differ from the host list, and keeps every shown option's tick as the answer, like `--yes` and `--no`. A dry run
saves nothing.

Install runs inside the interface, with a progress bar by step, the current step and its last output
line. `Ctrl-C` stops it and quits.

- Popups ask for the Git name and email and the hardware profile before it starts, and for the
  admin password when a command needs it and it is not cached. `Esc` cancels. The Git identity is
  never saved, and the password only goes to the elevation command's input.
- Logins and other prompts get the plain terminal. The interface comes back by itself, after Enter
  only when the step failed.

The first start downloads [charm.clj](https://github.com/TimoKramer/charm.clj); commands never need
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
./dotsh install dev/base core/zsh ai/agents ai/local
```

Print the current host's module order, preview install steps, or check which
modules the installer recorded as installed. `--plan` needs a working `bb` on
`PATH` and skips launcher setup. `--dry-run` previews the steps but does not
skip launcher setup.

```sh
./dotsh --plan
./dotsh --dry-run install ai/local
./dotsh status
```

On a new host, `init` creates `hosts/<host>/modules` (default: `dev/base core/zsh`) and
never overwrites an existing list.

```sh
./dotsh init
./dotsh init dev/base core/zsh ai/agents
```

`select` picks the modules of this host without editing the repo. The list is kept in the
dot state directory and replaces `hosts/<host>/modules` for `install`, `update`, `status`,
`doctor` and `--plan` until you reset it.

```sh
./dotsh select dev/base core/zsh ai/agents
./dotsh select --reset
```

Some steps ask a question. `options` lists the ones that apply now, with their ids, for the
given modules or this host's list. Answer them ahead with `--yes ID`, `--no ID` or
`--set ID=VALUE`. A real `install` or `update` saves these flags, and the answers typed at a
prompt (an empty line accepts the default), for the host and uses them again. `--dry-run`,
`--plan` and listing with `options` save nothing, nor does a default taken with no console.

```sh
./dotsh options ai/local
./dotsh --no sshd --set llama-profile=gpu-8gb install
```

The optional tracked file `hosts/<host>/answers.edn`, a map such as `{"sshd" false}`, answers
questions ahead of time. The first of these wins: flag, local saved answer, host file, console
prompt, default. `options` marks each answer as `local` or `from host file`.

```sh
./dotsh options --save-host  # merge this host's local answers into the tracked file
./dotsh options --reset      # delete the local answers, so the questions are asked again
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
./dotsh doctor
./dotsh drift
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
