// The omp and opencode agent-gate plugins decide whether a tool call is allowed:
// these run them against real agent-gate and ask subprocess stubs in a temporary folder.
import { deepStrictEqual, equal, match, rejects } from "node:assert/strict";
import { join } from "node:path";
import ompGate, { kitSkillReads } from "../omp/extensions/agent-gate.ts";
import opencodeGate from "../opencode/plugins/agent-gate.ts";

const HOME = Deno.env.get("HOME") ?? "";
const AGENT_ENV = [
  "ASK_PARENT", "ASK_WORKSPACE", "ASK_SPEC_FILES", "ASK_SPEC_NAME", "ASK_WORKER_NAME",
  "ASK_KIT_SKILLS", "ASK_CHECKIN_MINUTES", "ASK_OUTBOX", "ASK_BASE", "ASK_AUTOALLOW",
  "ASK_READONLY", "ASK_BATCH_BASH", "ASK_BATCH_WRITE", "ASK_BATCH_STEP", "HC_TERMINAL_ID",
  "AGENT_GATE_TIMEOUT", "AGENT_GATE_HC",
];

type JsonObject = { [key: string]: unknown };
type Reply = { out?: string; code?: number };
type Call = { args: string[]; payload: JsonObject };
type Handler = (...args: unknown[]) => unknown;
type Stub = {
  reply: (name: "agent-gate" | "ask", replies: Reply[]) => void;
  calls: (name: "agent-gate" | "ask") => Call[];
};

function toolInputPath(payload: JsonObject): unknown {
  const input = payload.tool_input;
  if (typeof input === "object" && input !== null && "path" in input) return input.path;
  return undefined;
}

function fileExists(path: string) {
  try {
    Deno.statSync(path);
    return true;
  } catch {
    return false;
  }
}

function withStubs(test: (stub: Stub) => void | Promise<void>) {
  return (async () => {
    const dir = Deno.makeTempDirSync();
    const savedPath = Deno.env.get("PATH") ?? "";
    const savedEnv = new Map(AGENT_ENV.map((key) => [key, Deno.env.get(key)]));
    try {
      for (const key of AGENT_ENV) Deno.env.delete(key);
      const script = `#!/bin/sh
dir='${dir}'
name=$(basename "$0")
n=0
[ -f "$dir/$name.count" ] && n=$(cat "$dir/$name.count")
n=$((n+1))
printf '%s' "$n" > "$dir/$name.count"
printf '%s\\n' "$*" >> "$dir/$name.args"
{ cat; printf '\\n'; } >> "$dir/$name.stdin"
sed -n "\${n}p" "$dir/$name.out"
code=$(sed -n "\${n}p" "$dir/$name.code")
[ -n "$code" ] || code=0
exit "$code"
`;
      for (const name of ["agent-gate", "ask"]) {
        Deno.writeTextFileSync(join(dir, name), script);
        Deno.chmodSync(join(dir, name), 0o755);
        Deno.writeTextFileSync(join(dir, `${name}.out`), "");
        Deno.writeTextFileSync(join(dir, `${name}.code`), "0");
        Deno.writeTextFileSync(join(dir, `${name}.count`), "0");
      }
      Deno.env.set("PATH", `${dir}:${savedPath}`);
      await test({
        reply(name, replies) {
          Deno.writeTextFileSync(join(dir, `${name}.out`), replies.map((r) => r.out ?? "").join("\n") + "\n");
          Deno.writeTextFileSync(join(dir, `${name}.code`), replies.map((r) => r.code ?? 0).join("\n") + "\n");
          Deno.writeTextFileSync(join(dir, `${name}.count`), "0");
        },
        calls(name): Call[] {
          const argsPath = join(dir, `${name}.args`);
          const stdinPath = join(dir, `${name}.stdin`);
          if (!fileExists(argsPath)) return [];
          const argLines = Deno.readTextFileSync(argsPath).trimEnd().split("\n");
          const stdinLines = Deno.readTextFileSync(stdinPath).trimEnd().split("\n");
          return argLines.map((args, index) => {
            const payload: unknown = JSON.parse(stdinLines[index]);
            if (typeof payload !== "object" || payload === null) throw new Error("expected a JSON object");
            return {
              args: args.split(" "),
              payload: payload as JsonObject,
            };
          });
        },
      });
    } finally {
      Deno.env.set("PATH", savedPath);
      for (const [key, value] of savedEnv) {
        if (value === undefined) Deno.env.delete(key);
        else Deno.env.set(key, value);
      }
      Deno.removeSync(dir, { recursive: true });
    }
  })();
}

