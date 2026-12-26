# Server service standard

One contract for every service on a server host, for humans and agents. Tool: `arch_server/bin/svc`
(link it: `ln -s ~/dotfiles/arch_server/bin/svc ~/.local/bin/svc`).

## Where things live

| Kind | Home | Installed by |
|---|---|---|
| **Core services** (Caddy, cloudflared) | `dotfiles/arch_server/services/<name>/` | linked by hand, see each README |
| **Samples** (generic app templates) | `dotfiles/arch_server/services/samples/<app>/` | symlinked from a private service's `units/` |
| **Host tools** (backup, network, healthguard) | `dotfiles/arch_server/<name>/` | `./dot install` |
| **Private** (anything not for the public repo; containerized or not; own repo, third-party or none) | `~/services/<name>/` on the host only | `svc` |

`dotfiles` is public: never put hostnames, domains, service names, tokens or `env` files of private services there. Examples here use `example.com`.

## Folder contract (`~/services/<name>/`)

```
service.conf   manifest, KEY=value, shell-sourceable. The source of truth.
env, env.*     secrets for the unit (EnvironmentFile). Mode 0600. Never committed, never pasted in logs.
units/         systemd/Quadlet files (.container .service .timer), symlinks to dotfiles templates, and *.d/ drop-ins.
site.caddy     optional Caddy block; tailnet-routed hosts live here. Imported automatically.
ingress.yml    optional cloudflared ingress fragment (assembled by 'svc ingress').
data/          state we own. Listed in BACKUP to be restored by restic.
bin/           (optional) our own helper scripts (deploy, health checks); never overwritten by upstream.
app/           (optional) upstream/repo content (git clone, release dir, tarball); may be 'git reset --hard'.
README.md      (optional) anything a human or agent needs that the manifest can't say.
```

Everything we write goes in `units/`, `bin/`, `site.caddy`, `ingress.yml`, `service.conf`, `env*`. Everything
the upstream ships stays in `app/`. Generic apps can symlink `units/<x>.container` to a template in
`dotfiles/arch_server/services/samples/<app>/` and put host-specific mounts/env in `units/<x>.container.d/10-instance.conf`.

## `service.conf` keys

| key | meaning |
|---|---|
| `NAME` | must equal the folder name; `[a-z][a-z0-9-]*` |
| `DESC` | one line; `svc check` fails while it says TODO |
| `KIND` | `container` (Quadlet), `systemd` (plain user unit), `static` (files served by Caddy), `external` (routes to something already running) |
| `RUN` | space-separated list of units to start/stop/status (`foo` or `foo.service`); empty for static/external |
| `TIMERS` | space-separated list of timer units (`foo-backup` or `foo-backup.timer`) |
| `PORTS` | space-separated `name:port/proto:scope` (`proto`: `tcp\|udp`, `scope`: `loopback\|tailnet\|lan\|world`). Unique `port/proto` across host. Hosts come from `site.caddy` only |
| `BACKUP` | space-separated paths relative to the folder; `svc link` appends them to `~/.config/restic/paths` |

## Commands

- `svc new <name> <kind> [port] [host]` — scaffold folder, `service.conf`, `units/`, `0600 env`, optional `site.caddy`
- `svc link <name>` — fix `env*` to `0600`, symlink `units/*` (including `*.d/` drop-in dirs and template symlinks), register `BACKUP`, `daemon-reload`, `caddy validate`
- `svc unlink <name>` — remove unit/drop-in symlinks and `daemon-reload` (keeps `data/` and backup entries)
- `svc up|down|status <name>` — enable/start, stop, or show status for all `RUN` and `TIMERS` units
- `svc list` — table of `NAME`, `KIND`, `PORTS`, `HOSTS` (from `site.caddy`), and `STATE`
- `svc check` — validate `service.conf` (`PORTS`, no legacy `PORT`/`HOST`/`EXPOSE`), `env*` `0600`, `TODO`s, links, `Type=oneshot`/timer runtime caps (`TimeoutStartSec=`/`RuntimeMaxSec=`), backups, and `caddy validate`
- `svc audit` — verify non-loopback listeners (`ss -ltnup` + `podman port`) match declared `PORTS` or allowlist (`sshd`, `cockpit`), flag undeclared `tailscale serve` targets and exposed never-expose ports, and print `privileged-request` commands for `world`/`lan` ports lacking a `ufw` rule (never mutates `ufw`)
- `svc ingress` — assemble `~/services/cloudflared/config.yml` from `base.yml` and `*/ingress.yml`, validate with `cloudflared tunnel --config ... ingress validate`, and restart `cloudflared.service`

## Rules

1. Units are **user** units (`systemctl --user`), never system. `Type=oneshot` and timer-run services must set `TimeoutStartSec=` or `RuntimeMaxSec=`.
2. Containers bind `127.0.0.1:<PORT>` or use host net with a loopback listener unless `PORTS` declares `tailnet`, `lan`, or `world` (then `ufw` is a separate `privileged-request`, never edited by `svc`).
3. Tailnet sites use `import tailnet` in `site.caddy`; do not repeat the TLS block. DNS: one A record `HOST → tailnet IP` (DNS only).
4. Secrets only in `env`, `env.*`, or `~/.config/server/*.env`. Units reference them with `EnvironmentFile=%h/services/<name>/env`.
5. Do not edit `~/.config/systemd/user` or `~/.config/containers/systemd` by hand for these services: they are symlinks created by `svc link`.
6. Changing a service = edit its folder, `svc link <name>`, `svc check`, restart the unit. Caddy picks up `site.caddy` on `systemctl --user restart caddy` (admin API is off).
7. Third-party services: `KIND` as appropriate, upstream stays untouched in `app/`, our scripts go in `bin/`, config via `env*` and `units/`.
8. After any change run `svc check` and `svc audit`. They exit non-zero on problems.
9. Update the Services table in `~/AGENTS.md` when a service is added or removed (one line, from `svc list`).

## Workflow

```sh
svc new notes systemd 58140 notes.example.com   # scaffold folder, units/, site.caddy, 0600 env
$EDITOR ~/services/notes/{service.conf,units/*,env}
svc link notes        # symlink units, register backup, validate caddy, daemon-reload
systemctl --user restart caddy
svc up notes          # enable & start RUN + TIMERS
svc check && svc audit && svc list
```

Remove: `svc down <name>`, `svc unlink <name>`, drop the folder and its lines in `~/.config/restic/paths`.
Free ports: pick unused numbers in `58100–58199` (`svc list` shows taken ones).

## Adopting existing services

Add a `service.conf` (and move or symlink units into `units/`) one service at a time;
`svc check` ignores folders without a `service.conf`.
