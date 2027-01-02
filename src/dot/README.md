# dotsh engine

The engine resolves a host's modules and runs their install steps. Use the CLI
to preview changes, install modules or inspect the machine; use the module DSL
to describe what an install should do.

## Layout

- [`main.clj`](main.clj) runs commands. [`catalog.clj`](catalog.clj) discovers modules,
  [`resolve.clj`](resolve.clj) orders them, and [`module.clj`](module.clj) loads their recipes.
- [`step.clj`](step.clj) interprets steps and [`exec.clj`](exec.clj) runs commands.
- [`system.clj`](system.clj) resolves paths and resources. The CLI and TUI use this
  checkout for all three roots: `:engine-root` for installer files, `:module-root`
  for recipe discovery and command working directories, and `:config-root` for
  `hosts/` and `overrides/`. Callers of the engine can set these context keys
  separately; each defaults to `:repo`. The CLI has no extra module search path.

## Usage

### Commands

Run `./dotsh help` for the command-line help. With no arguments, the launcher
opens the [terminal interface](tui/README.md) if stdin and stdout are terminals;
otherwise it prints usage. `core/unix` links the launcher into the user bin
directory (normally `~/.local/bin`), so `dotsh` can run from any directory when
that directory is on `PATH`.

| Command | What it does |
|---|---|
| `install [module...]` | Install the named modules or, with no names, the host's selection or tracked list |
| `update` | Reinstall the host's selection or tracked list; takes no module names |
| `status` | Report recorded install state |
| `doctor` | Check for dangling links, disabled or inactive units, and pending manual steps |
| `drift` | List explicitly installed packages not accounted for by the recipes on this platform |
| `init [module...]` | Create the host's tracked module list without overwriting it; defaults to `dev/base core/zsh` |
| `select module...` | Save a local selection in place of the tracked list |
| `options [module...]` | List applicable questions for those modules or the current selection or list |
| `help` | Show usage |

