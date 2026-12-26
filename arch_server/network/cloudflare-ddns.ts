#!/usr/bin/env -S deno run --allow-net=api.cloudflare.com,api.ipify.org,ipv4.icanhazip.com,1.1.1.1:443 --allow-env=HOME "--allow-read=${HOME}/.config/cloudflare-ddns/env,${HOME}/.config/server/cloudflare.env" --no-prompt --no-config --ext=ts
import { lookup } from "node:dns/promises";
import { isIPv4 } from "node:net";
import { parseEnv } from "node:util";

const apiBase = "https://api.cloudflare.com/client/v4";
const ipSources = [
  "https://api.ipify.org",
  "https://ipv4.icanhazip.com",
  "https://1.1.1.1/cdn-cgi/trace",
];

type Fetch = (url: string, init?: RequestInit) => Promise<Response>;
type Config = { token: string; zone: string; record: string; ttl: string };
type DnsRecord = { id: string; content: string; proxied: boolean };

if (import.meta.main) {
  try {
    await main(Deno.args);
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    Deno.exit(1);
  }
}

async function main(args: string[]): Promise<void> {
  if (args.includes("--selftest")) {
    selftest();
    return;
  }
  const home = Deno.env.get("HOME");
  const path = `${home}/.config/cloudflare-ddns/env`;
  // The shared machine token (also used by Caddy) comes first; the local file may override it.
  const shared = await Deno.readTextFile(`${home}/.config/server/cloudflare.env`)
    .catch(() => "");
  const local = await Deno.readTextFile(path).catch((error) => {
    if (error instanceof Deno.errors.NotFound) {
      throw new Error(
        `config missing: ${path}\ncreate it with CF_ZONE, CF_RECORD (chmod 600)`,
      );
    }
    throw error;
  });
  const text = `${shared}\n${local}`;
  const config = parseConfig(text, path);

  // Bind to IPv4 whenever DNS offers it. Keep the original hostname for TLS.
  // Do not retry writes: choose the address family before sending the request.
  using ipv4Client = Deno.createHttpClient({ localAddress: "0.0.0.0" });
  const hasIpv4 = new Map<string, boolean>();
  await updateDns(config, args.includes("--dry-run"), async (url, init) => {
    const { hostname } = new URL(url);
    let useIpv4 = hasIpv4.get(hostname);
    if (useIpv4 === undefined) {
      useIpv4 = (await lookup(hostname, { all: true })).some(({ family }) =>
        family === 4
      );
      hasIpv4.set(hostname, useIpv4);
    }
    return fetch(url, { ...init, client: useIpv4 ? ipv4Client : undefined });
  });
}

