# Arch server

The base for a headless Linux server: remote access over Tailscale and SSH, power settings that keep
a laptop running with the lid closed, and a [tty1 maintenance console](maint_console/README.md).
See [module.clj](module.clj) for the steps.

```sh
./dotsh install arch/server
```

An interactive install asks about each optional part: [network](network/README.md) and
[healthguard](healthguard/README.md). Backups are a separate module, [extra/backup](../../extra/backup/README.md).

## What install changes

- Installs packages with sudo (`tailscale`, `openssh`, `tmux`, `yazi`, `btop`, `micro`, `deno`,
  `curl`, `jq`), enables and starts the system units `tailscaled` and `sshd`.
- Configures Tailscale interactively: `sudo tailscale set --operator=<user> --ssh` when Tailscale
  is already up, or `sudo tailscale up --operator=<user> --ssh --hostname=<host>`. Set
  `TAILSCALE_AUTHKEY` to pass an auth key (written to a mode 0600 temp file and removed after).
- Installs `10-server-lid.conf` to `/etc/systemd/logind.conf.d/10-server-lid.conf` and reloads
  `systemd-logind`.
- If `/etc/kernel/cmdline` exists and has no `consoleblank=`, appends `consoleblank=60` with
  `sudo sed -i` and runs `sudo mkinitcpio -P`. There is no confirmation prompt for this step.
- Links `maint_console/bin/maint` and its shell snippet.
- Offers [network](network/README.md) and [healthguard](healthguard/README.md): links their scripts
  into `~/.local/bin`, their `.service`/`.timer` units into `~/.config/systemd/user/`, and runs
  `systemctl --user daemon-reload`. It does not enable their timers; see the two READMEs for the
  `systemctl --user enable --now` commands.

`bin/server-users plan|apply|check|undo <owner>`, run as root, manages a separate `agent` account for all agents.

## User services and linger

User services and timers on a server (Caddy, cloudflared, healthguard, cloudflare-ddns, backup)
keep running without an active login only after lingering is enabled for the user. `arch/server`
does not run it; enable it once as that user:

```sh
loginctl enable-linger
```

The installer does not link `bin/svc`, [Caddy](services/caddy/README.md),
[cloudflared](services/cloudflared/README.md) or the app templates in `services/samples/`
([File Browser](services/samples/filebrowser/README.md), [Glance](services/samples/glance/README.md), Jellyfin).
Link them by hand.

## Service standard

One contract for every service on a server host, for humans and agents. The tool is `bin/svc`:
`ln -s ~/dotfiles/arch/server/bin/svc ~/.local/bin/svc`. Read the script for its commands.

### Where things live

| Kind | Home | Installed by |
|---|---|---|
| **Core services** (Caddy, cloudflared) | `dotfiles/arch/server/services/<name>/` | linked by hand, see each README |
| **Samples** (generic app templates) | `dotfiles/arch/server/services/samples/<app>/` | symlinked from a private service's `units/` |
| **Host tools** (network, healthguard) | `dotfiles/arch/server/<name>/` | `./dotsh install` |
| **Private** (anything not for the public repo; containerized or not; own repo, third-party or none) | `~/services/<name>/` on the host only | `svc` |

`dotfiles` is public: never put hostnames, domains, service names, tokens or `env` files of private services there. Examples here use `example.com`.

### Folder contract (`~/services/<name>/`)

- `service.conf`: the manifest and source of truth, `KEY=value`, shell-sourceable.
- `env`, `env.*`: secrets. Mode 0600, never committed or pasted in logs.
- `units/`: systemd and Quadlet files, symlinks to dotfiles templates, and `*.d/` drop-ins.
- `site.caddy`, `ingress.yml`: optional routing through Caddy or cloudflared.
- `data/`: state we own. List it in `BACKUP` so restic covers it.
- `bin/`: our helper scripts. `app/`: upstream content, which may be reset at any time.

Everything we write goes in `units/`, `bin/`, `site.caddy`, `ingress.yml`, `service.conf`, `env*`. Everything
the upstream ships stays in `app/`. Generic apps can symlink `units/<x>.container` to a template in
`dotfiles/arch/server/services/samples/<app>/` and put host-specific mounts/env in `units/<x>.container.d/10-instance.conf`.

### `service.conf` keys

| key | meaning |
|---|---|
| `NAME` | must equal the folder name; `[a-z][a-z0-9-]*` |
| `DESC` | one line; `svc check` fails while it says TODO |
| `KIND` | `container` (Quadlet), `systemd` (plain user unit), `static` (files served by Caddy), `external` (routes to something already running) |
| `RUN` | space-separated list of units to start/stop/status (`foo` or `foo.service`); empty for static/external |
| `TIMERS` | space-separated list of timer units (`foo-backup` or `foo-backup.timer`) |
| `PORTS` | space-separated `name:port/proto:scope` (`proto`: `tcp\|udp`, `scope`: `loopback\|tailnet\|lan\|world`). Unique `port/proto` across host. Hosts come from `site.caddy` only |
| `BACKUP` | space-separated paths relative to the folder; `svc link` appends them to `~/.config/restic/paths` and keeps `~/dotfiles` listed |

### Rules

1. Units are **user** units (`systemctl --user`), never system. `Type=oneshot` and timer-run services must set `TimeoutStartSec=` or `RuntimeMaxSec=`.
2. Containers bind `127.0.0.1:<PORT>` or use host net with a loopback listener unless `PORTS` declares `tailnet`, `lan`, or `world` (then `ufw` is a separate `privileged-request`, never edited by `svc`).
3. Tailnet sites use `import tailnet` in `site.caddy`; do not repeat the TLS block. DNS: one A record `HOST → tailnet IP` (DNS only).
4. Secrets only in `env`, `env.*`, or `~/.config/server/*.env`. Units reference them with `EnvironmentFile=%h/services/<name>/env`.
5. Do not edit `~/.config/systemd/user` or `~/.config/containers/systemd` by hand for these services: they are symlinks created by `svc link`.
6. Changing a service = edit its folder, `svc link <name>`, `svc check`, restart the unit. Caddy picks up `site.caddy` on `systemctl --user restart caddy` (admin API is off).
7. Third-party services: `KIND` as appropriate, upstream stays untouched in `app/`, our scripts go in `bin/`, config via `env*` and `units/`.
8. After any change run `svc check` and `svc audit`. They exit non-zero on problems.
9. Update the Services table in `~/AGENTS.md` when a service is added or removed (one line, from `svc list`).

### Workflow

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

### Adopting existing services

Add a `service.conf` (and move or symlink units into `units/`) one service at a time;
`svc check` ignores folders without a `service.conf`.
