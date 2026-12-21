# Network Submodule

Optional networking, dynamic DNS, and service-sharing helpers for Linux servers.

## Contents

- `cloudflare-ddns` / `.service` / `.timer` — Keep a Cloudflare DNS `A` record updated with the host's public IPv4 (reads credentials from `~/.config/cloudflare-ddns/env`)
- `wan-check` — Probe whether a public port is reachable from the internet
- `share` — Symlink files into `~/share` and print links using `SHARE_BASE_URL`

## Usage

Links scripts into `~/.local/bin/` and `cloudflare-ddns.{service,timer}` into `~/.config/systemd/user/` when selected during `./dot install arch_server`.

Set `CF_API_TOKEN`, `CF_ZONE`, `CF_RECORD`, and optionally `CF_TTL` (default: 300)
in `~/.config/cloudflare-ddns/env` (`chmod 600`). The record must be DNS-only.
Run `cloudflare-ddns --dry-run` before enabling the timer; it reads the current
record without changing it. `cloudflare-ddns --selftest` needs no config or network.
