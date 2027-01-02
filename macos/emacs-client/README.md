# Emacs Client

A macOS app that opens files in Emacs through `emacsclient`, and a LaunchAgent that starts the Emacs daemon at login.

## Layout

- [module.clj](module.clj): app compilation, signing and LaunchAgent installation.
- [main.applescript](main.applescript) and [Info.plist](Info.plist): launcher code and app metadata.
- [org.gnu.Emacs.plist](org.gnu.Emacs.plist): LaunchAgent template.

## Usage

From the repository root, run `./dotsh install macos/emacs-client`. [macos/desktop](../desktop/README.md) also includes this module. Both install steps are skipped unless `emacs` and `emacsclient` are on `PATH`. The app itself calls `/opt/homebrew/bin/emacsclient`; without that path, it falls back to opening Emacs directly.

Open **Emacs Client** from Applications or Spotlight, or drop a file on the app.

## Licence

[AGPL-3.0](../../LICENSE).
