# Game development

.NET and Godot tooling for Linux and macOS. Includes C# and F# language servers and `gdtoolkit` for GDScript.

## Layout

- [module.clj](module.clj): .NET SDK, `csharp-ls`, OmniSharp, `fsautocomplete` and `gdtoolkit`.
- [shell/env.zsh](shell/env.zsh): .NET data and tool paths; opts out of CLI telemetry.

## Usage

From the repository root, run `./dotsh install dev/gamedev` on x86-64 or ARM64. This also installs [dev/base](../base/README.md). The installer downloads the OmniSharp build for your OS and architecture and links both `omnisharp` and `OmniSharp` into the local bin directory.

## Licence

[AGPL-3.0](../../LICENSE).
