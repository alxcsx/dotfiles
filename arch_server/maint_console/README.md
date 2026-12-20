# maint_console

Cheap maintenance console: a tmux session `maint` with `status` (failed units,
uptime, df + btop), `files` (yazi in `$HOME`) and `shell` (plain login shell). No
compositor, no daemon; the tty1 login prompt stays.

## Use
- Log in on tty1; the login shell runs `maint` (SSH/other ttys unaffected). F1 = status, F2 = files, F3 = shell (no prefix); mouse on, `EDITOR=micro`.
- Exit tmux to get back to the login prompt; run `maint` anytime to attach again.

## Cost
Nothing when the screen is off: the tmux session starts only when a tty1 login runs `maint`.

## Remove
Delete `~/.local/bin/maint` and `~/.config/zsh/conf.d/rc/maint_console.zsh`; optionally uninstall tmux/yazi/btop/micro.
