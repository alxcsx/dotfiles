# mntssh

`mntssh` mounts remote directories over SSHFS. It runs on Babashka.

## Layout

- [`bin/mntssh`](bin/mntssh) launches the [CLI](src/extra/mntssh/cli.clj).
- [`module.clj`](module.clj) links the command into `~/.local/bin` and installs SSHFS on Arch Linux or macFUSE and `sshfs-mac` on macOS.

## Usage

Run `./dotsh install extra/mntssh` from the checkout. Set `MNTSSH_DIR` to override the default base directory of `~/mnt`.

```text
Usage:
  mntssh <user@host[:path]> [--ro | --rw]   Mount remote dir at ~/mnt/<host> (default: --ro)
  mntssh -u | --umount <host|user@host|dir>  Unmount ~/mnt/<host> (or a path with a /)
  mntssh -l | --list                         List active mounts under ~/mnt
  mntssh -h | --help                         Show this help
```

- Mounts are read-only by default; pass `--rw` for read-write.
- `--dry-run` prints the commands it would run without creating a directory or changing mounts.
- Each host has one mount directory, `<base>/<host>`. Mounting another directory from that host first attempts to unmount the existing one. `-u` accepts a host name, `user@host`, or an existing directory path containing `/`.

## Licence

[AGPL-3.0](../../LICENSE).
