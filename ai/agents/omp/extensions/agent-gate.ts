// Send omp tool calls through the shared permission policy (bin/agent-gate).
// A tool_call handler that throws blocks the call, so failures fail closed.
// @ts-nocheck
import { homedir } from "node:os";
import { basename, resolve as resolvePath } from "node:path";
import { callGate, runJsonCli } from "../../lib/agent-cli.ts";

export default function (pi) {
  const work = trackWork(pi);
  pi.on("tool_call", async (event, ctx) => {
    const input = event.input ?? {};
    const name = event.toolName;
    const cwd = input.cwd ?? ctx.cwd;
    let calls;
    if (name === "bash" || name === "eval") {
      // eval runs arbitrary code, so it gets the same checks as a shell command.
      calls = [{ tool_name: "bash", tool_input: { command: String(input.command ?? input.code ?? JSON.stringify(input)) } }];
    } else if (/write|edit/.test(name)) {
      const paths = targets(input);
      if (!paths.length && process.env.ASK_WORKSPACE)
        return { block: true, reason: `agent-gate: cannot determine the files '${name}' would change` };
      calls = [];
      for (const raw of paths) {
        if (raw.startsWith("agent://")) {
          if (!isValidAgentUri(raw))
            return { block: true, reason: `agent-gate: invalid agent:// URI '${raw}'` };
          // Harness-internal sub-agent artifact URI; never escalate to orchestrator.
          continue;
        }
        const resolved = raw.startsWith("~") || raw.startsWith("$HOME") || raw.startsWith("${HOME}")
          ? raw
          : resolvePath(cwd, raw);
        calls.push({ tool_name: name, tool_input: { path: resolved } });
      }
    } else {
      calls = [{ tool_name: name, tool_input: input }];
    }
    for (const call of calls) {
      const decision = await callGate("omp", { ...call, cwd });
      if (decision?.permissionWait === true) work.permissionWait();
      if (decision?.permissionDecision === "deny") {
        let reason = decision.permissionDecisionReason ?? "Blocked by agent-gate";
        const specFiles = (process.env.ASK_SPEC_FILES ?? "").split("\n").filter(Boolean);
        if (/write|edit/.test(name) && specFiles.length && !reason.includes("Allowed:"))
          reason += ` (Allowed: ${specFiles.join(", ")})`;
        return { block: true, reason };
      }
    }
  });

  checkInWhileWorking(pi);
  trackMilestones(pi);
  reportFailure(pi);

  // Delegated panes report back by themselves when their turn ends.
  pi.on("session_stop", async (event, ctx) => {
    if (failurePacket(event.last_assistant_message)) return; // see reportFailure
    const content = event.last_assistant_message?.content;
    const text = Array.isArray(content) ? content.filter(b => b.type === "text").map(b => b.text).join("\n") : content;
    const result = await callGate("omp", { last_assistant_message: text || "finished", tokens: tokensUsed(ctx), work: work.snapshot() }, "stop");
    if (result?.decision === "block") return { decision: "block", reason: result.reason };
  });
}

// The session's own running total; ask records it with the report.
function tokensUsed(ctx) {
  const used = ctx?.sessionManager?.getUsageStatistics?.();
  return used && { input: used.input, output: used.output, cache_read: used.cacheRead, cache_write: used.cacheWrite };
}