function ompPlugin() {
  const handlers = new Map<string, Handler[]>();
  const pi = {
    on(event: string, handler: Handler) {
      const list = handlers.get(event) ?? [];
      list.push(handler);
      handlers.set(event, list);
    },
  };
  ompGate(pi);
  return async (event: string, ...args: unknown[]) => {
    let result: unknown;
    for (const handler of handlers.get(event) ?? []) {
      const value = await handler(...args);
      if (value !== undefined) result = value;
    }
    return result;
  };
}

type OpenCodeOptions = {
  directory?: string;
  session?: {
    get?: (arg: { sessionID: string }) => Promise<{ parentID: string | null }>;
    context?: (arg: { sessionID: string }) => Promise<unknown[]>;
  };
  subscribe?: (arg: { types: string[]; signal: AbortSignal }) => AsyncGenerator<unknown>;
};

function requireHook(hooks: Record<string, Handler[]>, name: string) {
  const hook = hooks[name]?.[0];
  if (!hook) throw new Error(`missing hook ${name}`);
  return hook;
}

async function opencodePlugin(options: OpenCodeOptions = {}) {
  const toolHooks: Record<string, Handler[]> = {};
  const sessionHooks: Record<string, Handler[]> = {};
  const prompts: unknown[] = [];
  const ctx = {
    location: { directory: options.directory ?? "/work" },
    tool: {
      hook(name: string, fn: Handler) {
        (toolHooks[name] ??= []).push(fn);
      },
    },
    session: {
      hook(name: string, fn: Handler) {
        (sessionHooks[name] ??= []).push(fn);
      },
      get: options.session?.get ?? ((_arg: { sessionID: string }) => Promise.resolve({ parentID: null })),
      context: options.session?.context ?? ((_arg: { sessionID: string }) => Promise.resolve([])),
      prompt(arg: unknown) {
        prompts.push(arg);
      },
    },
    event: {
      subscribe: options.subscribe ?? (async function* () {}),
    },
  };
  const setup = opencodeGate.setup as (ctx: unknown) => Promise<(() => void) | undefined>;
  const cleanup = await setup(ctx);
  return {
    tool: (name: string) => requireHook(toolHooks, name),
    session: (name: string) => requireHook(sessionHooks, name),
    prompts,
    cleanup,
  };
}

Deno.test("omp denies a tool call with the gate reason and forwards cwd", async () => {
  await withStubs(async (stub) => {
    stub.reply("agent-gate", [{
      out: JSON.stringify({
        hookSpecificOutput: {
          hookEventName: "PreToolUse",
          permissionDecision: "deny",
          permissionDecisionReason: "blocked by policy",
        },
      }),
    }]);
    const emit = ompPlugin();
    deepStrictEqual(
      await emit("tool_call", { toolName: "bash", input: { command: "ls", cwd: "/tmp/work" } }, { cwd: "/ignored" }),
      { block: true, reason: "blocked by policy" },
    );
    deepStrictEqual(stub.calls("agent-gate"), [{
      args: ["--client", "omp", "--event", "pre"],
      payload: { tool_name: "bash", tool_input: { command: "ls" }, cwd: "/tmp/work" },
    }]);
  });
});

