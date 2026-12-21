#!/usr/bin/env -S deno run --allow-net=127.0.0.1 --allow-run=llama-server --deny-env --no-prompt
import { Buffer } from "node:buffer";
import { once } from "node:events";
import {
  createServer,
  type IncomingMessage,
  request,
  type ServerResponse,
} from "node:http";
import { buffer } from "node:stream/consumers";
import { clearTimeout, setTimeout } from "node:timers";

const loopback = "127.0.0.1";
const upstreamTimeout = 600_000;
const childGracePeriod = 3_000;
const methods = new Set(["GET", "POST", "PUT", "DELETE", "OPTIONS", "HEAD"]);
const hopByHop = new Set([
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "trailers",
  "transfer-encoding",
  "upgrade",
]);
const shorthands: Record<string, string> = {
  s: String.raw`[ \t\n\r]`,
  S: String.raw`[^ \t\n\r]`,
  d: "[0-9]",
  D: "[^0-9]",
  w: "[A-Za-z0-9_]",
  W: "[^A-Za-z0-9_]",
};
const utf8 = new TextDecoder("utf-8", { fatal: true });

if (import.meta.main) {
  try {
    Deno.exit(await main(Deno.args));
  } catch (error) {
    console.error(error instanceof Error ? error.message : error);
    Deno.exit(1);
  }
}

async function main(args: string[]): Promise<number> {
  const sep = args.indexOf("--");
  if (sep < 0 || sep === args.length - 1) {
    console.error(
      "usage: llama-proxy.ts [host port upstream_port] -- <llama-server cmd...>",
    );
    return 2;
  }
  const [host = loopback, listenPort = "58000", upstreamPort = "58001"] = args
    .slice(0, sep);
  for (const port of [listenPort, upstreamPort]) {
    if (!/^\+?\d+$/.test(port.trim()) || Number(port) > 65535) {
      throw new Error(`invalid port: ${port}`);
    }
  }
  return await supervise(
    host,
    Number(listenPort),
    Number(upstreamPort),
    args.slice(sep + 1),
  );
}

export async function listenProxy(
  host: string,
  port: number,
  upstreamPort: number,
) {
  const server = createServer(
    { requestTimeout: 0, headersTimeout: 0 },
    (req, res) => {
      forward(req, res, upstreamPort).catch((error: Error) =>
        badGateway(res, error)
      );
    },
  );
  const listening = once(server, "listening");
  server.listen(port, host);
  await listening;
  return server;
}

async function supervise(
  host: string,
  port: number,
  upstreamPort: number,
  cmd: string[],
) {
  const server = await listenProxy(host, port, upstreamPort);
  try {
    const child = new Deno.Command(cmd[0], {
      args: cmd.slice(1),
      stdin: "inherit",
      stdout: "inherit",
      stderr: "inherit",
    }).spawn();
    const status = child.status;
    const sendSignal = (signal: Deno.Signal) => {
      try {
        child.kill(signal);
      } catch (error) {
        // The child may exit before its status promise settles.
        if (
          !(error instanceof Deno.errors.NotFound) &&
          !(error instanceof TypeError)
        ) throw error;
      }
    };
    const stop = (signal: "SIGINT" | "SIGTERM") => {
      if (killTimer !== undefined) return;
      server.close();
      server.closeAllConnections();
      sendSignal(signal);
      killTimer = setTimeout(() => sendSignal("SIGKILL"), childGracePeriod);
    };
    let killTimer: NodeJS.Timeout | undefined;
    const interrupt = () => stop("SIGINT");
    const terminate = () => stop("SIGTERM");
    Deno.addSignalListener("SIGINT", interrupt);
    Deno.addSignalListener("SIGTERM", terminate);
    try {
      return (await status).code;
    } finally {
      clearTimeout(killTimer);
      Deno.removeSignalListener("SIGINT", interrupt);
      Deno.removeSignalListener("SIGTERM", terminate);
    }
  } finally {
    server.close();
    server.closeAllConnections();
  }
}

async function forward(
  req: IncomingMessage,
  res: ServerResponse,
  upstreamPort: number,
): Promise<void> {
  const method = req.method!;
  const path = req.url!;
  if (!methods.has(method)) {
    res.writeHead(501, { "Connection": "close" }).end();
    return;
  }

  const length = Number(req.headers["content-length"] ?? 0);
  const headers = forwardedHeaders(req.rawHeaders, true);
  headers.push("Host", `${loopback}:${upstreamPort}`);
  let body: Buffer | undefined;
  if (length > 0) {
    body = await buffer(req);
    if (
      method === "POST" &&
      path.split("?", 1)[0].endsWith("/chat/completions") &&
      req.headers["content-type"]?.toLowerCase().includes("application/json")
    ) {
      body = sanitizeBody(body);
    }
    headers.push("Content-Length", String(body.byteLength));
  } else if (method === "POST" || method === "PUT") {
    headers.push("Content-Length", "0");
  }

  const upstream = request({
    hostname: loopback,
    port: upstreamPort,
    method,
    path,
    headers,
    agent: false,
    timeout: upstreamTimeout,
  });
  upstream.once(
    "timeout",
    () => upstream.destroy(new Error("upstream timed out")),
  );
  upstream.once("error", (error) => badGateway(res, error));
  res.once("close", () => upstream.destroy());
  upstream.once("response", (reply) => {
    // The HTTP client decodes chunk framing. Delimit the downstream body by
    // connection close if the upstream didn't provide a length.
    res.useChunkedEncodingByDefault = false;
    res.sendDate = false;
    res.writeHead(
      reply.statusCode!,
      reply.statusMessage ?? "",
      forwardedHeaders(reply.rawHeaders, false),
    );
    res.flushHeaders();
    reply.once("error", () => res.destroy());
    reply.pipe(res);
  });
  upstream.end(body);
}

function forwardedHeaders(raw: string[], toUpstream: boolean): string[] {
  const headers: string[] = [];
  for (let i = 0; i < raw.length; i += 2) {
    const name = raw[i].toLowerCase();
    if (
      !hopByHop.has(name) &&
      !(toUpstream && (name === "host" || name === "content-length"))
    ) {
      headers.push(raw[i], raw[i + 1]);
    }
  }
  headers.push("Connection", "close");
  return headers;
}

function badGateway(res: ServerResponse, error: Error): void {
  if (res.destroyed) return;
  if (res.headersSent) {
    res.destroy();
    return;
  }
  const body = JSON.stringify({
    error: { message: `upstream error: ${error.message}` },
  });
  res.writeHead(502, {
    "Content-Type": "application/json",
    "Content-Length": Buffer.byteLength(body),
    "Connection": "close",
  });
  res.end(body);
}

function sanitizeBody(body: Buffer): Buffer {
  let payload: unknown;
  try {
    payload = JSON.parse(utf8.decode(body));
  } catch {
    return body;
  }
  if (payload && typeof payload === "object" && "tools" in payload) {
    sanitizeSchema(payload.tools);
    return Buffer.from(JSON.stringify(payload));
  }
  return body;
}

// llama.cpp's grammar converter does not support these regex shorthands.
function sanitizeSchema(node: unknown): void {
  if (Array.isArray(node)) {
    for (const item of node) sanitizeSchema(item);
  } else if (node && typeof node === "object") {
    const schema = node as Record<string, unknown>;
    for (const key of Object.keys(schema)) {
      const value = schema[key];
      if (key === "pattern" && typeof value === "string") {
        schema[key] = value.replace(
          /(?<!\\)\\([sSdDwW])/g,
          (_, char) => shorthands[char],
        );
      } else {
        sanitizeSchema(value);
      }
    }
  }
}
