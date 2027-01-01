# shellcheck shell=bash
# Loaded by .zshenv via conf.d/env (symlinked by link_shell_module).
# --- Node (.npm) ---
export NPM_CONFIG_USERCONFIG="$XDG_CONFIG_HOME/npm/npmrc"
export NPM_CONFIG_CACHE="$XDG_CACHE_HOME/npm"
export NPM_CONFIG_PREFIX="$HOME/.local"
export NODE_REPL_HISTORY="$XDG_DATA_HOME/node_repl_history"
export PNPM_HOME="$XDG_DATA_HOME/pnpm"
export BUN_INSTALL="$XDG_DATA_HOME/bun"

# --- NVIDIA / CUDA ---
export __GL_SHADER_DISK_CACHE_PATH="$XDG_CACHE_HOME/nv"
export CUDA_CACHE_PATH="$XDG_CACHE_HOME/nv"

# --- MISC LANGUAGES
export PYTHONUSERBASE="$XDG_DATA_HOME/python"
export GOPATH="$XDG_DATA_HOME/go"
# --- Other Tools ---
export UV_PYTHON_PREFERENCE="system"
export AWS_SHARED_CREDENTIALS_FILE="$XDG_CONFIG_HOME/aws/credentials"
export AWS_CONFIG_FILE="$XDG_CONFIG_HOME/aws/config"
# --- Containers --
export MACHINE_STORAGE_PATH="$XDG_DATA_HOME/containers/podman/machine"
export DOCKER_CONFIG="$XDG_CONFIG_HOME/docker"

if [ "$(uname -s)" = "Darwin" ]; then
  export DOCKER_HOST="unix://$HOME/.local/share/containers/podman/machine/podman-machine-default/podman.sock"
else
  export DOCKER_HOST="unix://$XDG_RUNTIME_DIR/podman/podman.sock"
fi
