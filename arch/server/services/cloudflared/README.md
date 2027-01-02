# cloudflared

A systemd user unit for a locally managed Cloudflare Tunnel. Tunnel credentials and routes stay on the host outside the checkout.

## Layout

- [`cloudflared.service`](cloudflared.service) starts the tunnel using `~/services/cloudflared/config.yml`.
- [`svc ingress`](../../bin/svc) generates that file from `~/services/cloudflared/base.yml` and the `ingress.yml` fragments in `~/services/<name>/`.

## Usage

Install the `cloudflared` package and [link `svc`](../../README.md#managing-an-instance). The server module does neither.

Create `~/services/cloudflared/base.yml` with `tunnel: <uuid>` and `credentials-file:` set to the absolute path of the tunnel's JSON credentials. In each instance's `ingress.yml`, write only the indented YAML list items, with no top-level `ingress:` key. Keep fragments specific to the host; file glob order is rule order, and any catch-all must come last.

```sh
mkdir -p ~/.config/systemd/user ~/services/cloudflared
ln -s ~/dotfiles/arch/server/services/cloudflared/cloudflared.service \
  ~/.config/systemd/user/cloudflared.service
systemctl --user daemon-reload
svc ingress
systemctl --user enable --now cloudflared.service
```

Run `svc ingress` again after editing routes. It adds a trailing `http_status:404` rule if none is present, validates the assembled config before replacing the existing one, and restarts the service. See [user services](../../README.md#user-services) for startup without a login.

## Licence

[AGPL-3.0](../../../../LICENSE) for the files in this directory. cloudflared has its own licence.
