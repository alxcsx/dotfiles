# Writing a dot module

Put `module.clj` in the module directory. Any folder with one is a module, at any
depth, and its name is its path from the repo root (`core/unix`); the folders above
it only group modules. Hosts files, `:needs` and `:after` use that full name, and the
`defmodule` symbol writes it with dots (`core.unix`). Start with `dot.module/defmodule`
instead of `ns`. Add one `install` form. This is all of `extra/kitty/module.clj`:

```clojure
(dot.module/defmodule extra.kitty
  {:after [core/zsh]
   :packages ["cask:kitty" "linux:kitty"]})

(install
  (link "kitty.conf" "theme.conf" "kitty.app.png" "kitty.app.icns" :into (config "kitty")))
```

Modules must live inside this repository: a module name is a path under the repo root, and
`dot.catalog/discover` is the one place that finds them. To use modules from another repository,
include it as a submodule or folder in this checkout; there are no external module paths. A
module's own `src/` is on the classpath when it loads, so `:require` can name it.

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

## Header

All keys are optional, and unknown ones are rejected.

- `:needs [dev/base]` runs that module first on every install.
- `:after [core/zsh]` puts `core/zsh` first if it is already selected. Both `:needs` and
  `:after` order selected modules, even under `--no-deps`.
- `:os #{:linux :macos}` limits the module to the named operating systems or
  distributions. Leave it out to allow all of them.
