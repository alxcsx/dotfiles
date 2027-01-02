# The dotsh interface

`dotsh` starts `dot.tui` on a terminal with no arguments, and `dot.main` otherwise. A frontend
calls the same functions as the CLI and never parses its output. The module-author view is in
[Writing a dot module](../README.md).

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
| `dot.tui.theme` | The palette and the screen's colour codes (the lent terminal in `dot.tui.aside` writes its own) |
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
- `:sudo!` is asked before each command that needs root. It returns `:cached`, or `:terminal` to
  let the root prompt appear on the terminal.
- `:stopped?` is an atom; once true no further step or command starts.

Output is collected by wrapping `babashka.process/process`, so use it (or `sh`) to start programs.
On the lent terminal, an interactive program that does not need root runs under `script`, which
records it while it keeps a terminal of its own.
