# mntssh

`mntssh` mounts remote folders over sshfs under `~/mnt` (`MNTSSH_DIR` overrides the base
directory). It runs on Babashka and the module installs `sshfs` (`macfuse` and `sshfs-mac` on
macOS). See [module.clj](module.clj) and [cli.clj](src/extra/mntssh/cli.clj).

```text
Usage:
  mntssh <user@host[:path]> [--ro | --rw]   Mount remote dir at ~/mnt/<host> (default: --ro)
  mntssh -u | --umount <host|user@host|dir>  Unmount ~/mnt/<host> (or a path with a /)
  mntssh -l | --list                         List active mounts under ~/mnt
  mntssh -h | --help                         Show this help
```

- Mounts are read-only by default (`--ro`); pass `--rw` for read-write.
- `--dry-run` prints the `mkdir` and `sshfs` commands without running them.
- A mount lives at `~/mnt/<host>`. `-u` accepts a host name, `user@host`, or an existing path
  containing a `/`.
