# Extras

Optional tools and services installed through `dotsh`.

## Layout

| Module | What it installs |
| --- | --- |
| [Backup](backup/README.md) | Restic backups, btrfs snapshots and a Linux maintenance scan |
| [Herdr](herdr/README.md) | Terminal UI, desktop app, mods and agent integrations |
| [Kitty](kitty/README.md) | Terminal emulator and configuration |
| [mntssh](mntssh/README.md) | Command for mounting remote directories with SSHFS |
| [Syncthing](syncthing/README.md) | File sync with a hub-and-client topology |

## Usage

From the checkout, run `./dotsh install extra/<module>` or add `extra/<module>` to your host's [module list](../hosts/README.md). See the module's README for any manual setup.

## Licence

[AGPL-3.0](../LICENSE). Upstream portions of the [Herdr mods](herdr/herdr-app/mods/NOTICE) remain Apache-2.0.
