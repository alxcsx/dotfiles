import { deepStrictEqual, equal, match } from "node:assert/strict";
import { listenProxy } from "../llamacpp/llama-proxy.ts";

const hostname = "127.0.0.1";
const decoder = new TextDecoder();
const script = new URL("../llamacpp/llama-proxy.ts", import.meta.url).href;

Deno.test("rewrites only chat tool patterns and forwards the new byte length", async () => {
  await withProxy(async (req) => {
    const url = new URL(req.url);
    const body = await req.text();
    return Response.json({
      path: url.pathname + url.search,
      host: req.headers.get("host"),
      length: req.headers.get("content-length"),
      connection: req.headers.get("connection"),
      proxyAuth: req.headers.get("proxy-authorization"),
      auth: req.headers.get("authorization"),
      body,
    });
  }, async (origin, upstreamPort) => {
    const path = "/v1/chat/completions?stream=true";
    const payload = {
      pattern: String.raw`\d`,
      tools: [{
        pattern: String.raw`\s+\d\w\S\D\W`,
        nested: [{ pattern: String.raw`\\s`, description: "café" }],
      }],
    };
    const response = await fetch(origin + path, {
      method: "POST",
      headers: {
        "Content-Type": "Application/JSON; charset=utf-8",
        "Proxy-Authorization": "discarded",
        "Authorization": "kept",
      },
      body: JSON.stringify(payload, null, 2),
      signal: AbortSignal.timeout(2_000),
    });
    const body = JSON.stringify({
      ...payload,
      tools: [{
        ...payload.tools[0],
        pattern: String
          .raw`[ \t\n\r]+[0-9][A-Za-z0-9_][^ \t\n\r][^0-9][^A-Za-z0-9_]`,
      }],
    });
    deepStrictEqual(await response.json(), {
      path,
      host: `${hostname}:${upstreamPort}`,
      length: String(new TextEncoder().encode(body).length),
      connection: "close",
      proxyAuth: null,
      auth: "kept",
      body,
    });
  });
});

Deno.test("passes unrelated, malformed, and non-UTF-8 request bodies unchanged", async () => {
  await withProxy((req) => new Response(req.body), async (origin) => {
    const chat = "/v1/chat/completions";
    const tools = String.raw`{ "tools": [{"pattern":"\\d"}] }`;
    const encoder = new TextEncoder();
    const nonUtf8 = encoder.encode(String.raw`{"tools": ["?"]}`);
    nonUtf8[nonUtf8.indexOf(63)] = 255;
    for (
      const [method, path, type, body] of [
        ["PUT", chat, "application/json", tools],
        ["POST", "/v1/other", "application/json", tools],
        ["POST", chat, "text/plain", tools],
        ["POST", chat, "application/json", "{broken"],
        ["POST", chat, "application/json", '{ "model": "test" }'],
        ["POST", chat, "application/json", nonUtf8],
      ] as const
    ) {
      const bytes = typeof body === "string" ? encoder.encode(body) : body;
      const response = await fetch(origin + path, {
        method,
        headers: { "Content-Type": type },
        body: bytes,
        signal: AbortSignal.timeout(2_000),
      });
      deepStrictEqual(new Uint8Array(await response.arrayBuffer()), bytes);
    }
  });
});

Deno.test("streams chunked SSE before the upstream ends and preserves HEAD metadata", async () => {
  const finish = Promise.withResolvers<void>();
  const encoder = new TextEncoder();
  await withProxy((req) => {
    if (req.method === "HEAD") {
      return new Response(null, { headers: { "Content-Length": "25" } });
    }
    return new Response(
      new ReadableStream({
        async start(controller) {
          controller.enqueue(encoder.encode("data: first\n\n"));
          await finish.promise;
          controller.enqueue(encoder.encode("data: last\n\n"));
          controller.close();
        },
      }),
      {
        status: 202,
        headers: {
          "Content-Type": "text/event-stream",
          "Keep-Alive": "timeout=30",
        },
      },
    );
  }, async (origin) => {
    try {
      const response = await fetch(origin, {
        signal: AbortSignal.timeout(2_000),
      });
      equal(response.status, 202);
      equal(response.headers.get("keep-alive"), null);
      equal(response.headers.get("transfer-encoding"), null);
      equal(response.headers.get("connection"), "close");
      let first = "";
      let rest = "";
      for await (
        const chunk of response.body!.pipeThrough(new TextDecoderStream())
      ) {
        if (first.endsWith("\n\n")) {
          rest += chunk;
        } else {
          first += chunk;
          if (first.endsWith("\n\n")) {
            equal(first, "data: first\n\n");
            finish.resolve();
          }
        }
      }
      if (!first.endsWith("\n\n")) {
        throw new Error("SSE ended before the first event");
      }
      equal(rest, "data: last\n\n");
      const head = await fetch(origin, {
        method: "HEAD",
        signal: AbortSignal.timeout(2_000),
      });
      equal(head.headers.get("content-length"), "25");
      equal(await head.text(), "");
    } finally {
      finish.resolve();
    }
  });
});

