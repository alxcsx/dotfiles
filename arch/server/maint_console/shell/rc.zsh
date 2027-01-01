# Maintenance console: start only on a local tty1 login shell, never in tmux or SSH.
if [[ -o login && $(tty) == /dev/tty1 && -z $TMUX && -z $SSH_CONNECTION ]] && (( $+commands[maint] )); then
  exec maint
fi

# Keep micro as editor inside the maint tmux session (zshenv defaults to emacs).
if [[ -n ${TMUX:-} && $(tmux display-message -p '#S' 2>/dev/null) == maint ]]; then
  export EDITOR=micro
fi
