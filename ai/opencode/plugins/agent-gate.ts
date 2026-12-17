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

export const AgentGatePlugin = async ({ directory }) => {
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
      if (event?.type === "session.idle") {
        await gate({ last_assistant_message: "finished" }, "stop");
      }
    },
  };
};
