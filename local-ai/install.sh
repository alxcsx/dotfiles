#!/usr/bin/env bash
# Local AI module: llama.cpp dynamic router, systemd user service, and on-demand model puller.

LOCAL_AI_CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp"
LOCAL_AI_MODELS_DIR="$LOCAL_AI_CONFIG_DIR/models"
LOCAL_AI_BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
LOCAL_AI_UNITS="$HOME/.config/systemd/user"

detect_local_ai_profile() {
  local vram_mib=0
  if command -v nvidia-smi >/dev/null 2>&1; then
    vram_mib=$(nvidia-smi --query-gpu=memory.total --format=csv,noheader,nounits 2>/dev/null |
      awk 'NR==1 {gsub(/[^0-9]/,"",$1); print $1+0}')
  fi
  if [ "${vram_mib:-0}" -ge 14000 ]; then
    echo "gpu-16gb"
  elif [ "${vram_mib:-0}" -ge 7000 ]; then
    echo "gpu-8gb"
  else
    echo "cpu"
  fi
}

seed_preset_from_profile() {
  local src="$1" dst="$2"
  sed "s|__MODELS_DIR__|$LOCAL_AI_MODELS_DIR|g" "$src" >"$dst"
}

step "Create local-ai directories" mkdir -p \
  "$LOCAL_AI_MODELS_DIR" "$LOCAL_AI_BIN_DIR" "$LOCAL_AI_UNITS"
ensure_btrfs_subvol "$LOCAL_AI_MODELS_DIR"

host_name="${HOSTNAME:-$(uname -n)}"
host_name="${host_name%%.*}"
profile=$(detect_local_ai_profile)
profile=$(ask_input "Hardware profile (gpu-16gb, gpu-8gb, cpu)" "$profile")
preset_label="$profile"
profile_file="$MODULE_DIR/profiles/$profile.ini"
if [ -f "$MODULE_DIR/hosts/${host_name}.ini" ]; then
  preset_label="$host_name"
  profile_file="$MODULE_DIR/hosts/${host_name}.ini"
fi

preset_dst="$LOCAL_AI_CONFIG_DIR/models-preset.ini"
update_preset() {
  cp "$preset_dst" "$preset_dst.bak-$(date +%Y%m%d%H%M%S)"
  seed_preset_from_profile "$profile_file" "$preset_dst"
}

if [ ! -f "$preset_dst" ]; then
  step "Seed llama.cpp preset ($preset_label)" \
    seed_preset_from_profile "$profile_file" "$preset_dst"
else
  expected_preset="$(mktemp)"
  seed_preset_from_profile "$profile_file" "$expected_preset"
  if ! diff -q "$expected_preset" "$preset_dst" >/dev/null 2>&1; then
    printf 'Installed llama.cpp preset differs from %s:\n' "$preset_label"
    diff -u "$preset_dst" "$expected_preset" | head -40 || true
    if ask_yn "Replace installed preset with $preset_label (backup kept)?" n; then
      step "Update llama.cpp preset ($preset_label)" update_preset
      is_os linux &&
        printf 'Restart to apply: systemctl --user restart llamacpp-daemon\n'
    fi
  fi
  rm -f "$expected_preset"
fi

link_files "$MODULE_DIR/llamacpp" "$LOCAL_AI_CONFIG_DIR" llama-router.sh llama-proxy.py
link_files "$MODULE_DIR/bin" "$LOCAL_AI_BIN_DIR" local-ai-pull

if is_os linux; then
  link_files "$MODULE_DIR/llamacpp" "$LOCAL_AI_UNITS" llamacpp-daemon.service
  systemd_reload --user
fi

pull_args=(--profile "$profile")
[ -f "$MODULE_DIR/hosts/${host_name}.manifest" ] && pull_args=(--host "$host_name")

if ask_yn "Download models (${pull_args[*]}) now?" n; then
  "$LOCAL_AI_BIN_DIR/local-ai-pull" "${pull_args[@]}"
else
  printf 'To download models later: local-ai-pull %s\n' "${pull_args[*]}"
fi

if is_os linux &&
  ask_yn "Enable and start llamacpp-daemon.service now?" n; then
  systemd_enable --user llamacpp-daemon.service
fi

link_shell_module local-ai "$MODULE_DIR"
