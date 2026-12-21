// Context-size reminders and session notes, shared with claude (bin/agent-context).
// Reminders only: any failure is ignored.
// @ts-nocheck
import { runJsonCli } from "../../lib/agent-cli.ts";

export default function (pi) {
  pi.on("agent_end", async (_event, ctx) => {
    if (ctx.agent?.kind !== "main") return;
    const { systemMessage } = await ask("Stop", ctx);
    if (systemMessage) ctx.ui.notify(systemMessage, "warning");
  });

  pi.on("before_agent_start", async (event, ctx) => {
    if (ctx.agent?.kind !== "main" || event.reason === "revive") return;
    const content = (await ask("UserPromptSubmit", ctx)).hookSpecificOutput?.additionalContext;
    if (content) return { message: { customType: "agent-context", content, display: true } };
  });
}

async function ask(name, ctx) {
  try {
    const { out } = await runJsonCli("agent-context", [], {
      hook_event_name: name,
      session_id: ctx.sessionManager?.getSessionId?.() ?? `omp-${process.pid}`,
      tokens: ctx.getContextUsage?.()?.tokens ?? 0,
      cwd: ctx.cwd,
    }, "ignore");
    return JSON.parse(out);
  } catch {
    return {};
  }
}
