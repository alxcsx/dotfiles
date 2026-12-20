// Route OpenCode tool calls and session idle events through bin/agent-gate.
// @ts-nocheck
import { spawn } from "node:child_process";
import { resolve as resolvePath } from "node:path";

function gate(payload, event = "pre") {
  return new Promise((resolve, reject) => {
    const child = spawn("agent-gate", ["--client", "opencode", "--event", event], {
      stdio: ["pipe", "pipe", "inherit"],
    });
    let out = "";
    child.stdout.on("data", (d) => (out += d));
    child.on("error", reject);
    child.on("close", (code) => {
      if (code !== 0) return reject(new Error(`agent-gate exited ${code}`));
      resolve(out.trim() ? JSON.parse(out).hookSpecificOutput : undefined);
    });
    child.stdin.end(JSON.stringify(payload));
  });
}

export const AgentGatePlugin = async ({ client, directory }) => {
  return {
    "tool.execute.before": async (input, output) => {
      const name = String(input?.tool ?? "");
      const args = output?.args ?? {};
      const cwd = String(args.cwd || directory || process.cwd());
      let payload;
      if (name === "bash" || name === "shell") {
        payload = { tool_name: "bash", tool_input: { command: String(args.command ?? "") }, cwd };
      } else {
        const rawPath = args.filePath ?? args.file_path ?? args.path;
        const toolInput =
          typeof rawPath === "string" && rawPath
            ? { ...args, path: rawPath.startsWith("~") ? rawPath : resolvePath(cwd, rawPath) }
            : args;
        payload = { tool_name: name, tool_input: toolInput, cwd };
      }
      const decision = await gate(payload, "pre");
      if (decision?.permissionDecision === "deny") {
        throw new Error(decision.permissionDecisionReason ?? "Blocked by agent-gate");
      }
    },
    event: async ({ event }) => {
      if (event?.type !== "session.idle" || !process.env.ASK_PARENT) return;
      const path = { id: event.properties.sessionID };
      const { data: session } = await client.session.get({ path, throwOnError: true });
      if (session.parentID) return;

      const { data: messages } = await client.session.messages({ path, query: { limit: 10 }, throwOnError: true });
      for (let i = messages.length - 1; i >= 0; i--) {
        const { info, parts } = messages[i];
        if (info.role === "user") break;
        if (info.role !== "assistant" || info.error || !info.time.completed) continue;
        const text = parts
          .filter((part) => part.type === "text" && !part.synthetic && !part.ignored)
          .map((part) => part.text)
          .join("\n")
          .trim();
        if (text) {
          await gate({ last_assistant_message: text }, "stop");
          break;
        }
      }
    },
  };
};
