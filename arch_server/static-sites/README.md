# static-sites

Wildcard static site hosting on derby: drop a built site into a folder and it is
public at `https://<folder>.<domain>/`. Two user Quadlets (symlinked from this
directory by `./dot.sh install arch_server`, which asks first):

| Quadlet | Container | Listens on | Role |
|---|---|---|---|
| `static-sites.container` | Caddy | `127.0.0.1:58110` | serves `~/services/static-sites/sites/<name>/` for `<name>.<domain>` (`Caddyfile`) |
| `site-uploads.container` | File Browser Next | `127.0.0.1:58111` | private upload UI over the same `sites/` folder |

Site files live in `~/services/static-sites/sites` and are included in the
services backup.

## Configuration

The domain is machine-local and not committed. `./dot.sh install arch_server`
asks for it and writes `~/.config/static-sites/env` (mode 600):

```sh
STATIC_SITES_DOMAIN=<domain>
```

Caddy reads it through the Quadlet's `EnvironmentFile`. Restart
`static-sites.service` after changing it.

## Publish a site

1. Open `https://<host>.<tailnet>.ts.net:8444/` from the tailnet (`tailscale serve`
   proxies port `8444` to `localhost:58111`). The user is `admin`; the first
   password is generated at start-up:

   ```sh
   journalctl --user -u site-uploads.service --no-pager | rg 'randomly generated password'
   ```

   Change it after signing in.
2. Create a folder named for the subdomain (e.g. `portfolio`) and drag the **built
   site files** into it, with `index.html` at its root.
3. It is public immediately at `https://portfolio.<domain>/`.

Only the uploader is tailnet-only; everything inside a site folder is public.
Explicit DNS records for other services take precedence over the wildcard.

## How traffic arrives

A Cloudflare tunnel routes `*.<domain>` to Caddy on `localhost:58110`, and a
proxied wildcard CNAME points at that tunnel. Both need derby to be awake.

## Disable

- Upload route: `tailscale serve --https=8444 off`.
- Hosting: stop `static-sites.service` and `site-uploads.service`, remove the
  wildcard ingress rule from your Cloudflare tunnel config, restart the tunnel
  service, and delete the wildcard DNS CNAME.
