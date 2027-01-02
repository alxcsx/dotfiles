# macOS desktop

AeroSpace tiling, JankyBorders, Karabiner key mappings, apps and desktop defaults for macOS.

## Layout

- [module.clj](module.clj): Homebrew packages, macOS defaults and configuration links.
- [aerospace/](aerospace/): window and workspace settings.
- [borders/](borders/): border settings and a toggle script.
- [karabiner/](karabiner/): key mappings compiled by Goku.

## Usage

From the repository root, run `./dotsh install macos/desktop`. The installer may use `sudo` to install Xcode Command Line Tools or mute the startup sound. It restarts Finder, the Dock and other desktop processes when it changes defaults. It backs up `~/.aerospace.toml` if present so AeroSpace can use the linked XDG configuration.

## Licence

[AGPL-3.0](../../LICENSE).
