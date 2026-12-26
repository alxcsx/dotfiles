// Send omp tool calls through the shared permission policy (bin/agent-gate).
// A tool_call handler that throws blocks the call, so failures fail closed.
// @ts-nocheck
import { resolve as resolvePath } from "node:path";
import { callGate, runJsonCli } from "../../lib/agent-cli.ts";

export default function (pi) {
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

  // Delegated panes report back by themselves when their turn ends.
  pi.on("session_stop", async event => {
    const content = event.last_assistant_message?.content;
    const text = Array.isArray(content) ? content.filter(b => b.type === "text").map(b => b.text).join("\n") : content;
    await callGate("omp", { last_assistant_message: text || "finished" }, "stop");
  });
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
