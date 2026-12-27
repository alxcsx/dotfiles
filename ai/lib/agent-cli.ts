import { spawn } from "node:child_process";
import { once } from "node:events";
import { text } from "node:stream/consumers";

export async function callGate(
  client: "omp" | "opencode",
  payload: unknown,
  event = "pre",
) {
  const { code, out } = await runJsonCli(
    "agent-gate",
    ["--client", client, "--event", event],
    payload,
    "inherit",
  );
  if (code !== 0) throw new Error(`agent-gate exited ${code}`);
  if (!out.trim()) return undefined;
  const parsed = JSON.parse(out);
  return parsed.hookSpecificOutput ?? parsed;
}

export async function runJsonCli(
  command: string,
  args: string[],
  payload: unknown,
  stderr: "inherit" | "ignore",
): Promise<{ code: number | null; out: string }> {
  const input = JSON.stringify(payload);
  const child = spawn(command, args, { stdio: ["pipe", "pipe", stderr] });
  // A child can close its stdin before it has consumed the whole payload.
  child.stdin.on("error", () => {}).end(input);
  const [[code], out] = await Promise.all([
    once(child, "close"),
    text(child.stdout),
  ]);
  return { code, out };
}
