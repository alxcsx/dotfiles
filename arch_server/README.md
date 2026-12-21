# Arch Server

Base setup and optional server submodules for Linux hosts (`./dot install arch_server`).

## Base setup

- Enables `tailscaled` (with `--ssh` and operator access) and `sshd`
- Installs `10-server-lid.conf` to ignore laptop lid-close suspend on headless servers
- Adds `consoleblank=60` to `/etc/kernel/cmdline` when present

## Submodules

During interactive installation, the installer prompts `[y/N]` for each optional submodule below:

- [network/](network/README.md) — Cloudflare dynamic DNS, public port probe, and temporary file sharing
- [backup/](backup/README.md) — Restic off-site backups, read-only btrfs `@home` snapshots, and weekly hygiene scan
- [static-sites/](static-sites/README.md) — Caddy + File Browser Next Podman Quadlets for Tailnet-only uploads and public static hosting
