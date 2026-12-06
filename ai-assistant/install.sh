#!/usr/bin/env bash
# Optional Linux server module: local models and Hermes fleet tooling.

assert is_os linux -- "Not on Linux" "The ai-assistant module requires Linux and systemd user services"

ASSISTANT_BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
ASSISTANT_UNITS="$HOME/.config/systemd/user"

LOCAL_AI_DIR="$(cd "$(dirname "$MODULE_DIR")/local-ai" && pwd)"
if [ -f "$LOCAL_AI_DIR/install.sh" ]; then
  MODULE_DIR="$LOCAL_AI_DIR" source "$LOCAL_AI_DIR/install.sh"
fi
link_files "$MODULE_DIR/laya" "$ASSISTANT_BIN_DIR" laya-mcp-server
link_files "$MODULE_DIR/laya" "$ASSISTANT_UNITS" laya-serve.service

hermes_tools=(fleet-apply.sh fleet-check.py fleet-travel.sh guard-private-egress.py
  k fleet-notify.sh fleet-tg-send.py kanban-guards.sh capability-check
  deck-check.py deck-to-pptx.py docs-snapshot.sh
  egress-proxy.py file-drop.py llm-bench.py
  svc tg-approve.py)
link_files "$MODULE_DIR/hermes" "$ASSISTANT_BIN_DIR" "${hermes_tools[@]}"
for unit in "$MODULE_DIR"/hermes/*.service "$MODULE_DIR"/hermes/*.timer; do
  link_file "$unit" "$ASSISTANT_UNITS/$(basename "$unit")"
done
systemd_reload --user