Deno.test("omp falls back to a default deny reason and lists allowed spec files", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_SPEC_FILES", "src/a.ts\nsrc/b.ts");
    const emit = ompPlugin();
    stub.reply("agent-gate", [{ out: JSON.stringify({ permissionDecision: "deny" }) }]);
    deepStrictEqual(await emit("tool_call", { toolName: "write", input: { path: "a.ts" } }, { cwd: "/work" }), {
      block: true,
      reason: "Blocked by agent-gate (Allowed: src/a.ts, src/b.ts)",
    });
    stub.reply("agent-gate", [{
      out: JSON.stringify({ permissionDecision: "deny", permissionDecisionReason: "Allowed: src/**" }),
    }]);
    deepStrictEqual(await emit("tool_call", { toolName: "write", input: { path: "a.ts" } }, { cwd: "/work" }), {
      block: true,
      reason: "Allowed: src/**",
    });
  });
});

Deno.test("omp rejects the call when the gate crashes, times out or returns nonsense", async () => {
  await withStubs(async (stub) => {
    const emit = ompPlugin();
    for (
      const [replies, pattern] of [
        [[{ code: 1 }], /agent-gate exited 1/],
        [[{ code: 124 }], /agent-gate exited 124/],
        [[{ out: "{not json" }], /JSON/],
      ] as const
    ) {
      stub.reply("agent-gate", [...replies]);
      await rejects(
        emit("tool_call", { toolName: "bash", input: { command: "ls" } }, { cwd: "/work" }),
        pattern,
      );
    }
  });
});

Deno.test("omp routes every writing tool's targets through the gate", async () => {
  await withStubs(async (stub) => {
    stub.reply("agent-gate", Array.from({ length: 12 }, () => ({ out: "" })));
    const emit = ompPlugin();
    const tools = [
      ["write", { path: "relative.txt" }],
      ["edit", { file_path: "/abs/file.ts" }],
      ["multi_edit", { content: "[src/a.ts#1A2B]\ntext\n[src/b.ts#C3D4]\n" }],
      [
        "patch_edit",
        {
          patch: "*** Begin Patch\n*** Add File: src/c.ts\n*** Update File: ~/d.ts\n" +
            "*** Delete File: $HOME/e.ts\n*** Move to: ${HOME}/f.ts\n*** End Patch",
        },
      ],
      ["write_file", { input: "*** Add File: src/g.ts\n" }],
    ] as const;
    for (const [toolName, input] of tools) {
      equal(await emit("tool_call", { toolName, input }, { cwd: "/work" }), undefined);
    }
    deepStrictEqual(
      stub.calls("agent-gate").map(({ payload }) => [
        payload.tool_name,
        toolInputPath(payload),
      ]),
      [
        ["write", "/work/relative.txt"],
        ["edit", "/abs/file.ts"],
        ["multi_edit", "/work/src/a.ts"],
        ["multi_edit", "/work/src/b.ts"],
        ["patch_edit", "/work/src/c.ts"],
        ["patch_edit", "~/d.ts"],
        ["patch_edit", "$HOME/e.ts"],
        ["patch_edit", "${HOME}/f.ts"],
        ["write_file", "/work/src/g.ts"],
      ],
    );
  });
});

