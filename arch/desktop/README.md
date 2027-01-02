# Arch desktop

Arch Linux desktop configuration for Hyprland, the Noctalia shell and related applications.

## Layout

- [`module.clj`](module.clj) installs packages and links configuration.
- [`hypr/`](hypr/) contains Fennel sources and the Wayland portal settings.
- [`noctalia/`](noctalia/), [`mpv/`](mpv/), [`satty/`](satty/) and [`fontconfig/`](fontconfig/) hold app settings and assets.

## Usage

Run `./dotsh install arch/desktop` from the repository root. The module needs `yay` for AUR packages and `luajit` or `luac` to check the Lua it compiles from Fennel. The installer offers to install and start OpenSSH if `sshd` is not enabled.

In the config root, put desktop-wide Hyprland overrides under `overrides/arch/desktop/hypr/`. For a single machine, put `hypr/host.fnl` under `overrides/arch/desktop/hosts/<host>/`. The installer also accepts `hosts/<host>/arch/desktop/`, which takes precedence if both host folders exist. Reinstall to compile changes; if the installer is run inside a Hyprland session with `hyprctl` available, it reloads the configuration.

To seed Noctalia settings for a host, put `noctalia-settings.toml` alongside that host's `hypr/` directory. The installer writes it to `$XDG_STATE_HOME/noctalia/settings.toml` (default `~/.local/state/noctalia/settings.toml`) only if the settings file does not already exist.

## Licence

[AGPL-3.0](../../LICENSE).
