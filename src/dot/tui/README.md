# dotsh terminal interface

Use the interface to browse module READMEs, choose what to install, preview
changes and inspect reports. For CLI commands and recipes, see the
[engine guide](../README.md).

## Layout

| Namespace | Concern |
|---|---|
| `dot.tui` | Entry point: adds charm.clj, loops between the screen and the lent terminal |
| `dot.tui.state` | Pure data, keys and clicks; work to do is returned as `:effect` |
| `dot.tui.popup` | Pure: the text question and password popups |
| `dot.tui.view` | Pure: header, tabs, hints, and what is at a clicked cell |
| `dot.tui.view.*` | Pure: tab and overlay layouts (`modules`, `details`, `run`, `report`, `about`, `popup`) |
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

## Usage

Run `./dotsh` with no arguments and with stdin and stdout attached to a terminal.
The interface loads [charm.clj](https://github.com/TimoKramer/charm.clj) on
startup and may fetch it if it is not cached. CLI commands do not load it.

| Tab | What it shows |
|---|---|
| Modules | The module tree and install options. Tick **Dry run** to preview. **Install** runs the ticked modules; the **Doctor** button checks them. |
| Doctor | The report for the host, unless opened with the **Doctor** button for a selection. |
| Drift | Explicitly installed packages not accounted for by this platform's recipes. |
| Log | Searchable output from the current or last install. |
| About | Project information, author, licence and the engine checkout's short Git commit and date (`unknown` if unavailable). |

Modules are grouped by the first segment of their path. From 76 columns up,
the focused module's README appears beside the tree; narrower terminals use
one column and omit the README. The screen uses a 256-colour Gruber Darker
palette, or 24-bit colour when `COLORTERM` is `truecolor` or `24bit`. Set
`NO_COLOR=1` for a plain screen with a heavy border around the active panel.

| Where | Controls |
|---|---|
| Any tab | `Tab` and `Shift-Tab` cycle tabs; `1`–`5` jump to a tab. `↑`/`↓` or `k`/`j` move or scroll on Modules and report tabs. `q` or `Esc` quits when idle. |
| Modules | `Space` ticks a module or group. `f` or `Enter` folds or unfolds a group; `Enter` also activates the focused row. `←`/`→` or `h`/`l` move between the module list and the panel with the selected module's options and buttons; `↑`/`↓` stay in the panel; in the right one they scroll the README first and reach the rows below it at its end. `PgUp`/`PgDn` scroll the README. |
| Doctor and Drift | `r` reruns the report. `g`/`Home` and `G`/`End` jump to the top and bottom. |
| Log | `/` starts a search, `Enter` submits it, `n`/`N` jump to the next or previous match, and `Esc` clears it. `g`/`Home` and `G`/`End` jump to the top and bottom. |

Click tabs, checkboxes and buttons, or click a group name to fold or unfold it.
The wheel also scrolls the README. In many terminals, hold `Shift` while
dragging to select text instead of sending mouse events to dotsh.

### Running an install

The initial ticks come from the host's local selection or tracked module list.
A real install saves the ticks as the local selection, or clears that selection
if the ticks match the tracked list. Boolean options become `--yes` and `--no`
flags. Unsaved text answers are prompted before install; saved text answers can
be edited from their option rows. Normal [answer persistence](../README.md#questions)
applies. A dry run saves no selection or answers and opens no prompts.

The Modules tab shows the current step, a progress bar and recent output.
`Ctrl-C` stops an install and quits; `q` and `Esc` do not stop a running install.
Close the result with `Enter`, `Esc` or `Space`.

`Esc` cancels a pre-install question popup. An install that needs uncached
sudo credentials may open a password popup; cancelling it stops the run.
Logins and other interactive commands get the plain terminal. The screen
returns automatically on success and waits for `Enter` after a failure.

### Engine integration

The worker calls the same functions as the CLI in the same process. Its
`:frontend` context tracks the current module with `:on-module` and step
with `:on-step`. Only counted module steps advance the progress bar.
`:terminal!` lends the real terminal to interactive work, `:sudo!` handles
elevation, and `:stopped?` prevents new steps and commands after cancellation.

Use `(step ... :interactive true ...)` or `sh-interactive` for interactive
steps, and declare install questions with `:ask`. A question whose step's `:unless` already
holds is listed greyed out as done. Output capture wraps
`babashka.process/process`, which `sh` uses. When `script` is available,
non-sudo interactive child commands can be recorded while using a terminal.

## Licence

[AGPL-3.0](../../../LICENSE).
