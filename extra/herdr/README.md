# Herdr

Installs the Herdr terminal UI and desktop app on Linux and macOS, with integrations for agents managed by [`ai/agents`](../../ai/agents/README.md).

## Layout

- [`module.clj`](module.clj) installs Herdr and registers the agent integrations.
- [`herdr-app/settings.json`](herdr-app/settings.json) holds the desktop app settings.
- [`herdr-app/mods/`](herdr-app/mods/README.md), [`herdr-app/themes/`](herdr-app/themes/) and [`herdr-app/layouts/`](herdr-app/layouts/) hold desktop app customisations.

## Usage

Run `./dotsh install extra/herdr` from the checkout. The module installs or updates the TUI and installs the desktop app if it is missing. It links the mods, theme and layout and merges the app settings into `~/.config/herdr-app` by default. Set `HERDR_APP_HOME` to use a different app configuration directory.

## Licence

[AGPL-3.0](../../LICENSE) covers the original work and changes made here. Upstream portions of modified Herdr files remain Apache-2.0, and the unchanged `sharp-side/preview.svg` is Apache-2.0 only. See [NOTICE](herdr-app/mods/NOTICE).
