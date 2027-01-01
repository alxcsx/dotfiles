# herdr
if (( $+commands[herdr] )); then
  alias h='herdr'
  alias hs='herdr status'
  alias hm='herdr machine'
  alias hw='herdr worktree'
  source <(herdr completion zsh)
fi
