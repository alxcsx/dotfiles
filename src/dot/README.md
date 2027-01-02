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

All keys are optional.

- `:needs [dev/base]` runs that module first on every install.
- `:after [core/zsh]` puts `core/zsh` first if it is already selected. Both `:needs` and
  `:after` order selected modules, even under `--no-deps`.
- `:os #{:linux :macos}` limits the module to the named operating systems or
  distributions. Leave it out to allow all of them.
- `:packages` are installed before the `requires` steps. See `src/dot/pkg.clj`
  for package prefixes.
- `:require` adds namespace requires as in `ns`. You can use `step`, `sh`, `link`,
  `config`, `here`, and `on` without importing them. See `verbs` in `src/dot/module.clj`.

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

## The dotsh interface

`dotsh` starts `dot.tui` on a terminal with no arguments, and `dot.main` otherwise. A frontend
calls the same functions as the CLI and never parses its output.

| Namespace | Concern |
|---|---|
| `dot.tui` | Entry point: adds charm.clj, loops between the screen and the lent terminal |
| `dot.tui.state` | Pure data, keys and clicks; work to do is returned as `:effect` |
| `dot.tui.popup` | Pure: the text question and password popups |
| `dot.tui.view` | Pure: header, tabs, hints, and what is at a clicked cell |
| `dot.tui.view.*` | Pure: one namespace per tab or overlay (`modules`, `details`, `run`, `report`, `popup`) |
| `dot.tui.tree` | Pure: the modules grouped by their first path segment |
| `dot.tui.markdown` | Pure: a README as themed lines at the panel's width |
| `dot.tui.ansi` | Pure: keeps only the colour codes of printed text, as segment styles |
| `dot.tui.boxes` | Pure: lines, widths, boxes and pills |
| `dot.tui.theme` | The palette and every escape code |
| `dot.tui.effects` | Model, options, doctor, drift, install, step count and READMEs |
| `dot.tui.install` | The install's worker thread: events, progress, cancel |
| `dot.tui.capture` | Keeps all output for the Log tab |
| `dot.tui.sudo` | The password check for elevation |
| `dot.tui.aside` | The plain terminal lent to the install: scroll region, restore |
| `dot.tui.program` | The only user of charm.clj |

The screen uses the Gruber Darker colours of the Emacs theme, in the 256-colour palette, or 24-bit
when `COLORTERM` says so, and plain text under `NO_COLOR`, where the active panel has a heavy border.
Modules are shown beside their details from 76 columns up, and in one column, without the README,
below that. A README is rendered by `dot.tui.markdown` once for each module and width.

The install runs in the same process. A context key `:frontend` connects it to the screen, and is
absent under `./dotsh`:

- `:on-step` receives every step. Only a module's own steps move the progress bar.
- `:terminal!` takes a function and runs it with the real terminal: `:interactive` steps,
  `sh-interactive` and unanswered questions. A module needs nothing more than those.
- `:sudo!` is asked before each command that elevates. It returns `:cached`, or `:terminal` to
  let the elevation command prompt on the terminal.
- `:stopped?` is an atom; once true no further step or command starts.

Output is collected by wrapping `babashka.process/process`, so use it (or `sh`) to start programs.
On the lent terminal, an interactive program that does not elevate runs under `script`, which
records it while it keeps a terminal of its own.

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
file, and then the host's copy under `<module>/hosts/<host>/`, into `dest`. A `null`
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