Deno.test("omp blocks indeterminate write targets and invalid agent:// URIs without escalating valid ones", async () => {
  await withStubs(async (stub) => {
    stub.reply("agent-gate", [{ out: "" }, { out: "" }]);
    Deno.env.set("ASK_WORKSPACE", "/work");
    const emit = ompPlugin();
    deepStrictEqual(await emit("tool_call", { toolName: "write", input: { content: "no path" } }, { cwd: "/work" }), {
      block: true,
      reason: "agent-gate: cannot determine the files 'write' would change",
    });
    equal(stub.calls("agent-gate").length, 0);
    deepStrictEqual(
      await emit("tool_call", { toolName: "write", input: { path: "agent://bad/../escape" } }, { cwd: "/work" }),
      { block: true, reason: "agent-gate: invalid agent:// URI 'agent://bad/../escape'" },
    );
    equal(stub.calls("agent-gate").length, 0);
    equal(
      await emit("tool_call", { toolName: "write", input: { path: "agent://kit/sub:1/artifact" } }, { cwd: "/work" }),
      undefined,
    );
    equal(stub.calls("agent-gate").length, 0);
    stub.reply("agent-gate", [{ out: "" }]);
    equal(
      await emit(
        "tool_call",
        { toolName: "write", input: { path: "agent://kit/sub:1/artifact", file_path: "real.ts" } },
        { cwd: "/work" },
      ),
      undefined,
    );
    deepStrictEqual(
      stub.calls("agent-gate").map((call) => toolInputPath(call.payload)),
      ["/work/real.ts"],
    );
  });
});

Deno.test("omp tracks work, permission waits and the stop payload that can bounce the reply", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_KIT_SKILLS", JSON.stringify({ kit1: { dir: "/kits/foo", name: "foo-skill" } }));
    stub.reply("agent-gate", [
      {
        out: JSON.stringify({
          hookSpecificOutput: {
            hookEventName: "PreToolUse",
            permissionDecision: "allow",
            permissionWait: true,
          },
        }),
      },
      { out: JSON.stringify({ decision: "block", reason: "tighten the report" }) },
    ]);
    const emit = ompPlugin();
    await emit("before_provider_request", {});
    await emit("before_provider_request", {});
    const message = (input: number, cacheRead = 0, cacheWrite = 0) => ({
      message: {
        role: "assistant",
        provider: "prov",
        model: "m1",
        usage: { input, cacheRead, cacheWrite },
      },
    });
    await emit(
      "message_end",
      { message: { role: "assistant", provider: "prov", model: "m1" } },
      { agent: { kind: "main" } },
    );
    await emit("message_end", message(10, 5, 2), { agent: { kind: "main" } });
    await emit("message_end", message(30), { agent: { kind: "main" } });
    await emit("message_end", message(1000), { agent: { kind: "sub" } });
    await emit("message_end", { message: { role: "assistant", model: "m1", stopReason: "error" } }, {});
    await emit(
      "message_end",
      { message: { role: "user", provider: "prov", model: "m1", usage: { input: 999 } } },
      {},
    );
    await emit("tool_result", { toolName: "read", input: { path: "/kits/foo/REF.md" }, content: "hello" }, {});
    await emit(
      "tool_result",
      { toolName: "read", input: { path: "a" }, content: [{ text: "abc" }, "de"], isError: true },
      {},
    );
    await emit("tool_result", { toolName: "read", input: { path: "a" }, content: "!" }, {});
    equal(
      await emit("tool_call", { toolName: "bash", input: { command: "ls" } }, { cwd: "/work" }),
      undefined,
    );
    const result = await emit(
      "session_stop",
      { last_assistant_message: { content: [{ type: "text", text: "done" }, { type: "text", text: "now" }] } },
      {
        sessionManager: {
          getUsageStatistics: () => ({ input: 12, output: 34, cacheRead: 56, cacheWrite: 78 }),
        },
      },
    );
    deepStrictEqual(result, { decision: "block", reason: "tighten the report" });
    deepStrictEqual(stub.calls("agent-gate").at(-1), {
      args: ["--client", "omp", "--event", "stop"],
      payload: {
        last_assistant_message: "done\nnow",
        tokens: { input: 12, output: 34, cache_read: 56, cache_write: 78 },
        work: {
          requests: 2,
          calls: 3,
          failed: 1,
          repeated: 1,
          result_chars: 11,
          permission_waits: 1,
          models: { "prov/m1": 4 },
          context_first: 17,
          context_peak: 30,
          skills: { kit1: 5 },
        },
      },
    });
  });
});

