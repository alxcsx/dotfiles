# Base development tools

Git, Podman, search tools and common language toolchains for Linux and macOS. Most language tools are installed through `mise`.

## Layout

- [module.clj](module.clj): packages, toolchains, Git setup and Podman setup.
- [shell/](shell/): environment paths, `mise` and `direnv` activation, and a `docker` alias for Podman in interactive Zsh.

## Usage

From the repository root, run `./dotsh install dev/base`. The installer asks for your Git name and email if unset. It moves `~/.gitconfig` to `~/.config/git/config` only if the destination does not already exist.

On Linux, the installer enables the user `podman.socket`. On macOS, it initializes the default Podman machine if missing; run `podman machine start` before using containers.

## Licence

[AGPL-3.0](../../LICENSE).
