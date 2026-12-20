# Bail out early for Emacs TRAMP / dumb terminals so fancy prompts don't hang it.
[[ $TERM == "dumb" ]] && unsetopt zle && PS1='$ ' && return

# ---- HISTORY
HISTFILE="$XDG_STATE_HOME/zsh/history"
HISTSIZE=10000
SAVEHIST=10000

setopt SHARE_HISTORY
setopt HIST_IGNORE_DUPS
setopt HIST_IGNORE_SPACE
setopt HIST_EXPIRE_DUPS_FIRST
setopt HIST_FIND_NO_DUPS

# ---- SHELL

setopt AUTOCD
setopt NOBEEP
setopt NUMERIC_GLOB_SORT

# --- ZOXIDE
eval "$(zoxide init zsh)"

# --- AUTOCOMPLETE

autoload -Uz compinit
compinit -d "$XDG_CACHE_HOME/zsh/zcompdump"

zstyle ':completion:*' menu select
zstyle ':completion:*' matcher-list 'm:{a-z}={A-Za-z}'

# --- GPG
export GPG_TTY=$TTY

# --- FZF
source <(fzf --zsh)


# --- MODULES

source "$ZDOTDIR/modules/fzf.zsh"
source "$ZDOTDIR/modules/aliases.zsh"
source "$ZDOTDIR/modules/bindings.zsh"
source "$ZDOTDIR/modules/plugins.zsh"
source "$ZDOTDIR/modules/prompt.zsh"

# --- INSTALLED MODULES (per-machine; symlinks created by link_shell_module)
for _f in "$ZDOTDIR"/conf.d/rc/*.zsh(N); do source "$_f"; done
unset _f

# --- SPECIAL MODULES
# changes that aren't tracked in git
[ -f "$ZDOTDIR/.zshrc.local" ] && source "$ZDOTDIR/.zshrc.local"

# opencode
export PATH=/home/alexcs/.opencode/bin:$PATH
