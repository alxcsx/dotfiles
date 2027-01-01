# shellcheck shell=bash
# Loaded by .zshenv via conf.d/env (symlinked by link_shell_module).
# --- .NET (.dotnet) ---
export DOTNET_CLI_TELEMETRY_OPTOUT=1
export DOTNET_NOLOGO=1
export DOTNET_CLI_HOME="$XDG_DATA_HOME/dotnet"
export PATH="$DOTNET_CLI_HOME/.dotnet/tools:$PATH"
