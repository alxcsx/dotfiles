#!/usr/bin/env bash

if false; then
  source "../dot.sh"
fi

assert is_os linux -- \
  "Not on Linux" \
  "This module only works on Linux"

require_pkgs tailscale openssh
