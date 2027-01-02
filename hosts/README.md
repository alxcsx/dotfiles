# Host configuration

Each directory holds the module list and optional tracked answers for a machine. `dotsh` uses `DOT_HOST` if set, otherwise the name saved in its state directory, otherwise the macOS LocalHostName or `hostname -s`. It lowercases the name and strips everything from the first dot.

## Layout

| Host | Module list | Host-specific module files |
| --- | --- | --- |
| `janga` | [Arch desktop](janga/modules) | [Hyprland](../overrides/arch/desktop/hosts/janga/), [local AI](../overrides/ai/local/hosts/janga/) |
| `derby` | [Arch server](derby/modules) | [Local AI](../overrides/ai/local/hosts/derby/) |
| `varzea` | [macOS laptop](varzea/modules) | No tracked module overrides |

`hosts/<host>/answers.edn` holds tracked answers. For modules that read overrides, see the [override guide](../overrides/README.md) for where to put per-host files.

## Usage

From the repository root:

```sh
./dotsh status
./dotsh options
```

`./dotsh select <module>...` replaces the tracked list locally until `./dotsh select --reset`. `./dotsh options --save-host` merges locally saved answers into the tracked answers file.

## Licence

[AGPL-3.0](../LICENSE).
