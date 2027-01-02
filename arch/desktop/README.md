# Arch desktop

The Linux desktop: Hyprland with the Noctalia shell, plus settings for the apps around it. Hyprland
config is written in Fennel and compiled to Lua at install; per-host overrides go in `hosts/<host>/arch/desktop/` at the repo root (this repo's are in
`overrides/arch/desktop/hosts/`).
The install also offers to set up an OpenSSH server. See [module.clj](module.clj).
