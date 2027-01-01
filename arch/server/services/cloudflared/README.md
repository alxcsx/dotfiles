# Cloudflared (generic user unit)

Link `cloudflared.service` into `~/.config/systemd/user/` and keep tunnel credentials outside `dotfiles`:

- `~/services/cloudflared/base.yml` — `tunnel: <uuid>` and `credentials-file: /home/<user>/.cloudflared/<uuid>.json`
- `~/services/<service>/ingress.yml` — per-service ingress rules (list items under `ingress:`)

Assemble, validate, and reload with:

```sh
svc ingress
```

`svc ingress` writes `~/services/cloudflared/config.yml` from `base.yml`, all `*/ingress.yml` fragments, and a trailing `http_status:404` catch-all, runs `cloudflared tunnel --config ... ingress validate`, and restarts `cloudflared.service`.
