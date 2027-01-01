# Arch Server

Base setup and optional server submodules for Linux hosts (`./dot install arch/server`).

## Base setup

- Enables `tailscaled` (with `--ssh` and operator access) and `sshd`
- Installs `10-server-lid.conf` to ignore laptop lid-close suspend on headless servers
- Adds `consoleblank=60` to `/etc/kernel/cmdline` when present

## Submodules

During interactive installation, the installer prompts `[y/N]` for each optional submodule below:

- [network/](network/README.md) — Cloudflare dynamic DNS and public port probe
- [backup/](backup/README.md) — Restic off-site backups, read-only btrfs `@home` snapshots, and weekly hygiene scan
- [healthguard/](healthguard/README.md) — Restarts labelled containers whose healthcheck is red

Separate `agent` account for all agents, as root: `bin/server-users plan|apply|check|undo <owner>`.

Linked by hand, not by the installer: `bin/svc`, [services/](services/) (Caddy, cloudflared) and the app templates
in [services/samples/](services/samples/) (File Browser, Glance, Jellyfin)
(see [SERVICES.md](SERVICES.md)).
