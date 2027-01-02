# Server network helpers

These optional tools keep a Cloudflare DNS record pointed at the host's public IPv4 address and test whether a TCP port is reachable from the internet.

## Layout

- [`cloudflare-ddns.ts`](cloudflare-ddns.ts) updates a DNS-only A record. [`cloudflare-ddns.service`](cloudflare-ddns.service) and [`cloudflare-ddns.timer`](cloudflare-ddns.timer) run the updater as a user service about every five minutes.
- [`wan-check`](wan-check) asks external probes to connect to a TCP port.

## Usage

Accept the network option when running `./dotsh install arch/server`. The installer links both tools and the DDNS units but does not enable the timer.

Set `CF_ZONE` to the zone name, `CF_RECORD` to the fully qualified record name and optionally `CF_TTL` (default `300`) in `~/.config/cloudflare-ddns/env`. Keep it mode `0600`. Put a zone-scoped `CF_API_TOKEN` with DNS edit access in `~/.config/server/cloudflare.env` (also mode `0600`), shared with [Caddy](../services/caddy/README.md). If the A record already exists, set it to DNS-only.

```sh
cloudflare-ddns --dry-run
systemctl --user enable --now cloudflare-ddns.timer
```

The dry run reports the proposed change without writing to Cloudflare. Use `cloudflare-ddns --selftest` for a local check that needs no config or network. For the timer to run without a login, see [user services](../README.md#user-services).

Run `wan-check [PORT [IPv4]]` against a host you administer. It defaults to port `443` on this host's public IPv4 and passes the target to an external TCP probe service. A successful connection from at least one probe gives exit status zero; it does not verify HTTP or TLS.

## Licence

[AGPL-3.0](../../../LICENSE).