// Counts model requests per serving model and tool work over the whole session,
// including turns after a bounce. Sent with the stop payload as `work`.
function trackWork(pi) {
  const stats = { requests: 0, calls: 0, failed: 0, repeated: 0, result_chars: 0, permission_waits: 0, models: {} };
  const skillsRead = kitSkillReads(process.env.ASK_KIT_SKILLS);
  if (skillsRead) stats.skills = {};
  const seen = new Set();
  pi.on("before_provider_request", () => { stats.requests++; });
  // The finished message names the model that answered, also after a fallback at the provider.
  pi.on("message_end", (event, ctx) => {
    const message = event?.message;
    if (message?.role !== "assistant" || !message.model || message.stopReason === "error") return;
    const id = message.provider ? `${message.provider}/${message.model}` : message.model;
    stats.models[id] = (stats.models[id] ?? 0) + 1;
    // What the prompt weighed: rules, tools and task on the first request, everything at the peak.
    const { input = 0, cacheRead = 0, cacheWrite = 0 } = message.usage ?? {};
    const context = input + cacheRead + cacheWrite;
    if (!context || ctx?.agent?.kind === "sub") return;
    stats.context_first ??= context;
    stats.context_peak = Math.max(stats.context_peak ?? 0, context);
  });
  pi.on("tool_result", (event, ctx) => {
    for (const id of skillsRead?.(event?.toolName, event?.input, ctx?.cwd) ?? [])
      stats.skills[id] = (stats.skills[id] ?? 0) + resultChars(event?.content);
    stats.calls++;
    if (event?.isError) stats.failed++;
    const key = `${event?.toolName ?? ""}\u0000${stableStringify(event?.input)}`;
    if (seen.has(key)) stats.repeated++;
    seen.add(key);
    stats.result_chars += resultChars(event?.content);
  });
  return {
    permissionWait() { stats.permission_waits++; },
    snapshot() { return { ...stats, models: { ...stats.models }, ...(stats.skills && { skills: { ...stats.skills } }) }; },
  };
}

