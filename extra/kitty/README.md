# Kitty

Installs the Kitty terminal on Linux and macOS and links its configuration.

## Layout

- [`kitty.conf`](kitty.conf) sets fonts, window options and key bindings.
- [`theme.conf`](theme.conf) sets the colours. `kitty.conf` also loads `themes/noctalia.conf` if present.
- `kitty.app.png` and `kitty.app.icns` are app icon files.

## Usage

Run `./dotsh install extra/kitty` from the checkout. The [module](module.clj) links the configuration, theme and icon files into `~/.config/kitty` by default. Install JetBrains Mono separately if it is not already available.

## Licence

The module and configuration files are [AGPL-3.0](../../LICENSE).
