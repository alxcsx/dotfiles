# Machines and host configuration

Each host directory is named by the normalized `dot_host` value.
`modules` contains the global modules selected by `./dot` for that host.
Additional global configuration may live beside `modules` in the host directory.
Module-specific overrides belong under `<module>/hosts/<host>/`.

## `janga` (Primary Desktop — Arch Linux / Hyprland)

- **Hardware:** AMD Ryzen 9 5900XT (16c/32t), 62 GiB RAM, NVIDIA GeForce RTX 4070 Ti SUPER (16 GB VRAM)
- **Configured modules:** [janga/modules](janga/modules)
- **Host overrides:** [arch_desktop/hosts/janga/](../arch_desktop/hosts/janga/)
- **Local AI (`local-ai`):** `gpu-16gb` profile / [local-ai/hosts/janga/models.manifest](../local-ai/hosts/janga/models.manifest) / [preset.ini](../local-ai/hosts/janga/preset.ini)
  - `local-code`: `qwen4-35b-a3b.gguf` (~35 GiB, `Q4_K_M`, MoE offloaded via `n-cpu-moe=34`)
  - `local-read`: `gemma-4-26B-A4B-it-MXFP4_MOE.gguf` (~15.4 GiB, `MXFP4`)
  - `local-general`: `gpt-oss-20b.gguf` (~11.3 GiB, `MXFP4`)
  - `local-fast`: `qwen3-8b.gguf` (~4.7 GiB, `Q4_K_M`)
- **Tailnet access to local AI:** off until a client key exists ([local-ai/README.md](../local-ai/README.md))
- **Quick check:**
  ```bash
  ./dot status
  local-ai-pull --host janga --list
  agent-quota
  systemctl --user status llamacpp-daemon.service
  ```

## `varzea` (Laptop — macOS / AeroSpace)

- **Hardware:** MacBook Air (M1, 2020; 4P+4E cores, 7-core GPU), 8 GiB unified memory
- **OS:** macOS 15 (Sequoia)
- **Configured modules:** [varzea/modules](varzea/modules)
- **Quick check:**
  ```bash
  ./dot status
  agent-quota
  brew services list
  ```

## `derby` (Server — Arch Linux)

- **Operational profile:** server running `llamacpp-daemon`; thermally constrained under sustained load
- **Configured modules:** [derby/modules](derby/modules)
- **Maintenance console (`arch_server/maint_console`):** tty1 tmux session with failed units/uptime/df status + btop, yazi, and a login shell (F1-F3).
- **Local AI:** [local-ai/hosts/derby/models.manifest](../local-ai/hosts/derby/models.manifest) / [preset.ini](../local-ai/hosts/derby/preset.ini); assistant use (`local-read`, `local-general`), not coding
- **Quick check:**
  ```bash
  ./dot status
  local-ai-pull --host derby --list
  systemctl --user status llamacpp-daemon.service
  ```
