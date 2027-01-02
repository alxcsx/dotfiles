# Machines and host configuration

Each host directory is named by the normalized `dot_host` value.
`modules` contains the global modules selected by `./dotsh` for that host.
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
