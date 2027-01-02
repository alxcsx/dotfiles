# Unix base

Shared Unix setup for the `dotsh` launcher, Linux DNS and optional SSH key generation.

## Layout

- [module.clj](module.clj): install steps.
- [migrations/](migrations/): cleanup for older installs.

## Usage

From the repository root, run `./dotsh install core/unix`. This links `dotsh` into the local bin directory. On Linux, it enables `systemd-resolved` and uses `sudo` to point `/etc/resolv.conf` at its stub. If the link changes, it restarts `tailscaled` and NetworkManager if they are active.

If no `~/.ssh/id_*.pub` file is found, the installer offers to create an Ed25519 key. Pass `./dotsh --no ssh-key install core/unix` to skip it.

## Licence

[AGPL-3.0](../../LICENSE).
