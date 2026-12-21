# ls -> eza
alias ls='eza --icons'
alias ll='eza -lh --icons --git'
alias la='eza -lah --icons --git'
alias tree='eza --tree --icons --git'
compdef eza=ls

# cat -> bat
alias cat='bat'

# core
alias grep='rg --color=auto'
alias diff='diff --color=auto'
alias df='df -h'
alias du='du -h'
alias free='free -h'
alias top='btop'

alias -- -='cd -'



alias vim='nvim'

if [[ "$OSTYPE" == linux* ]]; then
  caffeinate() {
    while (( $# )); do
      case "$1" in
        -[dDiImsu]*) shift ;;
        --) shift; break ;;
        *) break ;;
      esac
    done
    (( $# )) || set -- sleep infinity
    # Turn an interrupt into a return so non-interactive Zsh also runs always.
    setopt localoptions localtraps
    trap 'return 130' INT
    {
      [[ -t 1 ]] && setterm --blank 0 2>/dev/null
      systemd-inhibit --what=idle:sleep:handle-lid-switch --why=caffeinate -- "$@"
    } always {
      [[ -t 1 ]] && setterm --blank 1 2>/dev/null
      :
    }
  }
fi

# herdr
if (( $+commands[herdr] )); then
  alias h='herdr'
  alias hs='herdr status'
  alias hm='herdr machine'
  alias hw='herdr worktree'
  source <(herdr completion zsh)
fi