// Which of the run's kit skills (ASK_KIT_SKILLS: {id: {dir, name}}) a tool call reads:
// a `skill://name/...` URI, or a file below the skill's folder. Undefined without kits,
// so that "unknown" and "none read" stay apart. Shared with the opencode plugin.
export function kitSkillReads(index) {
  let skills;
  try {
    skills = Object.entries(JSON.parse(index)).map(([id, { dir, name }]) => ({ id, dir, names: [name, basename(dir)] }));
  } catch {
    return undefined;
  }
  return (tool, input, cwd) => {
    if (!input || typeof input !== "object") return [];
    const shell = /bash|shell|command|eval/i.test(tool);
    if (!shell && !/read|view|grep|search|skill/i.test(tool)) return [];
    const texts = Object.entries(input)
      .filter(([, value]) => typeof value === "string")
      .map(([key, value]) => {
        const text = value.replace(/(^|[\s"'=])~\//g, `$1${homedir()}/`);
        return /path/i.test(key) && !text.includes("://") ? resolvePath(cwd ?? process.cwd(), text) : text;
      });
    if (shell && !texts.some(text => /(?:^|[\s;|&(])(?:cat|head|tail|sed|awk|rg|grep|less|bat)\s/.test(text))) return [];
    return skills
      .filter(({ dir, names }) => texts.some(text => {
        if (text.includes(`${dir}/`) || text === dir) return true;
        const [first, second] = (/skill:\/\/([^\s"'`]+)/.exec(text)?.[1] ?? "").split("/").map(part => part.split(":")[0]);
        return names.includes(first) || names.includes(`${first}/${second}`);
      }))
      .map(skill => skill.id);
  };
}

function stableStringify(value) {
  try {
    if (value === null || typeof value !== "object") return JSON.stringify(value);
    if (Array.isArray(value)) return `[${value.map(stableStringify).join(",")}]`;
    return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${stableStringify(value[key])}`).join(",")}}`;
  } catch {
    return String(value);
  }
}

function resultChars(content) {
  if (typeof content === "string") return content.length;
  if (!Array.isArray(content)) return 0;
  let chars = 0;
  for (const block of content) {
    if (typeof block === "string") chars += block.length;
    else if (block && typeof block.text === "string") chars += block.text.length;
  }
  return chars;
}

// A long delegated run asks its orchestrator for guidance instead of being cut off.
function checkInWhileWorking(pi) {
  const every = Number(process.env.ASK_CHECKIN_MINUTES ?? 0);
  if (!process.env.ASK_PARENT || !(every > 0)) return;
  let timer, minutes = 0, calls = 0, last = "none";
  const stop = () => clearInterval(timer);
  pi.on("agent_start", (_event, ctx) => {
    if (ctx.agent?.kind !== "main") return;
    stop();
    minutes = calls = 0;
    timer = setInterval(() => {
      minutes += every;
      const note = `${calls} tool calls so far; last: ${last}.`;
      runJsonCli("ask", ["--checkin"], { minutes, note }, "ignore").catch(() => {});
    }, every * 60_000);
    timer.unref?.();
  });
  pi.on("tool_call", (event, ctx) => {
    if (ctx.agent?.kind !== "main") return;
    calls++;
    const { command, path, file_path } = event.input ?? {};
    last = `${event.toolName} ${String(command ?? path ?? file_path ?? "").slice(0, 160)}`.trim();
  });
  pi.on("agent_end", stop);
  pi.on("session_shutdown", stop);
}

// A model error, or the --max-time limit, ends the run without a report: tell `ask`.
function reportFailure(pi) {
  if (!process.env.ASK_PARENT) return;
  pi.on("agent_end", async (event, ctx) => {
    // A retry or model fallback ends with willContinue; only the last end counts.
    if (ctx.agent?.kind !== "main" || event.willContinue) return;
    const packet = failurePacket(event.messages?.findLast(message => message.role === "assistant"));
    if (packet) await runJsonCli("ask", ["--failure"], packet, "ignore").catch(() => {});
  });
}

function failurePacket({ stopReason, errorMessage, errorStatus } = {}) {
  if (stopReason === "error") return { name: "", status: errorStatus, message: errorMessage };
  if (process.argv.includes("--max-time") && (stopReason === "aborted" || stopReason === "toolUse"))
    return { kind: "deadline", message: "stopped at the --max-time limit" };
}

// Journal the native todo list as progress, with the tool calls and errors since
// the last change, and every subagent the child ran. Nothing here is asked of the model.
function trackMilestones(pi) {
  if (!process.env.ASK_PARENT) return;
  const send = packet => runJsonCli("ask", ["--checkin"], packet, "ignore").catch(() => {});
  let calls = 0, errors = 0, last = "";
  const subs = new Map();
  const sub = ctx => {
    const { id, name } = ctx.agent;
    if (!subs.has(id)) subs.set(id, { id, agent: name, started: Date.now(), calls: 0, errors: 0 });
    return subs.get(id);
  };
  pi.on("agent_start", (_event, ctx) => {
    if (ctx.agent?.kind === "sub") sub(ctx);
  });
  pi.on("tool_result", async (event, ctx) => {
    if (ctx.agent?.kind === "sub") {
      const s = sub(ctx);
      s.calls++;
      if (event.isError) s.errors++;
      return;
    }
    if (event.toolName !== "todo") {
      calls++;
      if (event.isError) errors++;
      return;
    }
    const phases = event.details?.phases;
    const state = JSON.stringify(phases);
    if (event.isError || !phases?.length || state === last) return;
    last = state;
    // The session total so far: `ask --why` splits it between the phases.
    const packet = { phases, calls, errors, tokens: tokensUsed(ctx) };
    calls = errors = 0;
    await send(packet);
  });
  pi.on("agent_end", async (event, ctx) => {
    // A retry or model fallback ends with willContinue; only the last end counts.
    if (ctx.agent?.kind !== "sub" || event.willContinue) return;
    const { started, calls, errors, ...rest } = sub(ctx);
    subs.delete(ctx.agent.id);
    const seconds = Math.round((Date.now() - started) / 1000);
    await send({ subagent: { ...rest, model: ctx.model?.id ?? "", seconds }, calls, errors });
  });
}

// File targets of a write/edit call: explicit path, or hashline/patch headers.
function targets(input) {
  const found = new Set();
  for (const key of ["path", "file_path"]) if (typeof input[key] === "string") found.add(input[key]);
  for (const value of Object.values(input)) {
    if (typeof value !== "string") continue;
    for (const m of value.matchAll(/^\[([^\]\n#]+)#[0-9A-Fa-f]+\]/gm)) found.add(m[1]);
    for (const m of value.matchAll(/^\*\*\* (?:Add File|Update File|Delete File|Move to): (.+)$/gm)) found.add(m[1]);
  }
  return [...found];
}

const AGENT_URI_RE = /^agent:\/\/[A-Za-z0-9._:/-]+$/;
function isValidAgentUri(p) {
  return AGENT_URI_RE.test(p) && !p.includes("..");
}
