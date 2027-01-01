# maint_console

The maintenance console uses a tmux session named `maint`. The `status` window
shows failed user units, `uptime`, `df`, and btop. The `files` window opens yazi
in `$HOME`. The `shell` window opens a login shell. No graphical session is needed.

## Use
- Log in to Zsh on tty1 to start `maint` automatically. SSH and other terminals
  do not start it automatically. Press F1 for status, F2 for files, or F3 for a
  shell. No tmux prefix is needed. The mouse is enabled and `EDITOR=micro`.
- Detach from tmux to return to the login prompt. Log in again on tty1 or run
  `maint` from another shell to reattach.

## Cost
The session starts when `maint` runs, either at tty1 login or by hand.
Detaching or blanking the screen does not stop it. The status window runs btop
and refreshes its command output every 30 seconds.

## Remove
Delete the links at `~/.local/bin/maint` and
`~/.config/zsh/conf.d/rc/maint_console.zsh` (default paths). Uninstall tmux, yazi,
btop, or micro only if you no longer use them.
