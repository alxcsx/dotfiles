# caddy

The host's single Caddy (Quadlet `caddy.container`, host network). It is infrastructure, not part of
any project: a project exposes a loopback port and ships its own `~/services/<name>/site.caddy`
(see the [service standard](../../README.md#service-standard)). Site blocks, hostnames and domains are machine-local and
never committed here.

- It listens on loopback only, for cloudflared and `tailscale serve`; ports are in [Caddyfile](Caddyfile).
- Token: `~/.config/server/cloudflare.env` (`CF_API_TOKEN`, Zone→DNS→Edit for your zone), shared by
  Caddy and `cloudflare-ddns`. Never commit.
- Build, from this folder: `podman build -t "$(sed -n 's/^Image=//p' caddy.container)" -f Containerfile .`
  Tokens in the `cfut_` format need a recent DNS plugin; see [Containerfile](Containerfile).

## Install

This expects the checkout at `~/dotfiles`: [caddy.container](caddy.container) mounts
`%h/dotfiles/arch/server/services/caddy/Caddyfile`, and the link below points there. If the
checkout is elsewhere, change the volume path in `caddy.container` and the link target.

```sh
mkdir -p ~/files/static-sites ~/.config/containers/systemd
install -d -m700 ~/.config/server ~/.local/share/server/caddy/{data,config}
install -m600 /dev/null ~/.config/server/cloudflare.env   # then add CF_API_TOKEN=...
install -Dm600 /dev/null ~/services/static-sites/env      # then add STATIC_SITES_DOMAIN=...
ln -sf ~/dotfiles/arch/server/services/caddy/caddy.container ~/.config/containers/systemd/caddy.container
systemctl --user daemon-reload && systemctl --user start caddy
```

Quadlet generates `caddy.service`, so `systemctl --user enable` refuses it; the `[Install]` section
in [caddy.container](caddy.container) already starts it with the user session.

User services and timers keep running without a login only with linger: `loginctl enable-linger`.