Deno.test("omp reports agent-end failures and skips stop reporting for failed turns", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent-1");
    stub.reply("ask", [{ out: "", code: 0 }]);
    const emit = ompPlugin();
    equal(
      await emit("session_stop", { last_assistant_message: { stopReason: "error", content: "boom" } }, {}),
      undefined,
    );
    equal(stub.calls("agent-gate").length, 0);
    const failure = {
      willContinue: false,
      messages: [
        { role: "user", content: "hi" },
        { role: "assistant", stopReason: "error", errorMessage: "quota gone", errorStatus: 429 },
      ],
    };
    await emit("agent_end", { ...failure, willContinue: true }, { agent: { kind: "main" } });
    equal(stub.calls("ask").length, 0);
    await emit("agent_end", failure, { agent: { kind: "main" } });
    deepStrictEqual(stub.calls("ask"), [{
      args: ["--failure"],
      payload: { name: "", status: 429, message: "quota gone" },
    }]);
    process.argv.push("--max-time");
    try {
      for (const stopReason of ["aborted", "toolUse"]) {
        await emit(
          "agent_end",
          { willContinue: false, messages: [{ role: "assistant", stopReason }] },
          { agent: { kind: "main" } },
        );
      }
    } finally {
      process.argv.pop();
    }
    deepStrictEqual(stub.calls("ask").slice(1), [
      {
        args: ["--failure"],
        payload: { kind: "deadline", message: "stopped at the --max-time limit" },
      },
      {
        args: ["--failure"],
        payload: { kind: "deadline", message: "stopped at the --max-time limit" },
      },
    ]);
  });
});

Deno.test("omp journals changed todo lists with the calls and errors since the last change", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent-1");
    stub.reply("ask", [{ out: "" }, { out: "" }]);
    const emit = ompPlugin();
    const ctx = {
      agent: { kind: "main" },
      sessionManager: { getUsageStatistics: () => ({ input: 1, output: 2, cacheRead: 3, cacheWrite: 4 }) },
    };
    await emit("tool_result", { toolName: "bash", isError: true }, ctx);
    await emit("tool_result", { toolName: "read", isError: false }, ctx);
    await emit("tool_result", { toolName: "todo", isError: false, details: { phases: [{ name: "a" }] } }, ctx);
    await emit("tool_result", { toolName: "todo", isError: false, details: { phases: [{ name: "a" }] } }, ctx);
    await emit("tool_result", { toolName: "todo", isError: false, details: { phases: [{ name: "b" }] } }, ctx);
    await emit("tool_result", { toolName: "todo", isError: true, details: { phases: [{ name: "c" }] } }, ctx);
    deepStrictEqual(stub.calls("ask"), [
      {
        args: ["--checkin"],
        payload: {
          phases: [{ name: "a" }],
          calls: 2,
          errors: 1,
          tokens: { input: 1, output: 2, cache_read: 3, cache_write: 4 },
        },
      },
      {
        args: ["--checkin"],
        payload: {
          phases: [{ name: "b" }],
          calls: 0,
          errors: 0,
          tokens: { input: 1, output: 2, cache_read: 3, cache_write: 4 },
        },
      },
    ]);
  });
});

