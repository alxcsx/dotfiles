# Emacs

Emacs configuration with language support, editing tools and desktop integration for Linux and macOS.

## Layout

- [module.clj](module.clj): editor, fonts, tools and configuration links.
- [config/](config/): Emacs startup files, Lisp modules and themes.
- [bin/](bin/) and [applications/](applications/): helper scripts and the Linux Dired launcher.

## Usage

From the repository root, run `./dotsh install dev/emacs`. The installer moves an existing `~/.emacs.d` directory to `~/.emacs.d.bak-<timestamp>` if it is not a symlink, then links files into `$XDG_CONFIG_HOME/emacs` with backups enabled. Put replacement files under `overrides/dev/emacs/config/` in your configuration root, keeping the same paths relative to `config/`.

## Licence

[AGPL-3.0](../../LICENSE), except for the third-party [Gruber Darker theme](config/themes/gruber-darker-theme.el), which is MIT licensed. Its licence notice is in the source file.
