# Backend languages

Erlang, Elixir, Java and Rust toolchains, plus the Elixir language server, installed through `mise`.

## Layout

- [module.clj](module.clj): toolchain versions and Elixir symlink setup.
- [shell/env.zsh](shell/env.zsh): paths for Cargo, Rustup, Hex and Mix, and Erlang shell history.

## Usage

From the repository root, run `./dotsh install dev/backend` on Linux or macOS. This also installs [dev/base](../base/README.md). On Linux, the installer uses `sudo` as needed to set up `/home/runner/work/elixir/elixir` as a symlink to `~/.local/share/mise/current-elixir` for `elixir-ls`.

## Licence

[AGPL-3.0](../../LICENSE).
