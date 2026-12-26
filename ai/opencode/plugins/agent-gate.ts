// Route OpenCode tool calls and session idle events through bin/agent-gate.
// @ts-nocheck
import { resolve as resolvePath } from "node:path";
import { callGate, runJsonCli } from "../../lib/agent-cli.ts";

export const AgentGatePlugin = async ({ client, directory }) => {
  const failed = new Set();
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
      const decision = await callGate("opencode", payload);
      if (decision?.permissionDecision === "deny") {
        throw new Error(decision.permissionDecisionReason ?? "Blocked by agent-gate");
      }
    },
    event: async ({ event }) => {
      if (process.env.ASK_PARENT) await reportFailure(client, event, failed);
      if (event?.type !== "session.idle" || !process.env.ASK_PARENT) return;
      // A failed turn was reported as such; the next one may report again.
      if (failed.delete(event.properties.sessionID)) return;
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
          await callGate("opencode", { last_assistant_message: text }, "stop");
          break;
        }
      }
    },
  };
};

// A delegated child tells `ask` about a model error; `ask` decides what happens next.
// opencode retries quota and outage errors forever, so a long retry counts as one.
async function reportFailure(client, event, failed) {
  const { sessionID, error, status } = event?.properties ?? {};
  let packet;
  if (event?.type === "session.error" && error && error.name !== "MessageAbortedError") {
    const { message, statusCode, responseHeaders, responseBody } = error.data ?? {};
    packet = {
      name: error.name,
      status: statusCode,
      message: [message, responseBody?.slice(0, 500)].filter(Boolean).join(" "),
      retry_after: responseHeaders?.["retry-after"],
    };
  } else if (event?.type === "session.status" && status?.type === "retry") {
    const wait = status.next - Date.now();
    if (status.attempt < 3 && wait < 120_000 && !/free usage|quota|usage limit/i.test(status.message)) return;
    packet = { name: "retry", message: status.message, ...(wait > 120_000 && { reset: status.next / 1000 }) };
  }
  if (!packet || failed.has(sessionID)) return;
  failed.add(sessionID);
  if (sessionID) {
    const { data: session } = await client.session.get({ path: { id: sessionID }, throwOnError: true });
    if (session.parentID) return;
    // The replacement must not share the tree with a child that is still retrying.
    if (packet.name === "retry") await client.session.abort({ path: { id: sessionID } });
  }
  await runJsonCli("ask", ["--failure"], packet, "ignore");
}
