# syncthing

File sync over the LAN, with Tailscale as an optional path. No cloud, discovery servers or relays.

- `folders.edn`: what syncs. Add an entry to sync something else.
- `devices.edn`: who syncs. Clients connect to the hub (`derby`), which keeps old and deleted files for a year.

The hub and hosts in `devices.edn` and the `notes` path (`Notes`) in `folders.edn` are this
repository's setup. Change `hub` and every host name in `devices.edn`, and the folder paths in
`folders.edn`, for your own machines. Only the folders and devices listed in these files are
configured; other folders or devices added in the web UI are left alone.

## Pairing

1. `./dotsh install extra/syncthing` on each machine prints its id.
2. Paste the ids into `devices.edn`, commit, pull, and install again on every machine.

The install overwrites these folders and devices, so change them here, not in the web UI
(<http://127.0.0.1:8384>).

Versioning is not a backup: it lives on the hub's disk. If a firewall is on, allow 22000 (TCP/UDP)
and 21027/UDP.
