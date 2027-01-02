# macOS

Desktop configuration and a launcher for connecting to an Emacs daemon on macOS.

## Layout

- [Desktop](desktop/README.md): window management, keyboard mappings, apps and system defaults.
- [Emacs Client](emacs-client/README.md): graphical launcher and LaunchAgent for Emacs.

## Usage

From the repository root, run `./dotsh install macos/desktop` for the desktop setup, which includes the Emacs client module. To install just the launcher and LaunchAgent, run `./dotsh install macos/emacs-client` with `emacs` and `emacsclient` already available on `PATH`.

## Licence

[AGPL-3.0](../LICENSE).
