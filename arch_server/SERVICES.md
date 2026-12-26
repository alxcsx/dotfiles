# Server service standard

One contract for every service on a server host, for humans and agents. Tool: `arch_server/bin/svc`
(link it: `ln -s ~/dotfiles/arch_server/bin/svc ~/.local/bin/svc`).

## Where things live

| Kind | Home | Installed by |
|---|---|---|
| **Core / public** (Caddy, backup, network, glance) | `dotfiles/arch_server/<name>/` | `./dot install`, Caddy snippets in `caddy/sites.d/<name>.caddy` |
| **Private** (anything not for the public repo; containerized or not; own repo, third-party or none) | `~/services/<name>/` on the host only | `svc` |

`dotfiles` is public: never put hostnames, domains, service names, tokens or `env` files of private services there. Examples here use `example.com`.

## Folder contract (`~/services/<name>/`)

```
service.conf   manifest, KEY=value, shell-sourceable. The source of truth.
env            secrets for the unit (EnvironmentFile). Mode 0600. Never committed, never pasted in logs.
units/         every systemd/Quadlet file for this service (.container .service .timer ...)
site.caddy     optional Caddy block; only the tailnet-routed case. Imported automatically.
data/          state we own. Listed in BACKUP to be restored by restic.
app/           (optional) the code: a git clone, a release dir, a third-party tarball. Not ours to edit
               if third-party; never put our config inside it.
README.md      (optional) anything a human or agent needs that the manifest can't say.
```

Everything we write goes in `units/`, `site.caddy`, `service.conf`, `env`. Everything the upstream ships
stays in `app/`. That separation is what lets third-party and repo-less services share the standard.

## `service.conf` keys

| key | meaning |
|---|---|
| `NAME` | must equal the folder name; `[a-z][a-z0-9-]*` |
| `DESC` | one line; `svc check` fails while it says TODO |
| `KIND` | `container` (Quadlet), `systemd` (plain user unit), `static` (files served by Caddy), `external` (just routes to something already running) |
| `RUN` | unit to start (`foo` or `foo.service`); empty for static/external |
| `PORT` | loopback port the app listens on. Unique across the host, checked by `svc check` |
| `HOST` | fqdn, empty if not routed |
| `EXPOSE` | `none`, `tailnet` (Caddy via `tailscale serve`; needs `site.caddy`) or `cloudflared` (public; ingress is added by hand, then say so in README.md) |
| `BACKUP` | space-separated paths relative to the folder; `svc link` appends them to `~/.config/restic/paths` |

## Rules

1. Units are **user** units (`systemctl --user`), never system. Anything scheduled has `RuntimeMaxSec=` / `TimeoutStartSec=`.
2. Containers bind `127.0.0.1:<PORT>` or use host net with a loopback listener. Nothing binds `0.0.0.0` unless it is meant to be world-open (then ufw is a separate privileged request).
3. Tailnet sites use `import tailnet` in `site.caddy`; do not repeat the TLS block. DNS: one A record `HOST → tailnet IP` (DNS only).
4. Secrets only in `env` or `~/.config/server/*.env`. Units reference them with `EnvironmentFile=%h/services/<name>/env`.
5. Do not edit `~/.config/systemd/user` or `~/.config/containers/systemd` by hand for these services: they are symlinks created by `svc link`.
6. Changing a service = edit its folder, `svc link <name>`, `svc check`, restart the unit. Caddy picks up `site.caddy` on `systemctl --user restart caddy` (admin API is off).
7. Third-party services: `KIND` as appropriate, upstream stays untouched in `app/`, config via `env` and `units/`.
8. After any change run `svc check` (ports, perms, links, backup, `caddy validate`). It exits non-zero on problems.
9. Update the Services table in `~/AGENTS.md` when a service is added or removed (one line, from `svc list`).

## Workflow

```sh
svc new notes systemd 58140 notes.example.com   # scaffold folder, units/, site.caddy, 0600 env
$EDITOR ~/services/notes/{service.conf,units/*,env}
svc link notes        # symlink units, register backup, validate caddy, daemon-reload
systemctl --user restart caddy
svc up notes          # enable --now RUN
svc check; svc list
```

Remove: `svc unlink <name>`, stop the unit, drop the folder and its lines in `~/.config/restic/paths`.
Free ports: pick unused numbers in `58100–58199` (`svc list` shows taken ones).

## Adopting existing services

Add a `service.conf` (and move or symlink units into `units/`) one service at a time;
`svc check` ignores folders without a `service.conf`.
