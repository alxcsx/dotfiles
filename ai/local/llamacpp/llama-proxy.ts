#!/usr/bin/env -S deno run --allow-net --allow-read --allow-run=llama-server,tailscale --deny-env --no-prompt
// Supervises llama-server and proxies it on loopback and, when client API keys
// exist, on the tailnet address. The tailnet listener checks the key before it
// reads a body, and llama-server checks it again.
import { Buffer } from "node:buffer";
import { timingSafeEqual } from "node:crypto";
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
const tailnetRetryDelay = 5_000;
// Everything else, including the UI and model management, is refused on the
// tailnet. Only health is open, and it takes no body.
const inference = "POST";
const health = "GET";
const modelList = "GET";
const tailnetRoutes = new Map([
  ["/health", health],
  ["/v1/health", health],
  ["/models", modelList],
  ["/v1/models", modelList],
  ["/chat/completions", inference],
  ["/v1/chat/completions", inference],
  ["/completion", inference],
  ["/completions", inference],
  ["/v1/completions", inference],
  ["/embedding", inference],
  ["/embeddings", inference],
  ["/v1/embeddings", inference],
  ["/v1/messages", inference],
  ["/v1/messages/count_tokens", inference],
  ["/v1/responses", inference],
  ["/tokenize", inference],
]);

// A loopback listener may authenticate for its clients with localKey. A tailnet
// listener sets clientKeys and passes the client's own credentials through.
export type Access = { localKey?: string; clientKeys?: string[] };
export type Keys = { localKey: string; clientKeys: string[] };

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
      "usage: llama-proxy.ts [--keys file] [host port upstream_port] -- <llama-server cmd...>",
    );
    return 2;
  }
  const options = args.slice(0, sep);
  const flag = options.indexOf("--keys");
  const keyFile = flag < 0 ? undefined : options.splice(flag, 2)[1];
  const [host = loopback, listenPort = "58000", upstreamPort = "58001"] =
    options;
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
    keyFile,
  );
}

// llama.cpp's --api-key-file format: one key per line, "#" starts a comment.
// local-ai-key names each key in the comment above it.
export function parseKeys(text: string): Keys | undefined {
  let name = "";
  let localKey = "";
  const clientKeys: string[] = [];
  for (const line of text.split("\n")) {
    if (line.startsWith("#")) {
      name = line.slice(1).trim();
    } else if (line !== "") {
      if (name === "local") localKey = line;
      else clientKeys.push(line);
      name = "";
    }
  }
  if (clientKeys.length === 0) return undefined;
  if (!localKey) throw new Error("API key file has no `# local` key");
  return { localKey, clientKeys };
}

async function readKeys(path: string): Promise<Keys | undefined> {
  try {
    return parseKeys(await Deno.readTextFile(path));
  } catch (error) {
    if (error instanceof Deno.errors.NotFound) return undefined;
    throw error;
  }
}