- `:packages` are installed before the `requires` steps. See [Package prefixes](#package-prefixes).
- `:require` adds namespace requires as in `ns`. You can use the verbs below without importing them.

## Verbs

The verbs are referred by `defmodule`; the list is `verbs` in `src/dot/module.clj`.

| Verb | What it does |
|---|---|
| `requires`, `install` | Forms that add steps before (after `:packages`) and after the header |
| `step` | `(step desc options... body...)`: one step with `:when`, `:unless`, `:ask`, `:interactive`, `:backup` |
| `sh` | Run a command from the repo root with literal arguments; returns the exit status. An optional leading map takes `:env` plus process options |
| `sh-interactive` | `sh` with the terminal attached, for commands that prompt |
| `ok?` | True when the command exists and succeeds |
| `out` | Trimmed stdout of a command, or nil when it fails |
| `which` | True when a program is on `PATH` |
| `os?` | True when running on the named OS or distro (`:linux`, `:macos`, `:arch`, ...) |
| `on` | Keep steps for one OS or distro: `(on :macos step...)` |
| `ctx` | The run context map (`:module`, `:module-dir`, `:repo`, `:host`, `:os`, `:distro`, `:arch`, `:dirs`, `:dry-run`) |
| `here` | A path inside the module folder; see [Your own files](#your-own-files) |
| `host-file` | This host's copy of a file, or nil |
| `home`, `config`, `bin`, `data`, `cache`, `state-home`, `units` | XDG path helpers; `units` is `~/.config/systemd/user` |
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

## Your own files

A module ships neutral defaults. What is yours goes in the config root (this checkout), outside
the module folder, under the module's full name. The first copy that exists wins:

1. `hosts/<host>/<module>/<rel>`
2. `overrides/<module>/<rel>`
3. `<module>/<rel>`

`(dot.module/resource rel)` returns that copy, and `link`, `link-tree`, `shell-links` and
`merge-json-step` use the same rule, so read with `resource` what a user may replace. `link-tree`
and `(dot.module/layers rel)` combine folders file by file. `(here rel)` is always the module's
own. A host's file can also sit in `overrides/<module>/hosts/<host>/<rel>`, which comes after
`hosts/<host>/<module>/<rel>`. This host's files count towards a module's `changed` status.

## Package prefixes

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

## Steps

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
- `sh` takes literal arguments, with no shell parsing, and runs from the repo root.
- `(on :macos step...)` keeps steps for one OS or distro. Steps may be nil or nested in vectors.
- `--no-halt` continues past failed steps and modules. If a module fails, the
  command exits nonzero and does not record it as newly installed. Dry-run never
  writes state.

## Questions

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
  writes the tracked file.
- Secrets are not questions: read them from the console in the body and never save them.
- The Git identity (`git-name`, `git-email`) is a question whose answer is never saved or read
  from a file, since tracked answers are public. See `never-saved` in `src/dot/answers.clj`.

`(dot.answers/questions env plan)` returns the applying questions of a resolved plan as
`{:module :id :type :text :default :saved :source}` maps, without running any step. `:saved`
is the stored answer and `:source` is `:local` or `:host`; both are nil when there is none.

## Doctor and drift

`./dotsh doctor` and `./dotsh drift` build steps and read their data. They never run a
step's `:cmd` or `:fn`, write nothing and never use sudo, so keep step building
read-only.

- `doctor` covers this host's modules and their hard dependencies. It reports
  dangling links into the repo, units that are not enabled or active, and pending
  manual steps. The units are the ones `systemd/systemd-enable` is called for while
  steps are built. A call inside a step body, such as an optional feature, is not seen.
- `drift` covers every module that supports this OS. Declared packages are the
  `:pkgs` of the steps `packages` builds. A package installed any other way goes in
  `undeclared-installs` in `src/dot/drift.clj`.

Declare a manual step next to the module that needs it:

```clojure
(dot.module/checks
 {:desc "Write the repository passphrase to ~/.config/restic/password"
  :ok (fs/regular-file? (config "restic" "password"))})
```

`:desc` says what to do and `:ok` is true once it is done. Only `doctor` evaluates
the checks, with the same verbs and context as steps. Keep them read-only and offline.

## Frontends and the TUI

`dotsh` starts `dot.tui` on a terminal with no arguments, and `dot.main` otherwise. The install
runs in the same process; a frontend connects through a `:frontend` context key, which only
`dot.tui` sets. A module needs nothing more than `:interactive true`, `sh-interactive` and `sh`:
interactive steps, `sh-interactive` and unanswered questions get the real terminal, and output is
collected by wrapping `babashka.process/process`. Use `sh` or `babashka.process/process` to start
programs.

See [The dotsh interface](tui/README.md) for the interface architecture and namespaces.

## Migrations

A migration is a one-off change to a host, such as removing what a dropped feature
left behind. Put it in `<module>/migrations/<yyyy-mm-dd>-<name>.clj`:

```clojure
(dot.module/defmigration dev.emacs.migrations.drop-notes-sync
  {:require [[dot.link :as link]]})

(migration
  (link/remove-stale-links (str (bin "notes-sync"))))
```

The installer runs the ones this host has not recorded, oldest name first, before
the module's `:packages` and steps. The body takes the same steps as `install`.

- A migration is recorded in `migrations.txt` in the state directory as
  `<host>|<module>/<file>`, and only when all its steps succeed. A failed one runs
  again next time, and with it every later one.
- `--plan` never loads them. `--dry-run` previews them and records nothing.
- A new host runs them too, so make each safe when there is nothing to do.
- Do not edit a file that hosts have already recorded; add a new one.
- The installer's own cleanups (`global-migrations` in `src/dot/migrate.clj`) follow
  the same rules, recorded as `<host>|dot/<name>`.

## JSON settings

`(merge-json-step desc "claude/settings.json" dest)` deep-merges the module's JSON
file (or its `overrides/<module>/` replacement), and then the host's copy, into `dest`. A `null`
value removes the key.

## Shell snippets

The installer links `shell/env.zsh` and `shell/rc.zsh` automatically when present
in the module directory, linked as the module name with `-` for `/`
(`ai-agents.zsh`). `env.zsh` has two readers:

| Reader | Which `env.zsh` files | Shell |
|---|---|---|
| `./dotsh install` commands (`src/dot/exec.clj`) | every `shell/env.zsh` in the checkout, installed or not | Bash |
| your Zsh sessions (`core/zsh/.zshenv`) | files linked in `conf.d/env/` when their module was installed | Zsh |

An install step can see a variable that your shell does not. Write `env.zsh`
so it works in both shells. `--dry-run` sources none of these files. `rc.zsh`
is Zsh only.

## What the engine sees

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
