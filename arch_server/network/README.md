# Network Submodule

Optional networking, dynamic DNS, and service-sharing helpers for Linux servers.

## Contents

- `cloudflare-ddns.py` / `.service` / `.timer` — Keep a Cloudflare DNS `A` record updated with the host's public IPv4 (reads credentials from `~/.config/cloudflare-ddns/env`)
- `wan-check` — Probe whether a public port  is reachable from the internet
- `share` — Serve a temporary file or directory over Tailscale/HTTP

## Usage

Links scripts into `~/.local/bin/` and `cloudflare-ddns.{service,timer}` into `~/.config/systemd/user/` when selected during `./dot.sh install arch_server`.
