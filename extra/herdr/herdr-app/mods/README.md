# Herdr desktop mods

Mods for the Herdr desktop app's layout, agent panels and file links.

## Layout

- [`agent-panels/`](agent-panels/) adds Extensions, Agent board and Agent models commands to the palette.
- [`open-in-emacs/`](open-in-emacs/) opens file links with `emacsclient`, passing the line and column when available.
- [`sharp-side/`](sharp-side/) provides the sidebar and tabs.
- [`sharp-pane/`](sharp-pane/) provides the pane header.

## Usage

Run `./dotsh install extra/herdr` from the checkout to link the mod directories into the [Herdr app configuration](../../README.md). Keep each mod together as a directory: Herdr rejects entry points and imports that are symlinks out of the mod directory. To use `open-in-emacs`, put `emacsclient` on the app's `PATH` and run an Emacs server. If the handler skips a file or `emacsclient` fails, Herdr falls back to its default opener.

## Licence

Original mods and changes made here are [AGPL-3.0](../../../../LICENSE). Upstream portions remain [Apache-2.0](LICENSE-APACHE); the unchanged `sharp-side/preview.svg` is Apache-2.0 only. See [NOTICE](NOTICE) for the source files.
