# Maintenance console

`maint` opens a local tmux console for checking and maintaining a headless server without a graphical session.

## Layout

- [`bin/maint`](bin/maint) creates or attaches to the `maint` session.
- [`shell/rc.zsh`](shell/rc.zsh) starts it on a local tty1 Zsh login, outside SSH and tmux.

## Usage

Run `./dotsh install arch/server` to link the command and shell hook. With the [Zsh configuration](../../../core/zsh/README.md) loaded, log in on tty1 or run `maint` from another terminal. The mouse and these keys work without a tmux prefix:

| Key | Opens |
| --- | --- |
| `F1` | Failed user units, uptime, disk usage and btop. The commands refresh every 30 seconds. |
| `F2` | Yazi in your home directory, with `micro` as the editor. |
| `F3` | A login shell in your home directory. |

Detaching or blanking the display leaves the session running. Because the tty1 hook replaces the login shell, detaching there returns to the login prompt. Run `maint --status` for the command output without tmux.

To stop automatic startup, remove the shell hook link (normally `~/.config/zsh/conf.d/rc/maint_console.zsh`). Remove `~/.local/bin/maint` if you no longer want the command.

## Licence

[AGPL-3.0](../../../LICENSE).
