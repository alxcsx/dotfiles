# caddy

The host's single Caddy (Quadlet `caddy.container`, host network). It is infrastructure, not part of
any project: a project exposes a loopback port and ships its own `~/services/<name>/site.caddy`
(see [../../SERVICES.md](../../SERVICES.md)). Site blocks, hostnames and domains are machine-local and
never committed here.

- Listeners: `127.0.0.1:58110` (static sites, for cloudflared) and `127.0.0.1:8446` (TLS +
  PROXY protocol, fed by `tailscale serve --tcp 443`).
- Token: `~/.config/server/cloudflare.env` (`CF_API_TOKEN`, Zone→DNS→Edit for your zone), shared by
  Caddy and `cloudflare-ddns`. Never commit.
- Build: `podman build -t localhost/caddy-cf:2.10.2-0.2.4 -f Containerfile .` (the `cfut_` token
  format needs the DNS plugin >= 0.2.4).

## Install

```sh
install -d -m700 ~/.config/server ~/.local/share/server/caddy/{data,config}
install -m600 /dev/null ~/.config/server/cloudflare.env   # then add CF_API_TOKEN=...
install -Dm600 /dev/null ~/services/static-sites/env      # then add STATIC_SITES_DOMAIN=...
ln -sf ~/dotfiles/arch_server/services/caddy/caddy.container ~/.config/containers/systemd/caddy.container
systemctl --user daemon-reload && systemctl --user enable --now caddy
```
