# Module overrides

Keep machine settings and shared replacements outside the module recipes. Only files that a recipe reads through the override helpers follow these rules.

## Layout

| Directory | What it holds |
| --- | --- |
| [`ai/agents/`](ai/agents/) | Agent role configuration |
| [`ai/local/`](ai/local/) | Model lists and host presets |
| [`arch/desktop/`](arch/desktop/) | Desktop settings and host profiles |
| [`extra/syncthing/`](extra/syncthing/) | Syncthing device configuration |

## Usage

For a recipe that uses `resource`, put a file at the first applicable path. Paths are relative to the checkout; substitute the host name, module ID and file path.

1. `hosts/<host>/<module>/<file>`
2. `overrides/<module>/hosts/<host>/<file>`
3. `<module>/hosts/<host>/<file>`
4. `overrides/<module>/<file>`
5. `<module>/<file>`

The first existing file wins. Some recipes merge directory layers instead. Consult the [engine guide](../src/dot/README.md) and the module's README before adding a file. Keep credentials out of tracked overrides.

## Licence

[AGPL-3.0](../LICENSE).
