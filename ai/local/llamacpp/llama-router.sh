#!/bin/sh
case $0 in */*) base=${0%/*} ;; *) base=. ;; esac
printf 'Launching llama.cpp dynamic router...\nConfig Path:  %s\n' "$base/models-preset.ini"
exec "$base/llama-proxy.ts" --keys "$base/api-keys" -- llama-server \
  --models-preset "$base/models-preset.ini" --host 127.0.0.1 \
  --port 58001 --models-max 1
