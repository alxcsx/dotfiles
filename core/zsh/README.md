# Zsh

Zsh configuration with XDG paths, completion, plugins and a Starship prompt.

## Layout

- [module.clj](module.clj): shell, tool and plugin installation.
- [.zshenv](.zshenv), [.zprofile](.zprofile), and [.zshrc](.zshrc): shell startup files.
- [modules/](modules/): aliases, bindings, plugin loading and prompt settings.

## Usage

From the repository root, run `./dotsh install core/zsh`. The installer uses `sudo` if it needs to set `ZDOTDIR` in the system `zshenv` or change your login shell. Start a new login session after installation. Put local interactive settings in `$ZDOTDIR/.zshrc.local` (normally under `~/.config/zsh`).

## Licence

[AGPL-3.0](../../LICENSE).
