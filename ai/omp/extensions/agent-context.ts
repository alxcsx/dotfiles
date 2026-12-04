// Context-size reminders and session notes, shared with claude (bin/agent-context).
// Reminders only: any failure is ignored.
// @ts-nocheck
import { spawn } from "node:child_process";

function ask(name, ctx) {
  return new Promise(resolve => {
    const child = spawn("agent-context", [], { stdio: ["pipe", "pipe", "ignore"] });
    let out = "";
    child.stdout.on("data", d => (out += d));
    child.on("error", () => resolve({}));
    child.on("close", () => {
      try {
        resolve(JSON.parse(out));
      } catch {
        resolve({});
      }
    });
    child.stdin.on("error", () => {});
    child.stdin.end(
      JSON.stringify({
        hook_event_name: name,
        session_id: ctx.sessionManager?.getSessionId?.() ?? `omp-${process.pid}`,
        tokens: ctx.getContextUsage?.()?.tokens ?? 0,
        cwd: ctx.cwd,
      }),
    );
  });
}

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
