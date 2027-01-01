// Route OpenCode (v2) tool calls, final replies and model errors through bin/agent-gate and `ask`.
// @ts-nocheck
import { homedir } from "node:os";
import { resolve as resolvePath } from "node:path";
import { callGate, runJsonCli } from "../../lib/agent-cli.ts";
import { kitSkillReads } from "../../omp/extensions/agent-gate.ts";

export default {
  id: "agent-gate",
  setup: async (ctx) => {
    const directory = ctx.location.directory;
    // A rejected execute.before hook blocks that call, so a broken gate denies too.
    await ctx.tool.hook("execute.before", async ({ tool, input }) => {
      // Code Mode programs write files (Bun.write) without passing through this hook.
      if (tool === "execute" && process.env.ASK_PARENT) {
        throw new Error("execute is off for delegated children; call the other tools directly.");
      }
      // Nobody watches a child's terminal, so its question would wait forever.
      if (tool === "question" && process.env.ASK_PARENT) {
        throw new Error("Nobody can answer here: choose a sensible default, or end with the question as your reply.");
      }
      const decision = await callGate("opencode", gatePayload(tool, input, directory));
      if (decision?.permissionDecision === "deny") {
        throw new Error(decision.permissionDecisionReason ?? "Blocked by agent-gate");
      }
    });
    if (!process.env.ASK_PARENT) return;

    // Runs only after a successful turn; failed ones arrive as session.execution.failed.
    await ctx.session.hook("experimental.idle", (event) => logged(() => reportReply(ctx, event)));
    await ctx.session.hook("retry", stopHopelessRetry);
    const events = new AbortController();
    logged(() => reportFailures(ctx, events.signal));
    return () => events.abort();
  },
};

function gatePayload(tool, input, directory) {
  const args = input && typeof input === "object" ? input : {};
  const cwd = resolvePath(directory, String(args.workdir || ".").replace(/^~(?=\/|$)/, homedir()));
  if (tool === "shell") {
    return { tool_name: "bash", tool_input: { command: String(args.command ?? "") }, cwd };
  }
  const toolInput = { ...args };
  if (typeof args.path === "string" && args.path && !args.path.startsWith("~")) {
    toolInput.path = resolvePath(cwd, args.path);
  }
  if (args.patchText !== undefined) toolInput.patch = String(args.patchText);
  return { tool_name: tool, tool_input: toolInput, cwd };
}

async function reportReply(ctx, { sessionID, background }) {
  // Its own background work wakes the session again, and this hook with it.
  if (background.some((job) => job.sessionID === sessionID)) return;
  if (await isSubagent(ctx, sessionID)) return;
  const messages = await ctx.session.context({ sessionID });
  const text = lastReply(messages);
  // Without a text the gate reports a plain "finished", so the parent never waits in vain.
  const skills = skillChars(messages, ctx.location.directory);
  const payload = { ...(text && { last_assistant_message: text }), tokens: tokensUsed(messages), ...(skills && { work: { skills } }) };
  const result = await callGate("opencode", payload, "stop");
  if (result?.decision === "block" && result.reason) {
    await ctx.session.prompt({ sessionID, text: result.reason });
  }
}

// Characters read per kit skill; undefined without kits.
function skillChars(messages, directory) {
  const reads = kitSkillReads(process.env.ASK_KIT_SKILLS);
  if (!reads) return undefined;
  const found = {};
  for (const message of messages) {
    if (message.type !== "assistant") continue;
    for (const part of message.content ?? []) {
      if (part.type !== "tool") continue;
      const content = Array.isArray(part.state?.content) ? part.state.content : [];
      const chars = content.reduce((sum, item) => sum + (item?.text?.length ?? 0), 0);
      for (const id of reads(part.name, part.state?.input, directory)) found[id] = (found[id] ?? 0) + chars;
    }
  }
  return found;
}

function tokensUsed(messages) {
  const total = { input: 0, output: 0, cache_read: 0, cache_write: 0 };
  for (const { tokens } of messages) {
    total.input += tokens?.input ?? 0;
    total.output += (tokens?.output ?? 0) + (tokens?.reasoning ?? 0);
    total.cache_read += tokens?.cache?.read ?? 0;
    total.cache_write += tokens?.cache?.write ?? 0;
  }
  return total;
}

function lastReply(messages) {
  for (const message of messages.toReversed()) {
    if (message.type === "user") return;
    if (message.type !== "assistant" || message.error) continue;
    const text = message.content
      .filter((part) => part.type === "text")
      .map((part) => part.text)
      .join("\n")
      .trim();
    if (text) return text;
  }
}

// opencode retries quota and outage errors for very long; fail the turn so `ask` can move the task.
function stopHopelessRetry(event) {
  const { decision, attempt, error } = event;
  if (!decision.retry) return;
  const quota = /free usage|quota|usage limit/i.test(error.message);
  if (attempt >= 3 || decision.delay >= 120_000 || quota) event.decision = { retry: false };
}

async function reportFailures(ctx, signal) {
  for await (const event of ctx.event.subscribe({ types: ["session.execution.failed"], signal })) {
    const { sessionID, error } = event.data;
    await logged(async () => {
      if (await isSubagent(ctx, sessionID)) return;
      const packet = {
        name: error.type,
        status: error.status,
        message: [error.message, error.response?.body.slice(0, 500)].filter(Boolean).join(" "),
        retry_after: error.retryAfterMs && error.retryAfterMs / 1000,
      };
      await runJsonCli("ask", ["--failure"], packet, "ignore");
    });
  }
}

async function isSubagent(ctx, sessionID) {
  return Boolean((await ctx.session.get({ sessionID })).parentID);
}

// A rejected session hook would crash the turn it only observes.
async function logged(work) {
  try {
    await work();
  } catch (error) {
    if (error?.name !== "AbortError") console.error("agent-gate:", error);
  }
}
