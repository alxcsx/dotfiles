// Send omp tool calls through the shared permission policy (bin/agent-gate).
// A tool_call handler that throws blocks the call, so failures fail closed.
// @ts-nocheck
import { spawn } from "node:child_process";
import { resolve as resolvePath } from "node:path";

const AGENT_URI_RE = /^agent:\/\/[A-Za-z0-9._:/-]+$/;
function isValidAgentUri(p) {
  return AGENT_URI_RE.test(p) && !p.includes("..");
}

function gate(payload, event = "pre") {
  return new Promise((resolve, reject) => {
    const child = spawn("agent-gate", ["--client", "omp", "--event", event], {
      stdio: ["pipe", "pipe", "inherit"],
    });
    let out = "";
    child.stdout.on("data", d => (out += d));
    child.on("error", reject);
    child.on("close", code => {
      if (code !== 0) return reject(new Error(`agent-gate exited ${code}`));
      resolve(out.trim() ? JSON.parse(out).hookSpecificOutput : undefined);
    });
    child.stdin.end(JSON.stringify(payload));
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
      const decision = await gate({ ...call, cwd });
      if (decision?.permissionDecision === "deny") {
        let reason = decision.permissionDecisionReason ?? "Blocked by agent-gate";
        const specFiles = (process.env.ASK_SPEC_FILES ?? "").split("\n").filter(Boolean);
        if (/write|edit/.test(name) && specFiles.length && !reason.includes("Allowed:"))
          reason += ` (Allowed: ${specFiles.join(", ")})`;
        return { block: true, reason };
      }
    }
  });

  // Delegated panes report back by themselves when their turn ends.
  pi.on("session_stop", async event => {
    const content = event.last_assistant_message?.content;
    const text = Array.isArray(content) ? content.filter(b => b.type === "text").map(b => b.text).join("\n") : content;
    await gate({ last_assistant_message: text || "finished" }, "stop");
  });
}
