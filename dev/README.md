# Development

Development tools and editor configuration for Linux and macOS.

## Layout

- [Base](base/README.md): Git, Podman and common language tools.
- [Backend](backend/README.md): Erlang, Elixir, Java and Rust.
- [DevOps](devops/README.md): Kubernetes and task tools.
- [Emacs](emacs/README.md): editor configuration and helpers.
- [Game development](gamedev/README.md): .NET and GDScript tools.

## Usage

From the repository root, run `./dotsh install dev/base` for the common tools, or name the modules you need. The other modules include `dev/base` as a dependency.

## Licence

[AGPL-3.0](../LICENSE), except for the third-party [Gruber Darker theme](emacs/config/themes/gruber-darker-theme.el), which is MIT licensed.