export async function updateDns(
  config: Config,
  dryRun: boolean,
  fetcher: Fetch,
  log: (line: string) => void = console.log,
): Promise<void> {
  const { token, zone, record } = config;
  const ip = await publicIpv4(fetcher);

  async function api<T>(
    method: "GET" | "PATCH" | "POST",
    path: string,
    payload?: Record<string, string | number | boolean>,
  ): Promise<T> {
    const response = await fetcher(apiBase + path, {
      method,
      body: JSON.stringify(payload),
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
      },
      signal: AbortSignal.timeout(20_000),
      redirect: "error",
    });
    if (!response.ok) {
      const body = (await response.text()).slice(0, 300);
      throw new Error(
        `cloudflare API ${response.status} on ${method} ${path}: ${body}`,
      );
    }
    const out = await response.json();
    if (!out.success) {
      throw new Error(
        `cloudflare API error on ${method} ${path}: ${
          JSON.stringify(out.errors)
        }`,
      );
    }
    return out.result;
  }

  const [foundZone] = await api<{ id: string }[]>(
    "GET",
    `/zones?${new URLSearchParams({ name: zone })}`,
  );
  if (!foundZone) throw new Error(`zone ${zone} not found for this token`);

  const records = `/zones/${encodeURIComponent(foundZone.id)}/dns_records`;
  const [existing] = await api<DnsRecord[]>(
    "GET",
    `${records}?${new URLSearchParams({ type: "A", name: record })}`,
  );
  if (existing?.content === ip) {
    log(`unchanged: ${record} -> ${ip}`);
    return;
  }
  if (existing?.proxied) {
    throw new Error(
      `refusing: ${record} is proxied (orange cloud). Cloudflare's proxy does not carry raw TCP — set it to DNS-only.`,
    );
  }
  if (existing) {
    log(
      `${
        dryRun ? "would update" : "updating"
      }: ${record} ${existing.content} -> ${ip}`,
    );
  } else {
    log(
      `${dryRun ? "would create" : "creating"}: ${record} -> ${ip} (DNS-only)`,
    );
  }
  if (dryRun) return;

  const rawTtl = config.ttl.trim();
  const ttl = Number(rawTtl);
  if (!/^[+-]?\d+$/.test(rawTtl) || !Number.isSafeInteger(ttl)) {
    throw new Error(`invalid CF_TTL: ${config.ttl}`);
  }
  const payload = { content: ip, ttl, proxied: false };
  if (existing) {
    await api(
      "PATCH",
      `${records}/${encodeURIComponent(existing.id)}`,
      payload,
    );
  } else {
    await api("POST", records, { type: "A", name: record, ...payload });
  }
}

export function parseConfig(text: string, path: string): Config {
  const values = parseEnv(text);
  const required = (key: string) => {
    const value = values[key];
    if (!value) throw new Error(`${key} not set in ${path}`);
    return value;
  };
  return {
    token: required("CF_API_TOKEN"),
    zone: required("CF_ZONE"),
    record: required("CF_RECORD"),
    ttl: values.CF_TTL ?? "300",
  };
}

async function publicIpv4(fetcher: Fetch): Promise<string> {
  for (const url of ipSources) {
    try {
      const response = await fetcher(url, {
        signal: AbortSignal.timeout(10_000),
      });
      if (!response.ok) {
        await response.body?.cancel();
        continue;
      }
      let body = (await response.text()).trim();
      if (url.endsWith("/trace")) {
        const ip = body.split(/\r?\n/).find((line) => line.startsWith("ip="));
        if (ip) body = ip.slice(3);
      }
      const candidate = body.split(/\s+/, 1)[0];
      if (isRoutableIpv4(candidate)) return candidate;
    } catch {
      // Try the next source on a network or response-body failure.
    }
  }
  throw new Error(
    "could not determine a routable public IPv4 from any source " +
      "(if every source returned a 100.64.x.x address, you are behind " +
      "ISP CGNAT and inbound port forwarding cannot work)",
  );
}

function selftest(): void {
  const accepted = ["179.34.112.226", "8.8.8.8", "1.1.1.1", "200.160.0.1"];
  const rejected = [
    "100.64.0.1",
    "10.0.0.5",
    "192.168.1.66",
    "172.16.4.1",
    "127.0.0.1",
    "169.254.1.1",
    "not-an-ip",
    "999.1.1.1",
    "",
  ];
  for (const ip of accepted) {
    if (!isRoutableIpv4(ip)) throw new Error(`${ip} should be accepted`);
  }
  for (const ip of rejected) {
    if (isRoutableIpv4(ip)) throw new Error(`${ip} should be rejected`);
  }
  console.log(
    `selftest OK: ${accepted.length} accepted, ${rejected.length} rejected`,
  );
}

export function isRoutableIpv4(ip: string): boolean {
  if (!isIPv4(ip)) return false;
  const [a, b] = ip.split(".").map(Number);
  return a !== 0 && a !== 127 && a < 224 && a !== 10 &&
    !(a === 172 && b >= 16 && b <= 31) &&
    !(a === 192 && b === 168) && !(a === 169 && b === 254) &&
    !(a === 100 && b >= 64 && b <= 127);
}
