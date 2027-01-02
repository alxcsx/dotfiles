# Cloudflared (generic user unit)

`cloudflared` is not installed by any module. Install it first (for example
`sudo pacman -S cloudflared`). `svc` must also be linked first:
`ln -s ~/dotfiles/arch/server/bin/svc ~/.local/bin/svc`.

Link `cloudflared.service` into `~/.config/systemd/user/` and keep tunnel credentials outside `dotfiles`:

- `~/services/cloudflared/base.yml` — `tunnel: <uuid>` and `credentials-file: /home/<user>/.cloudflared/<uuid>.json`
- `~/services/<service>/ingress.yml` — per-service ingress rules (list items under `ingress:`)

## Install

Create the configuration files first, then link and enable the service:

```sh
sudo pacman -S cloudflared          # once; not managed by a module
mkdir -p ~/.config/systemd/user ~/services/cloudflared
# Write ~/services/cloudflared/base.yml and the ~/services/<service>/ingress.yml files.
ln -sf ~/dotfiles/arch/server/services/cloudflared/cloudflared.service \
  ~/.config/systemd/user/cloudflared.service
systemctl --user daemon-reload
svc ingress                         # assemble config.yml, validate, restart cloudflared.service
systemctl --user enable --now cloudflared.service
```

User services keep running without a login only with linger: `loginctl enable-linger`.

## Assemble and validate

Assemble, validate, and reload with:

```sh
svc ingress
```

`svc ingress` writes `~/services/cloudflared/config.yml` from `base.yml`, all `*/ingress.yml` fragments, and a trailing `http_status:404` catch-all, runs `cloudflared tunnel --config ... ingress validate`, and restarts `cloudflared.service`.
