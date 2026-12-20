#!/usr/bin/env bash
# name:		local-ai.requirements.sh
# desc:		requirements for local-ai module (llama.cpp router + model puller)

if false; then
  source "../dot.sh"
fi

use_mise
export UV_PYTHON_PREFERENCE="${UV_PYTHON_PREFERENCE:-system}"

require_pkgs jq curl arch:llama.cpp macos:llama.cpp

uv_tool_step huggingface-hub
