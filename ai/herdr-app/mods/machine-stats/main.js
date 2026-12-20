// Compact local CPU, RAM and root-disk usage for the Agents sidebar.
// Polling stops while the block or window is hidden. Sampling uses one
// short-lived Python process per tick and has no external dependencies.

import { View, div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { exec, checking, theme, window, layout } from "herdr";

const POLL_MS = 10000;

const SAMPLER = String.raw`
import json
import os
import sys

result = {"cpu": None, "ram": None, "disk": None}

if sys.platform.startswith("linux"):
    try:
        with open("/proc/stat", "r", encoding="ascii") as source:
            for line in source:
                if line.startswith("cpu "):
                    fields = line.split()
                    values = [int(value) for value in fields[1:]]
                    if len(values) >= 4:
                        # user, nice, system, idle, iowait, irq, softirq, steal.
                        # guest and guest_nice are already included in user/nice,
                        # so they are deliberately excluded from both totals.
                        core = values[:8]
                        idle = values[3] + (values[4] if len(values) > 4 else 0)
                        result["cpu"] = {"total": sum(core), "idle": idle}
                    break
    except (OSError, ValueError):
        pass

    try:
        mem = {}
        with open("/proc/meminfo", "r", encoding="ascii") as source:
            for line in source:
                fields = line.split()
                if len(fields) >= 2:
                    mem[fields[0].rstrip(":")] = int(fields[1])
        if "MemTotal" in mem and "MemAvailable" in mem:
            result["ram"] = {
                "total_kib": mem["MemTotal"],
                "available_kib": mem["MemAvailable"],
            }
    except (OSError, ValueError):
        pass

try:
    stat = os.statvfs("/")
    fragment = stat.f_frsize or stat.f_bsize
    total = stat.f_blocks * fragment
    available = stat.f_bavail * fragment
    used = (stat.f_blocks - stat.f_bfree) * fragment
    if total >= 0 and available >= 0 and used >= 0:
        result["disk"] = {"total": total, "used": used, "available": available}
except (OSError, AttributeError, OverflowError):
    pass

print(json.dumps(result, separators=(",", ":")))
`;

function clampPercent(value) {
  if (!Number.isFinite(value)) return null;
  return Math.max(0, Math.min(100, Math.round(value)));
}

export function calculateCpuPercent(previous, current) {
  if (!previous || !current) return null;
  const previousTotal = Number(previous.total);
  const currentTotal = Number(current.total);
  const previousIdle = Number(previous.idle);
  const currentIdle = Number(current.idle);
  if (![previousTotal, currentTotal, previousIdle, currentIdle].every(Number.isFinite)) return null;
  const totalDelta = currentTotal - previousTotal;
  const idleDelta = currentIdle - previousIdle;
  if (totalDelta <= 0 || idleDelta < 0) return null;
  return clampPercent((totalDelta - idleDelta) / totalDelta * 100);
}

export function parseProcStat(text) {
  for (const line of String(text ?? "").split(/\r?\n/)) {
    if (!line.startsWith("cpu ")) continue;
    const fields = line.trim().split(/\s+/);
    const values = fields.slice(1).map(Number);
    if (values.length < 4 || !values.slice(0, 8).every(Number.isFinite)) return null;
    const core = values.slice(0, 8);
    const idle = values[3] + (values[4] ?? 0);
    return { total: core.reduce((sum, value) => sum + value, 0), idle };
  }
  return null;
}

export function calculateRamPercent(ram) {
  if (!ram) return null;
  const total = Number(ram.total_kib);
  const available = Number(ram.available_kib);
  if (!Number.isFinite(total) || !Number.isFinite(available) || total <= 0 || available < 0) return null;
  return clampPercent((total - Math.min(total, available)) / total * 100);
}

export function parseMeminfo(text) {
  const values = {};
  for (const line of String(text ?? "").split(/\r?\n/)) {
    const fields = line.trim().split(/\s+/);
    if (fields.length >= 2 && /^\d+$/.test(fields[1])) values[fields[0].replace(/:$/, "")] = Number(fields[1]);
  }
  if (!Number.isFinite(values.MemTotal) || !Number.isFinite(values.MemAvailable)) return null;
  return { total_kib: values.MemTotal, available_kib: values.MemAvailable };
}

export function calculateDiskPercent(disk) {
  if (!disk) return null;
  const used = Number(disk.used);
  const available = Number(disk.available);
  if (!Number.isFinite(used) || !Number.isFinite(available) || used < 0 || available < 0) return null;
  const usable = used + available;
  if (usable <= 0) return null;
  return clampPercent(used / usable * 100);
}

function findNode(node, id) {
  if (node?.id === id) return node;
  for (const child of node?.children ?? []) {
    const found = findNode(child, id);
    if (found) return found;
  }
  return null;
}

function shown(node, id) {
  return !!node && !node.hidden && (node.id === id || !!node.children?.some((child) => shown(child, id)));
}

function metric(label, value, t) {
  return v_flex()
    .flex_1()
    .h_full()
    .min_w(0)
    .items_center()
    .justify_center()
    .gap(0)
    .child(div().text_size(9).text_color(t.muted).child(label))
    .child(div().text_size(11).text_color(t.foreground).child(value));
}

export default class MachineStats extends View {
  init(_props, cx) {
    this.polling = false;
    this.previousCpu = null;
    this.data = { cpu: null, ram: null, disk: null };
    this.cpuStatus = "calculating";
    this.ramStatus = "calculating";
    this.diskStatus = "calculating";
    if (checking()) return;
    cx.timer.every(POLL_MS, (timerCx) => this.poll(timerCx));
    this.poll(cx);
  }

  visible(root) {
    const sidebar = findNode(root, "sidebar");
    const width = sidebar?.size?.px ?? 268;
    return !!window()?.visible
      && !!sidebar
      && !sidebar.hidden
      && width >= 160
      && shown(root, "machine-stats");
  }

  poll(cx) {
    if (checking() || this.polling) return;
    const root = layout();
    if (!this.visible(root)) return;

    this.polling = true;
    cx.spawn(async (sampleCx) => {
      try {
        const result = await exec("python3", ["-c", SAMPLER], { timeout: 5000 });
        if (result.code !== 0) throw new Error(result.stderr || "local stats unavailable");
        const sample = JSON.parse(result.stdout);

        if (sample.cpu && Number.isFinite(Number(sample.cpu.total)) && Number.isFinite(Number(sample.cpu.idle))) {
          const currentCpu = { total: Number(sample.cpu.total), idle: Number(sample.cpu.idle) };
          if (this.previousCpu) {
            const percent = calculateCpuPercent(this.previousCpu, currentCpu);
            this.data.cpu = percent;
            this.cpuStatus = percent === null ? "calculating" : "ready";
          } else {
            this.data.cpu = null;
            this.cpuStatus = "calculating";
          }
          this.previousCpu = currentCpu;
        } else {
          this.previousCpu = null;
          this.data.cpu = null;
          this.cpuStatus = "unavailable";
        }

        const ramPercent = calculateRamPercent(sample.ram);
        this.data.ram = ramPercent;
        this.ramStatus = ramPercent === null ? "unavailable" : "ready";

        const diskPercent = calculateDiskPercent(sample.disk);
        this.data.disk = diskPercent;
        this.diskStatus = diskPercent === null ? "unavailable" : "ready";
      } catch (_error) {
        this.previousCpu = null;
        this.data = { cpu: null, ram: null, disk: null };
        this.cpuStatus = "unavailable";
        this.ramStatus = "unavailable";
        this.diskStatus = "unavailable";
      }
      this.polling = false;
      sampleCx.notify();
    });
  }

  render(_cx) {
    const t = theme();
    const root = layout();
    if (!this.visible(root)) return div().size_full().overflow_hidden();

    const cpu = this.cpuStatus === "unavailable"
      ? "Unavailable"
      : this.cpuStatus === "ready" && this.data.cpu !== null
        ? `${this.data.cpu}%`
        : "—";
    const ram = this.ramStatus === "unavailable"
      ? "Unavailable"
      : this.ramStatus === "ready" && this.data.ram !== null
        ? `${this.data.ram}%`
        : "—";
    const disk = this.diskStatus === "unavailable"
      ? "Unavailable"
      : this.diskStatus === "ready" && this.data.disk !== null
        ? `${this.data.disk}%`
        : "—";

    return h_flex()
      .size_full()
      .px(8)
      .py(4)
      .gap(4)
      .items_center()
      .justify_center()
      .overflow_hidden()
      .rounded(6)
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .children([
        metric("CPU", cpu, t),
        metric("RAM", ram, t),
        metric("Disk /", disk, t),
      ]);
  }
}
