# Extraction index

These units still ship in one checkout. Paths are relative to the repository root.

The first three migration stages added [catalog discovery](src/dot/catalog.clj), [module classpath loading and header validation](src/dot/module.clj), [state writes that retain other modules' rows](src/dot/state.clj), and [separate root lookups and config overrides](src/dot/system.clj). The [CLI](src/dot/main.clj) still defaults all roots to its checkout and discovers modules from one root. There is no public module API, source manifest or external-source trust flow yet.

| Unit | Path and README | Licence | What blocks extraction today |
| --- | --- | --- | --- |
| Engine | [`src/dot/`](src/dot/README.md), [`dotsh`](dotsh), [`lib/`](lib/) | AGPL-3.0 | Publish an install API and runtime SDK, replace checkout-relative launchers, and support configured module sources before loading external recipes. Self-install still lives in `core/unix`. |
| Agent tooling | [`ai/agents/`](ai/agents/README.md) | AGPL-3.0 | Separate the tools and kit defaults from client installation and configuration wiring. Role overrides have moved; launchers still assume the current directory depth and share engine libraries. |
| Herdr mods | [`extra/herdr/herdr-app/mods/`](extra/herdr/herdr-app/mods/README.md) | AGPL-3.0 changes; Apache-2.0 upstream portions and unchanged file ([NOTICE](extra/herdr/herdr-app/mods/NOTICE)) | Configure the doctor target instead of hardcoding it in `agent-panels`; separate mod packaging from the installer and its knowledge of agent client directories. |
| dotsh TUI | [`src/dot/tui/`](src/dot/tui/README.md), [`src/dot/tui.clj`](src/dot/tui.clj) | AGPL-3.0 | The entry point and effects call `dot.main` directly. An independent frontend needs a supported engine interface. |
| Core modules | [`core/`](core/README.md) | AGPL-3.0 | Move launcher linking and warm-up out of `core/unix`; separate SSH and resolver setup. Shell snippet paths are still an engine convention tied to `core/zsh`. |
| Development modules | [`dev/`](dev/README.md) | AGPL-3.0; [Gruber Darker theme](dev/emacs/config/themes/gruber-darker-theme.el) MIT | Separate Git, mise and containers from `dev/base`. Emacs needs the whole backend module for its Rust tooling. |
| Arch modules | [`arch/`](arch/README.md) | AGPL-3.0 | Server components still install through the parent recipe rather than independent modules. Caddy's container config assumes the checkout path. |
| macOS modules | [`macos/`](macos/README.md) | AGPL-3.0 | Move baseline GNU tool setup out of the engine and into a module; use the shared install API for platform helpers. |
| Extra modules | [`extra/`](extra/README.md) | AGPL-3.0; see Herdr above | Backup still defaults to `~/dotfiles`; mntssh still needs `dev/base` for Babashka. Syncthing's device list has moved to overrides. |
| AI modules | [`ai/`](ai/README.md) | AGPL-3.0 | Model lists and presets have moved to overrides. Local AI and agent tooling still use engine internals and checkout-relative launchers. |

See [LICENSE](LICENSE) for the repository's AGPL-3.0 terms.
