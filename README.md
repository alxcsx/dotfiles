![dotsh banner](assets/banner.png)

# Dotfiles

`dotsh` installs and checks dotfiles, packages and services on Linux and macOS. Use the command line to preview or apply a machine's module list, or open the terminal interface to browse modules, change install options and see what needs attention.

<sub>Tested on Arch Linux and macOS.</sub>

## Quick start

```sh
git clone https://github.com/alxcsx/dotfiles ~/dotfiles
cd ~/dotfiles
./dotsh --help
./dotsh --dry-run install dev/base core/zsh
./dotsh
```

The launcher needs Babashka (`bb`). If `bb` is unavailable, the launcher can fetch it into `.cache/bb/` using `curl` and Bash. Set `DOT_NO_BOOTSTRAP=1` to disable the download. Run the last command in a terminal to open the interface.

On a new host, `./dotsh init` creates a module list with `dev/base` and `core/zsh`. Review it before running `./dotsh install`. A real install can request sudo, change system configuration and ask you to sign in to tools. On Arch, install `yay` yourself if your modules declare `aur:` packages.

## Terminal interface

![Modules and install options](assets/screenshots/modules.png)
![Install progress](assets/screenshots/install.png)
![Doctor report](assets/screenshots/doctor.png)
![Package drift report](assets/screenshots/drift.png)
![About dotsh](assets/screenshots/about.png)

See the [terminal interface guide](src/dot/tui/README.md) for controls and [assets](assets/README.md) for how the screenshots are made.

## Configuration and modules

Put the module list and tracked answers in [`hosts/<host>/`](hosts/README.md). Put shared module replacements in [`overrides/<module>/`](overrides/README.md) and per-host files in `hosts/<host>/<module>/` where the recipe supports overrides.

| Group | Module guides |
| --- | --- |
| [Core](core/README.md) | [Unix](core/unix/README.md), [Zsh](core/zsh/README.md) |
| [Development](dev/README.md) | [Base](dev/base/README.md), [Backend](dev/backend/README.md), [DevOps](dev/devops/README.md), [Emacs](dev/emacs/README.md), [Game development](dev/gamedev/README.md) |
| [AI](ai/README.md) | [Agents](ai/agents/README.md), [Local inference](ai/local/README.md) |
| [Arch Linux](arch/README.md) | [Desktop](arch/desktop/README.md), [Server](arch/server/README.md) |
| [macOS](macos/README.md) | [Desktop](macos/desktop/README.md), [Emacs client](macos/emacs-client/README.md) |
| [Extras](extra/README.md) | [Backup](extra/backup/README.md), [Herdr](extra/herdr/README.md), [Kitty](extra/kitty/README.md), [SSH mounts](extra/mntssh/README.md), [Syncthing](extra/syncthing/README.md) |

See the [engine guide](src/dot/README.md) for commands and module authoring, and the [extraction index](INDEX.md) for components that could move to their own repositories.

## Licence

[AGPL-3.0](LICENSE). The upstream Herdr portions retain [Apache-2.0](extra/herdr/herdr-app/mods/NOTICE), and the third-party [Gruber Darker theme](dev/emacs/config/themes/gruber-darker-theme.el) is MIT.
