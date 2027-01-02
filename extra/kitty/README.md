# Kitty

Installs the Kitty terminal on Linux and macOS and links its configuration.

## Layout

- [`kitty.conf`](kitty.conf) sets fonts, window options and key bindings.
- [`theme.conf`](theme.conf) sets the colours. `kitty.conf` also loads `themes/noctalia.conf` if present.
- The app icon is [diegobit/kitty-icon](https://github.com/diegobit/kitty-icon) by diegobit. It has no stated licence, so it is not part of this repo: install downloads it.

## Usage

Run `./dotsh install extra/kitty` from the checkout. The [module](module.clj) links the configuration and theme into `~/.config/kitty` by default and downloads the icon there. Install JetBrains Mono separately if it is not already available.

## Licence

The module and configuration files are [AGPL-3.0](../../LICENSE).
