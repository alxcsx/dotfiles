# shellcheck shell=bash
# Loaded by .zshenv via conf.d/env (symlinked by link_shell_module).
# --- Rust (.cargo, .rustup) ---
export CARGO_HOME="$XDG_DATA_HOME/cargo"
export RUSTUP_HOME="$XDG_DATA_HOME/rustup"
export PATH="$CARGO_HOME/bin:$PATH"

# --- Elixir / Erlang (.hex) ---
export HEX_HOME="$XDG_DATA_HOME/hex"
export MIX_HOME="$XDG_DATA_HOME/mix"
export ERL_AFLAGS="-kernel shell_history enabled -kernel shell_history_file_bytes 1024000"
