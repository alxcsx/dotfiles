#!/usr/bin/env bash

BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"

echo "Launching llama.cpp dynamic router..."
echo "Config Path:  ${BASE_DIR}/models-preset.ini"

exec python3 "${SCRIPT_DIR}/llama-proxy.py" 127.0.0.1 58000 58001 -- \
  llama-server \
  --models-preset "${BASE_DIR}/models-preset.ini" \
  --host 127.0.0.1 \
  --port 58001 \
  --models-max 1