Deno.test("omp checks in only for main agents and clears the timer on end or shutdown", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent-1");
    Deno.env.set("ASK_CHECKIN_MINUTES", "25");
    stub.reply("ask", [{ out: "" }]);
    const scheduled: { handler: unknown; ms: number | undefined; cleared: boolean }[] = [];
    const realSetInterval = globalThis.setInterval;
    const realClearInterval = globalThis.clearInterval;
    // Fake timers so no real interval or waiting is involved.
    globalThis.setInterval = ((handler: unknown, ms?: number) => {
      const entry = { handler, ms, cleared: false };
      scheduled.push(entry);
      return entry;
    }) as unknown as typeof setInterval;
    globalThis.clearInterval = ((handle?: { cleared: boolean }) => {
      if (handle) handle.cleared = true;
    }) as unknown as typeof clearInterval;
    try {
      const emit = ompPlugin();
      await emit("agent_start", {}, { agent: { kind: "sub" } });
      equal(scheduled.length, 0);
      await emit("agent_start", {}, { agent: { kind: "main" } });
      equal(scheduled.length, 1);
      equal(scheduled[0].ms, 25 * 60_000);
      await emit("agent_end", { willContinue: false }, { agent: { kind: "main" } });
      equal(scheduled[0].cleared, true);
      await emit("agent_start", {}, { agent: { kind: "main" } });
      equal(scheduled.length, 2);
      equal(scheduled[0].cleared, true);
      await emit("session_shutdown", {}, { agent: { kind: "main" } });
      equal(scheduled[1].cleared, true);
    } finally {
      globalThis.setInterval = realSetInterval;
      globalThis.clearInterval = realClearInterval;
    }
  });
});

Deno.test("kitSkillReads attributes skill URIs, skill files and shell reads", () => {
  equal(kitSkillReads("not json"), undefined);
  const reads = kitSkillReads(JSON.stringify({
    kit1: { dir: "/kits/foo", name: "foo-skill" },
    kit2: { dir: "/kits/bar", name: "bar-skill" },
  }))!;
  deepStrictEqual(reads("read", { path: "skill://foo-skill/docs" }, "/work"), ["kit1"]);
  deepStrictEqual(reads("read", { file_path: "/kits/foo/REF.md" }, "/work"), ["kit1"]);
  deepStrictEqual(reads("grep", { path: "/kits/foobar/REF.md" }, "/work"), []);
  deepStrictEqual(reads("bash", { command: "cat /kits/bar/REF.md" }, "/work"), ["kit2"]);
  deepStrictEqual(reads("bash", { command: "echo /kits/bar/REF.md" }, "/work"), []);
  deepStrictEqual(reads("write", { path: "/kits/foo/REF.md" }, "/work"), []);
  deepStrictEqual(
    reads("read", { path: "skill://foo-skill/docs", other: "/kits/bar/SKILL.md" }, "/work"),
    ["kit1", "kit2"],
  );
  deepStrictEqual(reads("read", null, "/work"), []);
});

Deno.test("opencode denies with the gate reason and maps shell calls", async () => {
  await withStubs(async (stub) => {
    stub.reply("agent-gate", [{
      out: JSON.stringify({
        hookSpecificOutput: { permissionDecision: "deny", permissionDecisionReason: "no shell" },
      }),
    }]);
    const plugin = await opencodePlugin();
    const hook = plugin.tool("execute.before");
    await rejects(Promise.resolve(hook({ tool: "shell", input: { command: "ls", workdir: "sub" } })), /no shell/);
    deepStrictEqual(stub.calls("agent-gate"), [{
      args: ["--client", "opencode", "--event", "pre"],
      payload: { tool_name: "bash", tool_input: { command: "ls" }, cwd: "/work/sub" },
    }]);
    stub.reply("agent-gate", [{ out: JSON.stringify({ permissionDecision: "deny" }) }]);
    await rejects(
      Promise.resolve(hook({ tool: "bash", input: { command: "ls" } })),
      /Blocked by agent-gate/,
    );
  });
});