| Flag | What it does |
|---|---|
| `-h`, `--help` | Show usage |
| `-v`, `--verbose` | Show more output |
| `--plan` | Print module order for `install` or `update`; on its own, defaults to `install` |
| `--dry-run` | Preview steps without changing install state |
| `--no-deps` | Do not add hard dependencies; dependencies already selected still affect ordering |
| `--no-halt` | Continue past failures but return a nonzero exit status |
| `--yes ID`, `--no ID`, `--set ID=VALUE` | Supply a [step answer](#questions) |
| `options --save-host` | Merge local answers into `hosts/<host>/answers.edn` |
| `options --reset` | Clear local answers, leaving tracked answers unchanged |
| `select --reset` | Drop the local selection |

```sh
./dotsh --plan install dev/base core/zsh
./dotsh --dry-run install dev/base core/zsh
./dotsh select dev/base core/zsh
./dotsh install
./dotsh select --reset
```

If `bb` cannot run, the launcher can use a cached Babashka in `.cache/bb/`.
If there is no cache, it can download Babashka using `curl` and Bash. `--plan`
and `DOT_NO_BOOTSTRAP=1` disable the download; `--dry-run` does not.

State lives in `$XDG_STATE_HOME/dotfiles` (default `~/.local/state/dotfiles`).
The host name comes from `DOT_HOST`, the remembered name, macOS's
`LocalHostName`, `hostname -s`, or `uname -n`, in that order. The local
selection replaces the tracked list for `install`, `update`, `--plan`, `options`,
`status` and `doctor` when no module names are supplied. See
[host configuration](../../hosts/README.md) for the tracked files.

| `status` label | Meaning |
|---|---|
| `missing` | Selected but not recorded as installed |
| `installed` | Selected and recorded as installed, with no change detected |
| `changed` | Selected and recorded as installed, but its recipe or resource files differ |
| `dependency` | Installed, not selected, and needed by the selection |
| `extra` | Installed, not selected, and not needed by the selection |

### Writing a module

Place `module.clj` in a directory under the module root. Discovery skips hidden
directories and the root's `src/` and `test/` trees. The module ID is its path
from the module root (`core/unix`); use that ID in host lists, `:needs` and
`:after`. Start the recipe with `dot.module/defmodule` instead of `ns`, using a
dotted namespace (`core.unix`), and include one `install` form. For example:

```clojure
(dot.module/defmodule extra.kitty
  {:after [core/zsh]
   :packages ["cask:kitty" "linux:kitty"]})

(install
  (link "kitty.conf" "theme.conf" :into (config "kitty")))
```

Keep recipes under the module root, including vendored modules or submodules.
The loader adds a module's own `src/` to the classpath before loading it, so
`:require` can refer to namespaces defined there.

Use `step` for a custom action. Put steps that run before `install` in `requires`:

```clojure
(requires
  (mise "yq"))

(install
  (mkdir (config "my-module"))
  (step "Create the default config"
    :unless (fs/exists? (config "my-module" "config.yml")) ; needs :require [[babashka.fs :as fs]]
    (sh "my-tool" "init")))
```

### Header

All keys are optional, and unknown ones are rejected.

- `:needs [dev/base]` adds that module to the plan and runs it first, unless `--no-deps` is set.
- `:after [core/zsh]` puts `core/zsh` first if it is already selected. Both `:needs` and
  `:after` order selected modules, even under `--no-deps`.
- `:os #{:linux :macos}` limits the module to the named operating systems or
  distributions. Leave it out to allow all of them.
- `:packages` are installed before the `requires` steps. See [Package prefixes](#package-prefixes).
- `:require` adds namespace requires as in `ns`. You can use the verbs below without importing them.

### Verbs

The verbs are referred by `defmodule`; the list is `verbs` in `src/dot/module.clj`.

| Verb | What it does |
|---|---|
| `requires`, `install` | Optional early steps after `:packages`, then required main install steps |
| `step` | `(step desc options... body...)`: one step with `:when`, `:unless`, `:ask`, `:interactive`, `:backup` |
| `sh` | Run a command from the module root with literal arguments; returns the exit status. An optional leading map takes `:env` plus process options |
| `sh-interactive` | `sh` with the terminal attached, for commands that prompt |
| `ok?` | True when the command exists and succeeds |
| `out` | Trimmed stdout of a command, or nil when it fails |
| `which` | True when a program is on `PATH` |
| `os?` | True when running on the named OS or distro (`:linux`, `:macos`, `:arch`, ...) |
| `on` | Keep steps for one OS or distro: `(on :macos step...)` |
| `ctx` | The run context map (`:module`, `:module-dir`, `:repo`, `:host`, `:os`, `:distro`, `:arch`, `:dirs`, `:dry-run`) |
| `here` | A path inside the module folder; see [Your own files](#your-own-files) |
| `host-file` | This host's copy of a file, or nil |
| `home`, `config`, `bin`, `data`, `cache`, `state-home`, `units` | Home and XDG path helpers; `units` is `systemd/user` under the config directory |
| `mkdir` | Ensure directories exist |
| `link` | `(link src... :into dir)` links each file under its own name; `(link src :to dest)` names it. `:desc` overrides the step name |
| `link-tree` | Link every file below `src` into `dest`: `(link-tree src dest :backup true :prune true)` (`:backup` defaults to true) |
| `shell-links` | Link `shell/{env,rc}.zsh` into Zsh's `conf.d` as `module-name.zsh` |
| `packages` | Build the package-install step for the given names |
| `mise` | `(mise "tool")` or `(mise "tool" "version")` through mise |
| `uv` | Install or update tools through `uv tool install` |
| `run-now!` | Run steps from inside another step, stopping at the first failure; returns the exit status |
| `migration` | Add the steps of a `<module>/migrations/<yyyy-mm-dd>-<name>.clj` file |
| `merge-json-step` | Deep-merge the module's JSON file (and the host copy) into a destination |

`dot.module/checks`, `dot.module/resource` and `dot.module/layers` are called namespaced; see
[Doctor and drift](#doctor-and-drift) and [Your own files](#your-own-files).

### Your own files

Keep shared defaults in the module and local settings under `overrides/` or
`hosts/` in the config root. For a relative path `rel`, `dot.module/resource`,
`link` and `shell-links` use the first existing copy:

1. Config root: `hosts/<host>/<module>/<rel>`
2. Config root: `overrides/<module>/hosts/<host>/<rel>`
3. Module root: `<module>/hosts/<host>/<rel>` (a fallback supported by the loader)
4. Config root: `overrides/<module>/<rel>`
5. Module root: `<module>/<rel>`

`(host-file rel)` only looks for the host-specific copies (1–3). `(here rel)`
always points inside the recipe's own directory. For a directory,
`(dot.module/layers rel)` returns the recipe copy, shared override and the
winning host copy, in that order, omitting missing paths. `link-tree` overlays
those directories file by file, with later copies winning. The recipe directory,
its shared override directory and this host's config directory all count
toward the module's `changed` status.

### Package prefixes

| Prefix | Applies to | Installed with |
|---|---|---|
| none | all platforms | default manager (`pacman`, `brew`, `apt-get`) |
| `arch:` | Arch Linux only | `pacman` |
| `macos:` | macOS only | `brew` |
| `linux:` | Linux only | default manager |
| `ubuntu:` | Ubuntu only | `apt-get` |
| `debian:` | Debian only | `apt-get` |
| `aur:` | Arch Linux only | `yay` |
| `cask:` | macOS only | `brew install --cask` |

`require-pkgs` in `src/dot/pkg.clj` groups packages by kind. It runs
`sudo pacman -S --needed --noconfirm` and `yay -S --needed --noconfirm` for `aur:` on Arch,
`brew install --cask` then `brew install` on macOS, and `sudo apt-get install -y` on Ubuntu/Debian.
Name translations (for example `fd` to `fd-find` on apt) are in `translations` in `src/dot/pkg.clj`.

Install `yay` yourself on Arch before installing modules that use `aur:`.

### Steps

- Loading the file must not change the machine. `--plan` loads it to compute the
  module order without building steps. `--dry-run` builds steps, checks their
  conditions, and evaluates the arguments of plain commands it prints. Put
  changes inside a `step` body and keep command arguments free of side effects.
- `(step desc options... body...)` fails when the body throws, returns `false`,
  or returns a nonzero integer. Make the step safe to repeat or give it a condition.
- Keep `:unless` and `:when` read-only and offline. The engine checks `:unless` first.
- `:interactive true` gives command steps terminal I/O.
- `:backup "path"` copies an existing file to `backups/` in the state directory
  before the step runs. With `:backup true`, use a single `sh` call with no
  options map. The target is its last argument (the one at index 2 for `git`).
- `sh` takes literal arguments with no shell parsing.
- `(on :macos step...)` keeps steps for one OS or distro. Steps may be nil or nested in vectors.
- `--no-halt` continues past failed steps and modules. If a module fails, the
  command exits nonzero and does not record it as newly installed. Dry-run never
  writes state.

### Questions

Run `./dotsh options` to see which questions apply now. The output labels saved
answers as `local` or `from host file`. Pass `--yes`, `--no` or `--set` on
`install` or `update` to answer ahead of time, or on `options` to validate flags
without saving them.

A step that needs a decision declares it with `:ask`. Modules never prompt by hand, so
`./dotsh options` and other frontends can list every question.

```clojure
(step "Configure the OpenSSH server"
  :unless (ok? "systemctl" "is-enabled" "--quiet" "sshd")
  :ask {:id "sshd" :question "Configure the OpenSSH server?" :default false}
  (sh "sudo" "systemctl" "enable" "--now" "sshd"))
```

- `:id` is stable and unique: flags and saved answers use it. `:question` is the prompt.
- A boolean `:default` makes a yes/no question. A no skips the body and the step succeeds;
  `:hint "..."` is then printed.
- A string `:default` makes a text question. The body reads the value with `(:answer (ctx))`.
  `:choices [...]` limits the values: other flags are rejected and other answers are not saved
  or reused. A value typed at the console still reaches the body, which must check it.
- Whether the question applies is decided by `:when` and `:unless` alone, so put every
  check there. The map is evaluated only when needed, with the same rules as conditions.
- The answer is the command-line flag, else the local saved one, else the one in the tracked
  `hosts/<host>/answers.edn`, else the console prompt, else the default. A dry run never prompts.
- A real run saves flags and console answers (an empty line accepts the default) in the state
  directory. A default taken with no console is not saved. Only `./dotsh options --save-host`
  writes the tracked file, rewriting it without comments. Review the diff before committing.
- Secrets are not questions: read them from the console in the body and never save them.
- The Git identity answers (`git-name`, `git-email`) are never saved or read from
  answer files. See `never-saved` in [`answers.clj`](answers.clj).

`(dot.answers/questions env plan)` returns the applying questions (with `{:done? true}`, also the already satisfied ones, marked `:done`) of a resolved plan as
`{:module :id :type :text :default :saved :source}` maps, without running any step. `:saved`
is the stored answer and `:source` is `:local` or `:host`; both are nil when there is none.

### Doctor and drift

`./dotsh doctor` and `./dotsh drift` build steps and read their data. They never run a
step's `:cmd` or `:fn`, write nothing and never use sudo, so keep step building
read-only.

- `doctor` covers this host's modules and their hard dependencies by default.
  It exits 1 if it finds a problem and takes no module names on the CLI. It reports
  dangling links into the repo, units that are not enabled or active, and pending
  manual steps. The units are the ones `systemd/systemd-enable` is called for while
  steps are built. A call inside a step body, such as an optional feature, is not seen.
- `drift` supports Arch (`pacman -Qqe`) and macOS (`brew leaves` and installed
  casks). It takes no module names and lists discrepancies without failing; a
  failed package query exits 1. It collects `:pkgs` from `packages` steps in all
  recipes for the current OS. List packages installed by custom steps in
  `undeclared-installs` in [`drift.clj`](drift.clj).

Declare a manual step next to the module that needs it:

```clojure
(dot.module/checks
 {:desc "Write the repository passphrase to ~/.config/restic/password"
  :ok (fs/regular-file? (config "restic" "password"))})
```

`:desc` says what to do and `:ok` is true once it is done. Only `doctor` evaluates
the checks, with the same verbs and context as steps. Keep them read-only and offline.

### Migrations

A migration is a one-off change to a host, such as removing what a dropped feature
left behind. Put it in `<module>/migrations/<yyyy-mm-dd>-<name>.clj`:

```clojure
(dot.module/defmigration extra.kitty.migrations.drop-legacy-link
  {:require [[dot.link :as link]]})

(migration
  (link/remove-stale-links (str (bin "kitty-legacy"))))
```

The installer runs the ones this host has not recorded, oldest name first, before
the module's `:packages` and steps. The body takes the same steps as `install`.

- A migration is recorded in `migrations.txt` in the state directory as
  `<host>|<module>/<filename without .clj>`, and only when all its steps succeed. A failed one runs
  again next time, and with it every later one.
- `--plan` never loads them. `--dry-run` previews them and records nothing.
- A new host runs them too, so make each safe when there is nothing to do.
- Do not edit a file that hosts have already recorded; add a new one.
- The installer's own cleanups (`global-migrations` in `src/dot/migrate.clj`) follow
  the same rules, recorded as `<host>|dot/<name>`.

### JSON settings

`(merge-json-step desc "settings.json" dest)` patches the destination first
with the recipe file or its shared replacement, then with the winning
host-specific file. Objects merge recursively, arrays and scalars replace the
old value, and `null` removes a key.

### Shell snippets

At the end of a module's install steps, the engine links any `shell/env.zsh`
and `shell/rc.zsh` found through resource lookup. It puts them in `conf.d/env/`
and `conf.d/rc/` under `$ZDOTDIR` (default: the XDG config directory's `zsh/`),
using the module ID with `/` replaced by `-`, such as `core-unix.zsh`.

| Reader | Which files it sources | Shell |
|---|---|---|
| Installer command environment ([`exec.clj`](exec.clj)) | Sorted `**/shell/env.zsh` matches under the module root, even for unselected modules. This is a filesystem scan, not resource lookup. | Bash |
| Zsh startup ([`.zshenv`](../../core/zsh/.zshenv) and [`.zshrc`](../../core/zsh/.zshrc)) | `conf.d/env/*.zsh` at environment startup, `conf.d/rc/*.zsh` in interactive shells | Zsh |

Write checkout `env.zsh` snippets to work in both shells. Install steps can see
a different environment than a Zsh session. The installer skips sourcing
snippets during `--dry-run`; `rc.zsh` is Zsh only.

### What the engine sees

`load-module` ignores the file's return value. It builds this map from the
module forms:

```clojure
{:depends  [{:to "core/zsh" :kind :order-only}] ; :needs -> :hard, :after -> :order-only
 :os       []                              ; empty = unrestricted
 :requires (fn [ctx] steps)                ; :packages, then the requires form
 :install  (fn [ctx] steps)                ; the install form, then the shell/ links
 :checks   (fn [ctx] checks)}              ; the dot.module/checks form
```

Each step is a map with `:desc` and exactly one of `:cmd` or `:fn`. Optional
keys are `:skip-if` (`:unless`), `:run-if` (`:when`), `:ask`, `:interactive`, and `:backup`.
`(ctx)` returns the run context. It includes `:module`, `:module-dir`, `:repo`,
`:host`, `:os` (`"linux"` or `"darwin"`), `:distro`, `:arch`, `:dirs`, and `:dry-run`.

To run the Clojure suites mapped to files changed since upstream, including
uncommitted and untracked files, use `bb test:changed`. `bb test` runs the
Clojure suites and also accepts suite names.

## Licence

[AGPL-3.0](../../LICENSE).
