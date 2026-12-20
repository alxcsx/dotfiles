#!/usr/bin/env bash
# Local AI module: llama.cpp dynamic router, systemd user service, and on-demand model puller.

if false; then
  source "../dot.sh"
fi

# Match dev/shell/env.zsh so huggingface-cli keeps its download cache location.
export HF_HOME="${HF_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/huggingface}"

LOCAL_AI_CONFIG_DIR="$DOT_CONFIG_DIR/llamacpp"
LOCAL_AI_MODELS_DIR="$LOCAL_AI_CONFIG_DIR/models"
LOCAL_AI_UNITS="$DOT_UNITS_DIR"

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

ensure_dir "$LOCAL_AI_MODELS_DIR" "$DOT_BIN_DIR" "$LOCAL_AI_UNITS"
ensure_btrfs_subvol "$LOCAL_AI_MODELS_DIR"

host_name="$(dot_host)"
detected_profile=$(detect_local_ai_profile)
profile="$detected_profile"
preset_dst="$LOCAL_AI_CONFIG_DIR/models-preset.ini"
if host_preset=$(host_file "$MODULE_DIR" preset.ini); then
  preset_label="$host_name"
  profile_file="$host_preset"
else
  if [ ! -f "$preset_dst" ]; then
    profile=$(ask_input "Hardware profile (gpu-16gb, gpu-8gb, cpu)" "$detected_profile")
  fi
  preset_label="$profile"
  profile_file="$MODULE_DIR/profiles/$profile.ini"
fi

update_preset() {
  cp "$preset_dst" "$preset_dst.bak-$(date +%Y%m%d%H%M%S)"
  seed_preset_from_profile "$profile_file" "$preset_dst"
}

if [ ! -f "$preset_dst" ]; then
  step --skip-if '[[ -f "$preset_dst" ]]' "Seed llama.cpp preset ($preset_label)" \
    seed_preset_from_profile "$profile_file" "$preset_dst"
else
  expected_preset="$(mktemp)"
  seed_preset_from_profile "$profile_file" "$expected_preset"
  if ! diff -q "$expected_preset" "$preset_dst" >/dev/null 2>&1; then
    printf 'Installed llama.cpp preset differs from %s:\n' "$preset_label"
    diff -u "$preset_dst" "$expected_preset" | head -40 || true
    if ask_yn "Replace installed preset with $preset_label (backup kept)?" n; then
      step --skip-if 'cmp -s "$expected_preset" "$preset_dst"' \
        "Update llama.cpp preset ($preset_label)" update_preset
      is_os linux &&
        printf 'Restart to apply: systemctl --user restart llamacpp-daemon\n'
    fi
  fi
  rm -f "$expected_preset"
fi

link_files "$MODULE_DIR/llamacpp" "$LOCAL_AI_CONFIG_DIR" llama-router.sh llama-proxy.py
# Old links into the former ai/llamacpp directory (the unit now lives in the units dir).
remove_stale_links "$LOCAL_AI_CONFIG_DIR"/{llamacpp-daemon.service,.gitignore}
link_files "$MODULE_DIR/bin" "$DOT_BIN_DIR" local-ai-pull

if is_os linux; then
  link_units "$MODULE_DIR/llamacpp" --user
fi

if host_manifest=$(host_file "$MODULE_DIR" models.manifest); then
  pull_args=(--host "$host_name")
  manifest_kind=host
  manifest_file="$host_manifest"
else
  pull_args=(--profile "$profile")
  manifest_kind=profile
  manifest_file="$MODULE_DIR/models.manifest"
fi

models_present() {
  local alias p1 p2 p3 p4 local_file
  [ -f "$manifest_file" ] || return 1
  while IFS='|' read -r alias p1 p2 p3 p4; do
    [[ -z "$alias" || "$alias" == \#* ]] && continue
    if [ "$manifest_kind" = host ]; then
      local_file="$p3"
    else
      case ",$p1," in
      *",$profile,"*) local_file="$p3" ;;
      *) continue ;;
      esac
    fi
    [ -s "$LOCAL_AI_MODELS_DIR/$local_file" ] || return 1
  done <"$manifest_file"
}

if ! models_present; then
  if ask_yn "Download models (${pull_args[*]}) now?" n; then
    "$DOT_BIN_DIR/local-ai-pull" "${pull_args[@]}"
  else
    printf 'To download models later: local-ai-pull %s\n' "${pull_args[*]}"
  fi
fi

if is_os linux && _systemd_user_bus &&
  ! (systemctl --user is-enabled --quiet llamacpp-daemon.service 2>/dev/null &&
    systemctl --user is-active --quiet llamacpp-daemon.service 2>/dev/null); then
  if ask_yn "Enable and start llamacpp-daemon.service now?" n; then
    systemd_enable --user llamacpp-daemon.service
  fi
fi

link_shell_module local-ai "$MODULE_DIR"
