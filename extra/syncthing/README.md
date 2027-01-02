# Syncthing

Peer-to-peer file sync over the LAN or a network that resolves peer host names, such as Tailscale with MagicDNS. The module enables local discovery and disables global discovery, relays and NAT traversal.

## Layout

- [`folders.edn`](folders.edn) lists shared folders. Paths are relative to the home directory.
- [`devices.edn`](devices.edn) is an empty device list. In a configured topology, clients connect only to the hub, and the hub connects to every client.
- [`module.clj`](module.clj) starts the service on Linux or macOS and configures it through the local API.

## Usage

1. Run `./dotsh install extra/syncthing` on each machine. It prints the machine's device ID if it doesn't match the configured ID.
2. Set `:hub` to the hub's host name and list the host names and IDs under `:devices` in `overrides/extra/syncthing/devices.edn`. Use the [override guide](../../overrides/README.md) for file placement. To change the shared folders, copy `folders.edn` into the same override directory and edit it there.
3. Make the override files available on every machine and install again.

Reinstalling overwrites the managed folder and peer entries in the [local web UI](http://127.0.0.1:8384) and leaves other entries alone. Removing an entry from an override does not remove it from Syncthing. The hub keeps replaced and deleted versions received from peers for up to a year on its own disk, so keep separate backups. If you use a firewall, allow port 22000 (TCP/UDP) for sync and 21027/UDP for LAN discovery.

## Licence

[AGPL-3.0](../../LICENSE).
