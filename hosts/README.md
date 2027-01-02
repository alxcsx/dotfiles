# Machines and host configuration

Each host directory is named after the normalized host name: `DOT_HOST` when set, else the name
saved in the state directory, else the macOS LocalHostName or `hostname -s`. The name is
lowercased and cut at the first dot (`src/dot/os.clj`).

`modules` contains the global modules selected by `./dotsh` for that host. Two other things
override or extend it:

- `./dotsh select module...` writes `$XDG_STATE_HOME/dotfiles/selection/<host>` and replaces
  `modules` for `install`, `update`, `status`, `doctor` and `--plan` until `./dotsh select --reset`.
- `hosts/<host>/answers.edn` holds tracked answers for the host's questions (written only by
  `./dotsh options --save-host`).

Additional global configuration may live beside `modules` in the host directory.
Module-specific overrides belong under `<module>/hosts/<host>/`.

## `janga` (Primary Desktop — Arch Linux / Hyprland)

- Hardware: AMD desktop with an NVIDIA GPU
- Configured modules: [janga/modules](janga/modules)
- Host overrides: [arch/desktop/hosts/janga/](../arch/desktop/hosts/janga/)
- Local AI: [models](../ai/local/hosts/janga/models.manifest) and [preset](../ai/local/hosts/janga/preset.ini)
- Tailnet access to local AI: off until a client key exists ([ai/local/README.md](../ai/local/README.md))
- Quick check:
  ```bash
  ./dotsh status
  local-ai-pull --host janga --list
  agent-quota
  systemctl --user status llamacpp-daemon.service
  ```

## `varzea` (Laptop — macOS / AeroSpace)

- Hardware: MacBook Air (Apple silicon), little memory
- Configured modules: [varzea/modules](varzea/modules)
- Quick check:
  ```bash
  ./dotsh status
  agent-quota
  brew services list
  ```

## `derby` (Server — Arch Linux)

- Operational profile: server running `llamacpp-daemon`; thermally constrained under sustained load
- Configured modules: [derby/modules](derby/modules)
- Backups (`extra/backup`): [extra/backup/README.md](../extra/backup/README.md)
- Maintenance console (`arch/server/maint_console`): [tty1 tmux session](../arch/server/maint_console/README.md)
- Local AI: [ai/local/hosts/derby/models.manifest](../ai/local/hosts/derby/models.manifest) / [preset.ini](../ai/local/hosts/derby/preset.ini); assistant use (`local-read`, `local-general`), not coding
- Quick check:
  ```bash
  ./dotsh status
  local-ai-pull --host derby --list
  systemctl --user status llamacpp-daemon.service
  ```