Deno.test("opencode resolves write paths, expands home and forwards patch text", async () => {
  await withStubs(async (stub) => {
    stub.reply("agent-gate", Array.from({ length: 4 }, () => ({ out: "" })));
    const plugin = await opencodePlugin({ directory: "/work" });
    const hook = plugin.tool("execute.before");
    await hook({ tool: "write", input: { path: "src/a.ts", workdir: "pkg" } });
    await hook({ tool: "edit", input: { path: "~/notes.md" } });
    await hook({ tool: "shell", input: { command: "pwd", workdir: "~" } });
    await hook({
      tool: "apply_patch",
      input: { path: "abs.txt", patchText: "*** Update File: b.ts", workdir: "/other" },
    });
    deepStrictEqual(stub.calls("agent-gate").map((call) => call.payload), [
      {
        tool_name: "write",
        tool_input: { path: "/work/pkg/src/a.ts", workdir: "pkg" },
        cwd: "/work/pkg",
      },
      {
        tool_name: "edit",
        tool_input: { path: "~/notes.md" },
        cwd: "/work",
      },
      {
        tool_name: "bash",
        tool_input: { command: "pwd" },
        cwd: HOME,
      },
      {
        tool_name: "apply_patch",
        tool_input: {
          path: "/other/abs.txt",
          patchText: "*** Update File: b.ts",
          patch: "*** Update File: b.ts",
          workdir: "/other",
        },
        cwd: "/other",
      },
    ]);
  });
});

Deno.test("opencode refuses execute and question for delegated children before calling the gate", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent");
    stub.reply("agent-gate", [{ out: "" }]);
    const plugin = await opencodePlugin();
    const hook = plugin.tool("execute.before");
    await rejects(Promise.resolve(hook({ tool: "execute", input: {} })), /execute is off for delegated children/);
    await rejects(Promise.resolve(hook({ tool: "question", input: {} })), /Nobody can answer here/);
    equal(stub.calls("agent-gate").length, 0);
    await hook({ tool: "write", input: { path: "a.txt" } });
    equal(stub.calls("agent-gate").length, 1);
  });
});

Deno.test("opencode rejects the call when the gate crashes, times out or returns nonsense", async () => {
  await withStubs(async (stub) => {
    const plugin = await opencodePlugin();
    const hook = plugin.tool("execute.before");
    for (
      const [replies, pattern] of [
        [[{ code: 1 }], /agent-gate exited 1/],
        [[{ code: 124 }], /agent-gate exited 124/],
        [[{ out: "{broken" }], /JSON/],
        [[{ out: "null" }], /null|Cannot read/i],
      ] as const
    ) {
      stub.reply("agent-gate", [...replies]);
      await rejects(Promise.resolve(hook({ tool: "write", input: { path: "a.txt" } })), pattern);
    }
  });
});

Deno.test("opencode sends stop reply with tokens and skill reads and prompts on block", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent");
    Deno.env.set("ASK_KIT_SKILLS", JSON.stringify({ kit1: { dir: "/kits/foo", name: "foo-skill" } }));
    stub.reply("agent-gate", [{ out: JSON.stringify({ decision: "block", reason: "answer better" }) }]);
    let sessionParent: string | null = null;
    const messages = [
      {
        type: "assistant",
        content: [{ type: "text", text: "older" }],
        tokens: { input: 1, output: 2, reasoning: 3, cache: { read: 4, write: 5 } },
      },
      { type: "assistant", error: true, content: [{ type: "text", text: "failed" }] },
      { type: "user", content: [] },
      {
        type: "assistant",
        content: [
          { type: "text", text: " latest reply " },
          {
            type: "tool",
            name: "read",
            state: {
              input: { path: "/kits/foo/SKILL.md" },
              content: [{ text: "abcd" }, { nonText: true }],
            },
          },
        ],
        tokens: { input: 10, output: 20, reasoning: 5, cache: { read: 7, write: 8 } },
      },
      { type: "assistant", error: true, content: [{ type: "text", text: "failed later" }] },
    ];
    const plugin = await opencodePlugin({
      session: {
        get: () => Promise.resolve({ parentID: sessionParent }),
        context: () => Promise.resolve(messages),
      },
    });
    const idle = plugin.session("experimental.idle");
    await idle({ sessionID: "s1", background: [] });
    deepStrictEqual(plugin.prompts, [{ sessionID: "s1", text: "answer better" }]);
    deepStrictEqual(stub.calls("agent-gate"), [{
      args: ["--client", "opencode", "--event", "stop"],
      payload: {
        last_assistant_message: "latest reply",
        tokens: { input: 11, output: 30, cache_read: 11, cache_write: 13 },
        work: { skills: { kit1: 4 } },
      },
    }]);
    sessionParent = "parent";
    await idle({ sessionID: "s1", background: [] });
    sessionParent = null;
    await idle({ sessionID: "s1", background: [{ sessionID: "s1" }] });
    equal(stub.calls("agent-gate").length, 1);
    equal(plugin.prompts.length, 1);
  });
});

