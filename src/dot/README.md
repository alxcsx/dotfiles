# Writing a dot module

Place `module.clj` in the module directory. Its final value is the manifest map.
Loading it must be side-effect-free: `--plan` loads manifests but never calls
step factories, predicates, or actions.

```clojure
(ns my-module (:require [babashka.fs :as fs]))

{:depends [{:to "zsh" :kind :order-only}]
 :os ["linux" "macos"]
 :requires (fn [_ctx] [])
 :install (fn [{:keys [dirs]}]
            (let [dir (str (:config dirs) "/my-module")]
              [{:desc "Create module config directory"
                :skip-if (fn [_ctx] (fs/directory? dir))
                :cmd ["mkdir" "-p" dir]}]))}
```

- `:depends` lists `{:to "name" :kind :hard|:order-only :os "arch"}` edges;
  omit `:os` for unconditional edges. The strings `mod`, `~mod`, `arch:mod`,
  and `linux:~mod` are equivalent. Hard edges auto-add missing modules;
  order-only edges don't. Both order selected modules, even under `--no-deps`.
- `:os` is an any-of vector of allowed OS/distro names; `[]` means unrestricted.
  `dot.os/is-os` takes `ctx` and one or more names (`"macos"` aliases `"darwin"`).
  For OS-specific bodies use `(dot.step/on-os ctx desc {:linux linux-steps
  :darwin mac-steps})`; it accepts only those two OS families and throws with
  the module and step description if the current OS has no branch.
- `:requires` and `:install` take `ctx` and return ordered steps. `ctx` has
  `:module`, `:module-dir`, `:repo`, `:host`, `:os` (`"linux"`/`"darwin"`),
  `:distro`, `:arch` (`uname -m`), `:state-dir`, `:state-file`, `:dry-run`,
  `:verbose`, `:halt?`, and `:dirs`. The `:dirs` keys are `:home`, `:bin`,
  `:config`, `:cache`, `:data`, `:units`, `:state-home` (XDG root), and `:state`
  (dotfiles state directory). Paths are strings. Factories describe work, not run it.
- Each step has `:desc` and exactly one of `:cmd` (literal string argv, no shell
  parsing, cwd is `:repo`) or `:fn` (called with `ctx`; return `false` or a
  nonzero integer, or throw, to fail). `:skip-if` and `:run-if` are read-only,
  offline functions of `ctx`; skip is checked first. Dry-run checks predicates
  and shows the action without running it. Keep actions idempotent or guard
  them with a predicate. `:interactive true` gives commands terminal I/O;
  `:backup true` copies an existing command target to `:state-dir/backups`
  before execution (last argument, or argument at index 2 for `git`). For
  function actions, express backups as a separate step if needed.
- `--no-halt` continues past failed steps and modules, but still exits nonzero
  and doesn't mark the failed module installed. Dry-run never writes state.
