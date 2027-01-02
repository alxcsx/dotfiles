# Network

Optional networking helpers for a server: keep a Cloudflare DNS record pointing at the host's public
IPv4 address, and check whether a port is reachable from the internet (`wan-check`).
`./dotsh install arch/server` asks before linking them.

## Setup

Put `CF_ZONE`, `CF_RECORD` and optionally `CF_TTL` in `~/.config/cloudflare-ddns/env` (`chmod 600`).
`CF_API_TOKEN` goes in `~/.config/server/cloudflare.env`, shared with [Caddy](../services/caddy/README.md).
The record must be DNS-only.

Run `cloudflare-ddns --dry-run` before enabling the timer; it reads the current record without
changing it. `cloudflare-ddns --selftest` needs no config or network.

`./dotsh install arch/server` links `cloudflare-ddns` into `~/.local/bin` and
`cloudflare-ddns.service`/`cloudflare-ddns.timer` into `~/.config/systemd/user/`, but does not
enable the timer. Enable it after writing the config files:

```sh
systemctl --user enable --now cloudflare-ddns.timer
```

User timers keep running without a login only with linger: `loginctl enable-linger`.
