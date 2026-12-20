#!/bin/bash
# name:		ai.requirements.sh
# desc:		requirements for ai module
# author:	Alex Candido <github:alxcsx>

if false; then
  source "../dot.sh"
fi

use_mise
export UV_PYTHON_PREFERENCE="${UV_PYTHON_PREFERENCE:-system}"

# Node and uv come from the dev module (mise), activated on PATH by use_mise.
# node merges the agent settings files; npx runs the MCP servers.

# --- Claude Code and configuration managers ---
require_pkgs \
  arch:aur:claude-code \
  macos:cask:claude-code \
  arch:aur:cc-switch \
  macos:cask:cc-switch

# --- Tools agents lean on: structural search, data/SQL, diffs, benchmarks ---
# Prebuilt binaries via mise/uv: Homebrew has no bottles for most of these on
# older macOS and would compile rust + llvm from source.
# difftastic and duckdb come straight from GitHub releases: mise's default
# (aqua) entries don't match their current macOS arm64 asset names.
mise_install_step ast-grep latest
mise_install_step hyperfine latest
mise_install_step yq latest
mise_install_step github:Wilfred/difftastic latest
mise_install_step github:duckdb/duckdb latest
mise_install_step github:boyter/scc latest

for tool in pgcli sqlfluff check-jsonschema; do
  uv_tool_step "$tool"
done

require_pkgs jq arch:bubblewrap arch:chromium

# GDScript formatter/linter (gdformat, gdlint) for Godot 4 projects.
uv_tool_step "gdtoolkit==4.*"
