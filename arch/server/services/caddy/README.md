# Caddy

A rootless Podman Quadlet for the host's reverse proxy and static file server. The shared configuration listens on loopback for Cloudflare Tunnel and Tailscale Serve.

## Layout

- [`Caddyfile`](Caddyfile) serves static files on `127.0.0.1:58110`, defines the `tailnet` snippet for TLS, and imports `~/services/<name>/site.caddy` through the container mount.
- [`Containerfile`](Containerfile) builds Caddy with the Cloudflare DNS plugin for ACME DNS challenges.
- [`caddy.container`](caddy.container) defines the host network, mounts and environment files.

## Usage

Install Podman with Quadlet support. From this directory, build the image first; the Quadlet does not pull it:

```sh
podman build -t "$(sed -n 's/^Image=//p' caddy.container)" -f Containerfile .
```

Create the directories and environment files as the server user. Keep both files mode `0600` and outside the checkout:

- `~/.config/server/cloudflare.env`: `CF_API_TOKEN`, scoped to DNS edits for the zone. This is also used by [Cloudflare DDNS](../../network/README.md).
- `~/services/static-sites/env`: `STATIC_SITES_DOMAIN`, the base domain for static sites. Place the files for `name.example.com` in `~/files/static-sites/name/` when that value is `example.com`.

```sh
mkdir -p ~/files/static-sites ~/services/static-sites ~/.config/containers/systemd
install -d -m700 ~/.config/server ~/.local/share/server/caddy/{data,config}
ln -s ~/dotfiles/arch/server/services/caddy/caddy.container ~/.config/containers/systemd/caddy.container
systemctl --user daemon-reload
systemctl --user start caddy.service
```

If the checkout is not at `~/dotfiles`, adjust both the link target and the Caddyfile volume path. The Quadlet's `[Install]` section adds the generated service to the user default target. Do not enable the generated service with `systemctl`; see [user services](../../README.md#user-services) for startup without a login.

For a tailnet reverse proxy, use the [service standard](../../README.md#service-standard) and `import tailnet` in the site block. The Caddyfile expects Tailscale Serve to forward TCP port `443` to `127.0.0.1:8446` with PROXY protocol v2. Restart Caddy after validating site changes; the admin API is disabled.

## Licence

[AGPL-3.0](../../../../LICENSE) for the files in this directory. Caddy and its plugin have their own licences.