Deno.test("opencode stops hopeless retries", async () => {
  await withStubs((_stub) => {
    Deno.env.set("ASK_PARENT", "parent");
    return opencodePlugin().then((plugin) => {
      const retryHook = plugin.session("retry");
      const check = (retryAllowed: boolean, attempt: number, delay: number, message: string) => {
        const event = { decision: { retry: retryAllowed, delay }, attempt, error: { message } };
        retryHook(event);
        return event.decision;
      };
      deepStrictEqual(check(true, 0, 1000, "busy"), { retry: true, delay: 1000 });
      deepStrictEqual(check(true, 3, 1000, "busy"), { retry: false });
      deepStrictEqual(check(true, 1, 120000, "busy"), { retry: false });
      deepStrictEqual(check(true, 1, 1000, "Free usage exceeded"), { retry: false });
      deepStrictEqual(check(false, 9, 999999, "quota"), { retry: false, delay: 999999 });
    });
  });
});

Deno.test("opencode logs hook errors except AbortError", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent");
    stub.reply("agent-gate", [{ out: "" }]);
    const logged: unknown[][] = [];
    const original = console.error;
    console.error = (...args: unknown[]) => {
      logged.push(args);
    };
    try {
      const first = await opencodePlugin({
        session: { get: () => Promise.reject(new Error("boom")) },
      });
      await first.session("experimental.idle")({ sessionID: "s1", background: [] });
      const abort = Object.assign(new Error("aborted"), { name: "AbortError" });
      const second = await opencodePlugin({
        session: { get: () => Promise.reject(abort) },
      });
      await second.session("experimental.idle")({ sessionID: "s2", background: [] });
    } finally {
      console.error = original;
    }
    equal(logged.length, 1);
    equal(logged[0][0], "agent-gate:");
    match(String(logged[0][1]), /boom/);
    equal(stub.calls("agent-gate").length, 0);
  });
});

Deno.test("opencode reports main-session failures to ask and skips subagents", async () => {
  await withStubs(async (stub) => {
    Deno.env.set("ASK_PARENT", "parent");
    stub.reply("ask", [{ out: "" }]);
    const done = Promise.withResolvers<void>();
    const parents: Record<string, string | null> = { s1: null, s2: "parent" };
    const plugin = await opencodePlugin({
      session: { get: ({ sessionID }) => Promise.resolve({ parentID: parents[sessionID] }) },
      subscribe: async function* ({ types }) {
        equal(types[0], "session.execution.failed");
        try {
          yield {
            data: {
              sessionID: "s1",
              error: {
                type: "APIError",
                status: 429,
                message: "rate limited",
                response: { body: "x".repeat(600) },
                retryAfterMs: 1500,
              },
            },
          };
          yield { data: { sessionID: "s2", error: { type: "Other", message: "ignored" } } };
        } finally {
          done.resolve();
        }
      },
    });
    await done.promise;
    deepStrictEqual(stub.calls("ask"), [{
      args: ["--failure"],
      payload: {
        name: "APIError",
        status: 429,
        message: "rate limited " + "x".repeat(500),
        retry_after: 1.5,
      },
    }]);
    plugin.cleanup?.();
  });
});
