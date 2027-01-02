# Arch server

Base configuration for a headless Arch Linux server, with Tailscale and OpenSSH for remote access and a tmux console for local maintenance.

## Layout

- [`module.clj`](module.clj) installs the base packages, configures remote access and links the [maintenance console](maint_console/README.md).
- [Network](network/README.md) and [healthguard](healthguard/README.md) are optional install steps. [Backups](../../extra/backup/README.md) are a separate module.
- [`bin/svc`](bin/svc) manages user services. [`bin/server-users`](bin/server-users) manages a separate `agent` account.
- [Caddy](services/caddy/README.md) and [cloudflared](services/cloudflared/README.md) are linked by hand, as are the [File Browser](services/samples/filebrowser/README.md), [Glance](services/samples/glance/README.md) and [Jellyfin](services/samples/jellyfin/jellyfin.container) Quadlet templates.

## Usage

```sh
./dotsh install arch/server
```

The installer enables and starts `tailscaled` and `sshd`. When run interactively, it sets the Tailscale operator and enables Tailscale SSH, bringing Tailscale up if it is not already connected. On initial authentication, `TAILSCALE_AUTHKEY` can supply an auth key; the installer passes it through a temporary file with mode `0600` and removes the file afterward.

The installer adds a [logind drop-in](10-server-lid.conf) to ignore lid and idle events and reloads `systemd-logind`. When `/etc/kernel/cmdline` exists and has no `consoleblank=` setting, it appends `consoleblank=60` and runs `mkinitcpio -P` with elevated privileges and without a separate confirmation. It offers to link the network and healthguard scripts and units but does not enable their timers.

To manage a separate `agent` login, run `arch/server/bin/server-users plan <owner>` from the checkout first. The `apply`, `check` and `undo` commands require root. Review the plan before applying; it includes removing the owner's `docker` group membership if present. Pass additional paths to `check <owner> [path...]` to check whether `agent` can read them.

### User services

To start user services at boot and keep them running after logout, enable lingering once as the server user. The installer does not do this:

```sh
loginctl enable-linger
```

### Service standard

Run these services as user units. Keep instance configuration, domains, credentials and data outside the checkout in `~/services/<name>/`:

| Path | Purpose |
|---|---|
| `service.conf` | Shell-sourceable manifest. Use only trusted files; `svc` sources them. |
| `env`, `env.*` | Secrets, mode `0600`. Units can read `EnvironmentFile=%h/services/<name>/env`. Shared credentials go in `~/.config/server/*.env`. |
| `units/` | systemd or Quadlet user units, links to templates and drop-ins. One-shot and timer-run services need a finite `TimeoutStartSec=` or `RuntimeMaxSec=`. |
| `site.caddy`, `ingress.yml` | Optional Caddy site and Cloudflare Tunnel ingress rules. |
| `data/`, `bin/`, `app/` | Persistent data, local scripts and upstream files, respectively. Keep local changes out of `app/` so it can be replaced. |

| Manifest key | Value |
|---|---|
| `NAME` | Folder name matching `[a-z][a-z0-9-]*`. |
| `DESC` | One-line description. |
| `KIND` | `container` (Quadlet), `systemd` (plain unit), `static` (files served by Caddy) or `external` (a service already running). |
| `RUN`, `TIMERS` | Space-separated unit and timer names. Leave `RUN` empty if there is no unit to manage. |
| `PORTS` | Space-separated `name:port/proto:scope` entries. Protocol is `tcp` or `udp`; scope is `loopback`, `tailnet`, `lan` or `world`. Each port/protocol pair must be unique among managed services. |
| `BACKUP` | Space-separated paths relative to the instance directory. `svc link` adds them to `~/.config/restic/paths` and keeps `~/dotfiles` listed. |

Bind application listeners to loopback unless they need a wider scope. For a tailnet site routed through Caddy, keep its upstream on loopback, use `import tailnet` in `site.caddy` and create a DNS-only A record pointing the hostname at the tailnet IP. `svc` does not modify the firewall. Use `svc list` to see declared ports before choosing an unused port.

#### Managing an instance

Link `svc` once. The example assumes the checkout is at `~/dotfiles` and [Caddy](services/caddy/README.md) is running, which `svc check` requires.

```sh
mkdir -p ~/.local/bin
ln -s ~/dotfiles/arch/server/bin/svc ~/.local/bin/svc
svc new notes systemd 58140
# Edit ~/services/notes/service.conf and units/notes.service; populate env if needed.
svc link notes
svc check
svc up notes
svc audit
```

`svc link` links units into `~/.config/systemd/user/` or `~/.config/containers/systemd/`, registers backup paths and reloads systemd. Change the files under the instance rather than editing the linked destinations. If the instance has a `site.caddy`, linking also validates the running Caddy container's configuration. After validation, apply site changes with `systemctl --user restart caddy`; its admin API is disabled. For `ingress.yml` changes, use `svc ingress` as described in the [cloudflared guide](services/cloudflared/README.md).

To adopt an existing service, add a `service.conf` and put its units or links under `units/`. Directories without a manifest are ignored. After changing a service, relink, check, restart affected units and run `svc audit` to inspect live listeners. To remove one, stop its units and timers with `svc down <name>` if it has any, then run `svc unlink <name>` before removing the instance directory. Remove its entries from the restic paths file separately; unlinking leaves data and backup paths in place.

## Licence

[AGPL-3.0](../../LICENSE).
