import assert from "node:assert/strict";
import {
  isRoutableIpv4,
  parseConfig,
  updateDns,
} from "../network/cloudflare-ddns.ts";

const config = {
  token: "secret",
  zone: "example.com",
  record: "game.example.com",
  ttl: "120",
};
const ip = "203.0.113.10";
const zoneUrl = "https://api.cloudflare.com/client/v4/zones?name=example.com";
const recordsUrl =
  "https://api.cloudflare.com/client/v4/zones/zone/dns_records";
const lookupUrl = `${recordsUrl}?type=A&name=game.example.com`;
const previous = { id: "record", content: "203.0.113.20", proxied: false };
const ipUrl = "https://api.ipify.org";
const fallbackUrl = "https://ipv4.icanhazip.com";
const traceUrl = "https://1.1.1.1/cdn-cgi/trace";

Deno.test("reads quoted config values and defaults TTL without interpreting shell syntax", () => {
  assert.deepEqual(
    parseConfig(
      "# credentials\r\nCF_API_TOKEN='a=b#$HOME'\r\nCF_ZONE=\"example.com\"\r\nCF_RECORD=game.example.com # DNS only",
      "env",
    ),
    { ...config, token: "a=b#$HOME", ttl: "300" },
  );
  assert.throws(
    () => parseConfig("CF_API_TOKEN=\n", "env"),
    /CF_API_TOKEN not set in env/,
  );
});

Deno.test("rejects non-routable IPv4 including both edges of the CGNAT range", () => {
  for (
    const ip of [
      "100.64.0.0",
      "100.127.255.255",
      "0.0.0.0",
      "10.0.0.1",
      "127.1.0.1",
      "169.254.0.1",
      "172.31.255.255",
      "192.168.0.1",
      "224.0.0.1",
      "8.8.8.256",
      "08.8.8.8",
      "::1",
      "8.8.8.8.8",
    ]
  ) {
    assert.equal(isRoutableIpv4(ip), false, ip);
  }
  for (
    const ip of [
      "100.63.255.255",
      "100.128.0.0",
      "172.32.0.1",
      "192.169.0.1",
      "169.1.0.1",
      "8.8.8.8",
    ]
  ) {
    assert.equal(isRoutableIpv4(ip), true, ip);
  }
});

Deno.test("falls back through network failure and CGNAT to the trace IPv4", async () => {
  const { run, calls, logs } = fixture({ ...previous, content: ip }, {
    [ipUrl]: new Error("offline"),
    [fallbackUrl]: "100.64.10.9\n",
    [traceUrl]: `h=1.1.1.1\nip=${ip}\n`,
  });
  await run();
  assert.deepEqual(calls.map(({ url, method }) => [method, url]), [
    ["GET", ipUrl],
    ["GET", fallbackUrl],
    ["GET", traceUrl],
    ["GET", zoneUrl],
    ["GET", lookupUrl],
  ]);
  assert.deepEqual(logs, [`unchanged: ${config.record} -> ${ip}`]);
});

Deno.test("does not call Cloudflare when every IP source fails", async () => {
  const { run, calls } = fixture(undefined, {
    [ipUrl]: "100.64.10.9\n",
    [fallbackUrl]: "192.168.0.1\n",
    [traceUrl]: "ip=::1\n",
  });
  await assert.rejects(
    () => run(),
    /could not determine a routable public IPv4.*CGNAT/,
  );
  assert.deepEqual(calls.map(({ url }) => url), [ipUrl, fallbackUrl, traceUrl]);
});

Deno.test("rejects an invalid TTL before writing", async () => {
  const { run, calls } = fixture(previous, { [ipUrl]: ip }, {
    ...config,
    ttl: "soon",
  });
  await assert.rejects(() => run(), /invalid CF_TTL/);
  assert.deepEqual(calls.map(({ method }) => method), ["GET", "GET", "GET"]);
});

Deno.test("creates a DNS-only A record or patches the existing one", async () => {
  for (const existing of [undefined, previous]) {
    const { run, calls } = fixture(existing);
    await run();
    assert.deepEqual(calls.filter(({ method }) => method !== "GET"), [
      existing
        ? {
          method: "PATCH",
          url: `${recordsUrl}/record`,
          body: { content: ip, ttl: 120, proxied: false },
        }
        : {
          method: "POST",
          url: recordsUrl,
          body: {
            type: "A",
            name: config.record,
            content: ip,
            ttl: 120,
            proxied: false,
          },
        },
    ]);
  }
});

Deno.test("dry-run reports planned creation and updates but never writes", async () => {
  for (const existing of [undefined, previous]) {
    const { run, calls, logs } = fixture(existing);
    await run(true);
    assert.deepEqual(calls.map(({ method }) => method), ["GET", "GET", "GET"]);
    assert.deepEqual(logs, [
      existing
        ? `would update: ${config.record} ${previous.content} -> ${ip}`
        : `would create: ${config.record} -> ${ip} (DNS-only)`,
    ]);
  }
});

Deno.test("refuses to change the address of a proxied record", async () => {
  const { run, calls } = fixture({ ...previous, proxied: true });
  await assert.rejects(() => run(), /is proxied .*set it to DNS-only/);
  assert.deepEqual(calls.map(({ method }) => method), ["GET", "GET", "GET"]);
});

Deno.test("reports HTTP and API errors without sending a write", async () => {
  for (
    const [response, error] of [
      [
        new Response("forbidden", { status: 403 }),
        /cloudflare API 403 .*forbidden/,
      ],
      [
        Response.json({ success: false, errors: [{ message: "bad token" }] }),
        /cloudflare API error .*bad token/,
      ],
      [
        Response.json({ success: true, result: [] }),
        /zone example.com not found/,
      ],
    ] as const
  ) {
    const urls: string[] = [];
    await assert.rejects(() =>
      updateDns(config, false, (url) => {
        urls.push(url);
        return Promise.resolve(url === ipUrl ? new Response(ip) : response);
      }), error);
    assert.deepEqual(urls, [ipUrl, zoneUrl]);
  }
});

function fixture(
  existing?: typeof previous,
  responses: Record<string, string | Error> = { [ipUrl]: ip },
  cfg: typeof config = config,
) {
  const calls: { url: string; method: string; body?: unknown }[] = [];
  const logs: string[] = [];
  const fetcher = (url: string, init?: RequestInit): Promise<Response> => {
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) : undefined;
    calls.push({ url, method, body });
    if (url in responses) {
      assert.equal(new Headers(init?.headers).has("Authorization"), false);
      const response = responses[url];
      return response instanceof Error
        ? Promise.reject(response)
        : Promise.resolve(new Response(response));
    }
    assert.equal(
      new Headers(init?.headers).get("Authorization"),
      "Bearer secret",
    );
    const result = url === zoneUrl && method === "GET"
      ? [{ id: "zone" }]
      : url === lookupUrl && method === "GET"
      ? existing ? [existing] : []
      : url === recordsUrl && method === "POST" ||
          url === `${recordsUrl}/record` && method === "PATCH"
      ? {}
      : assert.fail(`Unexpected ${method} ${url}`);
    return Promise.resolve(Response.json({ success: true, result }));
  };
  return {
    calls,
    logs,
    run: (dry = false) =>
      updateDns(cfg, dry, fetcher, (line) => logs.push(line)),
  };
}