export async function listenProxy(
  host: string,
  port: number,
  upstreamPort: number,
  access: Access = {},
) {
  const server = createServer(
    { requestTimeout: 0, headersTimeout: 0 },
    (req, res) => {
      forward(req, res, upstreamPort, access).catch((error: Error) =>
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
  keyFile?: string,
) {
  const keys = keyFile === undefined ? undefined : await readKeys(keyFile);
  // The local key is added to every request, so only loopback may receive it.
  if (keys && host !== loopback) {
    throw new Error(`with API keys the host must be ${loopback}`);
  }
  const server = await listenProxy(host, port, upstreamPort, {
    localKey: keys?.localKey,
  });
  let tailnet: { close(): void } | undefined;
  try {
    const child = new Deno.Command(cmd[0], {
      args: keys ? [...cmd.slice(1), "--api-key-file", keyFile!] : cmd.slice(1),
      stdin: "inherit",
      stdout: "inherit",
      stderr: "inherit",
    }).spawn();
    const status = child.status;
    if (keys) {
      tailnet = serveTailnet(
        tailnetAddress,
        port,
        upstreamPort,
        keys.clientKeys,
      );
    }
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
      tailnet?.close();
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
    tailnet?.close();
  }
}

// Only Tailscale's CGNAT range is accepted, so this can never bind a wildcard.
export function parseTailnetAddress(output: string): string | undefined {
  const address = output.trim().split("\n", 1)[0].trim();
  const parts = /^100\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(address);
  if (!parts) return undefined;
  const [second, third, fourth] = parts.slice(1).map(Number);
  return second >= 64 && second <= 127 && third <= 255 && fourth <= 255
    ? address
    : undefined;
}

async function tailnetAddress(): Promise<string | undefined> {
  const { success, stdout } = await new Deno.Command("tailscale", {
    args: ["ip", "-4"],
    stderr: "null",
  }).output();
  return success
    ? parseTailnetAddress(new TextDecoder().decode(stdout))
    : undefined;
}

// Retries until Tailscale has an address that can be bound.
export function serveTailnet(
  resolve: () => Promise<string | undefined>,
  port: number,
  upstreamPort: number,
  clientKeys: string[],
  retryDelay = tailnetRetryDelay,
) {
  let server: Awaited<ReturnType<typeof listenProxy>> | undefined;
  let timer: NodeJS.Timeout | undefined;
  let closed = false;
  const ready = Promise.withResolvers<void>();
  let reported = false;
  const attempt = async () => {
    try {
      const address = await resolve();
      if (!address) throw new Error("no tailnet address");
      if (closed) return;
      const listener = await listenProxy(address, port, upstreamPort, {
        clientKeys,
      });
      if (closed) {
        listener.close();
        return;
      }
      server = listener;
      ready.resolve();
      console.error(`tailnet listener on ${address}:${port}`);
    } catch (error) {
      if (closed) return;
      if (!reported) {
        reported = true;
        console.error(
          `tailnet listener not ready, retrying: ${(error as Error).message}`,
        );
      }
      timer = setTimeout(attempt, retryDelay);
    }
  };
  attempt();
  return {
    ready: ready.promise,
    close() {
      closed = true;
      clearTimeout(timer);
      server?.close();
      server?.closeAllConnections();
    },
  };
}

async function forward(
  req: IncomingMessage,
  res: ServerResponse,
  upstreamPort: number,
  access: Access,
): Promise<void> {
  const method = req.method!;
  let path = req.url!;
  if (!methods.has(method)) {
    res.writeHead(501, { "Connection": "close" }).end();
    return;
  }
  if (access.clientKeys) {
    const name = path.split("?", 1)[0];
    const route = tailnetRoutes.get(name);
    const preflight = method === "OPTIONS";
    const expected = method === "HEAD" ? "GET" : method;
    if (!route || (!preflight && expected !== route)) {
      res.writeHead(403, { "Connection": "close" }).end();
      return;
    }
    const open = name.endsWith("/health");
    const sized = Number(req.headers["content-length"] ?? 0) > 0;
    if (open && (sized || req.headers["transfer-encoding"] !== undefined)) {
      res.writeHead(413, { "Connection": "close" }).end();
      return;
    }
    if (!open && !hasKey(req, access.clientKeys)) {
      res.writeHead(401, { "Connection": "close" }).end();
      return;
    }
    // A query can make a GET do more than read, such as `?reload=1`.
    if (route === "GET") path = name;
  }

  const length = Number(req.headers["content-length"] ?? 0);
  const headers = forwardedHeaders(req.rawHeaders, true);
  if (access.localKey) {
    for (let i = headers.length - 2; i >= 0; i -= 2) {
      if (["authorization", "x-api-key"].includes(headers[i].toLowerCase())) {
        headers.splice(i, 2);
      }
    }
    headers.push("Authorization", `Bearer ${access.localKey}`);
  }
  headers.push("Host", `${loopback}:${upstreamPort}`);
  let body: Buffer | undefined;
  if (length > 0 || req.headers["transfer-encoding"] !== undefined) {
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

// The same headers llama-server reads.
function hasKey(req: IncomingMessage, keys: string[]): boolean {
  const header = req.headers.authorization || req.headers["x-api-key"];
  if (typeof header !== "string") return false;
  const given = Buffer.from(header.replace(/^Bearer /, ""));
  return keys.some((key) => {
    const known = Buffer.from(key);
    return known.length === given.length && timingSafeEqual(known, given);
  });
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