Deno.test("returns a JSON 502 when the upstream closes before replying", async () => {
  using upstream = Deno.listen({ hostname, port: 0 });
  const closed = upstream.accept().then((conn) => conn.close());
  const proxy = await listenProxy(hostname, 0, upstream.addr.port);
  try {
    const addr = proxy.address();
    if (!addr || typeof addr === "string") {
      throw new Error("Expected a TCP address");
    }
    const response = await fetch(`http://${hostname}:${addr.port}`, {
      signal: AbortSignal.timeout(2_000),
    });
    equal(response.status, 502);
    equal(response.headers.get("content-type"), "application/json");
    match((await response.json()).error.message, /^upstream error: /);
  } finally {
    proxy.close();
    proxy.closeAllConnections();
  }
  await closed;
});

Deno.test("rejects unsupported methods", async () => {
  await withProxy(() => new Response("unexpected"), async (origin) => {
    const response = await fetch(origin, {
      method: "PATCH",
      signal: AbortSignal.timeout(2_000),
    });
    equal(response.status, 501);
    equal(await response.text(), "");
  });
});

Deno.test("CLI requires --, validates ports and returns the child's exit code", async () => {
  const usage = await proxyCommand([]).output();
  equal(usage.code, 2);
  match(decoder.decode(usage.stderr), /\[host port upstream_port\] --/);
  const badPort = await proxyCommand([
    hostname,
    "70000",
    "0",
    "--",
    "deno",
    "eval",
    "0",
  ]).output();
  equal(badPort.code, 1);
  match(decoder.decode(badPort.stderr), /invalid port: 70000/);
  const exit = await proxyCommand([
    hostname,
    "0",
    "0",
    "--",
    "deno",
    "eval",
    "Deno.exit(23)",
  ]).output();
  equal(exit.code, 23, decoder.decode(exit.stderr));
});

for (
  const [signal, stubborn, exitCode] of [
    ["SIGINT", false, 27],
    ["SIGTERM", false, 27],
    ["SIGTERM", true, 137],
  ] as const
) {
  Deno.test(`forwards ${signal}${stubborn ? " and kills a child that ignores it" : ""}`, async () => {
    const source =
      `const hold = Deno.listen({ hostname: "127.0.0.1", port: 0 });
    Deno.addSignalListener(${JSON.stringify(signal)}, () => {
      ${stubborn ? "" : "Deno.exit(27)"}
    }); console.log("ready"); await hold.accept();`;
    const process = proxyCommand([
      hostname,
      "0",
      "0",
      "--",
      "deno",
      "eval",
      source,
    ], "piped").spawn();
    const status = process.status;
    const stderr = new Response(process.stderr).text();
    try {
      let line = "";
      for await (
        const chunk of process.stdout.pipeThrough(new TextDecoderStream())
      ) {
        line += chunk;
        if (line.includes("\n")) break;
      }
      if (!line.includes("\n")) {
        throw new Error(`Child did not start: ${await stderr}`);
      }
      equal(line.trim(), "ready");
      process.kill(signal);
      equal((await status).code, exitCode, await stderr);
    } finally {
      await status;
    }
  });
}

async function withProxy(
  handler: Deno.ServeHandler,
  test: (origin: string, upstreamPort: number) => Promise<void>,
) {
  const upstream = Deno.serve({ hostname, port: 0, onListen() {} }, handler);
  try {
    const proxy = await listenProxy(hostname, 0, upstream.addr.port);
    try {
      const addr = proxy.address();
      if (!addr || typeof addr === "string") {
        throw new Error("Expected a TCP address");
      }
      await test(`http://${hostname}:${addr.port}`, upstream.addr.port);
    } finally {
      proxy.close();
      proxy.closeAllConnections();
    }
  } finally {
    await upstream.shutdown();
  }
}

function proxyCommand(args: string[], stdout: "piped" | "null" = "null") {
  return new Deno.Command("deno", {
    args: [
      "run",
      "--allow-net=127.0.0.1",
      "--allow-run=deno",
      "--no-prompt",
      script,
      ...args,
    ],
    env: { NODE_OPTIONS: "" },
    signal: AbortSignal.timeout(7_000),
    stdout,
    stderr: "piped",
  });
}
