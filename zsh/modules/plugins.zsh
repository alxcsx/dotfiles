#!/bin/zsh
ZPLUGINDIR="${ZDOTDIR:-$HOME/.config/zsh}/plugins"

zplugin-update(){
	local dir
	for dir in "$ZPLUGINDIR"/*(N/); do
		echo "Updating plugin ${dir:t}..."
		git -C "$dir" pull --ff-only
	done
}

() {
	local plugin entry
	for plugin in zsh-autosuggestions zsh-history-substring-search fast-syntax-highlighting; do
		entry="$ZPLUGINDIR/$plugin/$plugin.plugin.zsh"
		[[ ! -f $entry || ! -r $entry ]] || source "$entry"
	done
}
