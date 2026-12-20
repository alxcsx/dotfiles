# Host configuration
Each host directory is named by the normalized `dot_host` value.
`modules` contains the global modules selected by `dot.sh` for that host.
Additional global configuration may live beside `modules` in the host directory.
Module-specific overrides belong under `<module>/hosts/<host>/`.
