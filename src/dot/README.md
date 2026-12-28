# Writing a dot module

Put `module.clj` in the module directory. It starts with `dot.module/defmodule`
(in place of `ns`) and declares one `install` form. This is all of
`kitty/module.clj`:

```clojure
(dot.module/defmodule kitty
  {:after [zsh]
   :packages ["cask:kitty" "linux:kitty"]})

(install
  (link "kitty.conf" "theme.conf" "kitty.app.png" "kitty.app.icns" :into (config "kitty")))
```

A custom action is a `step`; `requires` holds steps that must run before `install`:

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

- `:needs [dev]` adds the module if it is not installed and runs it first.
- `:after [zsh]` only orders modules that are already selected. Both kinds of
  edge order the selected modules, even under `--no-deps`.
- `:os #{:linux :macos}` allows any of the named OSes or distros; omit it for all.
- `:packages` are installed before the `requires` steps; `src/dot/pkg.clj` has the prefixes.
- `:require` takes extra `ns` requires. The verbs (`step`, `sh`, `link`, `config`,
  `here`, `on`...) are already referred: see `verbs` in `src/dot/module.clj`.

## Steps

- Loading the file must be side-effect-free. `--plan` loads it and stops there.
  `--dry-run` also evaluates the `requires` and `install` bodies and the
  conditions, so anything that changes the machine belongs inside a `step`.
- `(step desc options... body...)` fails when the body throws, or returns `false`
  or a nonzero integer. Keep it idempotent or guard it.
- `:unless` and `:when` are read-only, offline conditions; `:unless` is checked first.
- `:interactive true` gives commands terminal I/O.
- `:backup "path"` copies that file to `backups/` in the state directory first.
  `:backup true` works only when the body is a single `sh`, and takes its last
  argument (the one at index 2 for `git`).
- `sh` takes literal arguments, with no shell parsing, and runs from the repo root.
- `(on :macos step...)` keeps steps for one OS or distro. Steps may be nil or nested in vectors.
- `--no-halt` continues past failed steps and modules, but still exits nonzero
  and doesn't mark the failed module installed. Dry-run never writes state.

## Shell snippets

`shell/env.zsh` and `shell/rc.zsh` in the module directory are linked
automatically. `env.zsh` has two readers, which select different files:

| Reader | Which `env.zsh` files | Shell |
|---|---|---|
| `./dot install` commands (`src/dot/exec.clj`) | every top-level module in the checkout, installed or not | Bash |
| your Zsh sessions (`zsh/.zshenv`) | only installed modules, linked in `conf.d/env/` | Zsh |

So an install step can see a variable that your shell does not, and `env.zsh`
must work in both shells. `--dry-run` sources none of them. `rc.zsh` is Zsh only.

## What the engine sees

`load-module` ignores the file's return value and builds this map from the forms
above. You never write it by hand:

```clojure
{:depends  [{:to "zsh" :kind :order-only}] ; :needs -> :hard, :after -> :order-only
 :os       []                              ; empty = unrestricted
 :requires (fn [ctx] steps)                ; :packages, then the requires form
 :install  (fn [ctx] steps)}               ; the install form, then the shell/ links
```

Each step is a map with `:desc`, exactly one of `:cmd` or `:fn`, and optional
`:skip-if` (`:unless`), `:run-if` (`:when`), `:interactive` and `:backup`.
`(ctx)` returns the run context: `:module`, `:module-dir`, `:repo`, `:host`,
`:os` (`"linux"` or `"darwin"`), `:distro`, `:arch`, `:dirs`, `:dry-run` and more.
