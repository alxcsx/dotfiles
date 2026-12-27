// Compact local CPU, RAM and root-disk usage for the Agents sidebar.
// Polling stops while the block or window is hidden. Sampling uses one
// short-lived shell per tick; without /proc (macOS) only the disk is shown.

import { div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { checking, exec, layout, theme, window } from "herdr";
import { DEFAULT_SIDEBAR_WIDTH, SIDEBAR, expanded, findNode, shown } from "./sidebar.js";

const POLL_MS = 10000;
const SAMPLER = `head -n 1 /proc/stat 2>/dev/null
grep -E '^Mem(Total|Available):' /proc/meminfo 2>/dev/null
LC_ALL=C df -Pk /`;

export class MachineStats {
  init(_props, cx) {
    this.polling = false;
    this.previousCpu = null;
    this.data = { cpu: undefined, ram: undefined, disk: undefined };
    if (checking()) return;
    cx.timer.after(0, (cx) => this.poll(cx));
    cx.timer.every(POLL_MS, (cx) => this.poll(cx));
  }

  visible(root) {
    const sidebar = findNode(root, SIDEBAR.id);
    return !!sidebar
      && !sidebar.hidden
      && expanded(sidebar.size?.px ?? DEFAULT_SIDEBAR_WIDTH)
      && shown(root, "machine-stats");
  }

  poll(cx) {
    if (checking() || this.polling) return;
    if (!window()?.visible || !this.visible(layout())) return;
    this.polling = true;
    cx.spawn(async (cx) => {
      try {
        const result = await exec("sh", ["-c", SAMPLER], { timeout: 5000 });
        if (result.code !== 0) throw new Error(result.stderr || "local stats unavailable");
        const sample = parseSample(result.stdout);
        this.data.cpu = sample.cpu ? cpuPercent(this.previousCpu, sample.cpu) ?? undefined : null;
        this.previousCpu = sample.cpu;
        this.data.ram = ramPercent(sample.ram);
        this.data.disk = diskPercent(sample.disk);
      } catch (_error) {
        this.previousCpu = null;
        this.data = { cpu: null, ram: null, disk: null };
      }
      this.polling = false;
      cx.notify();
    });
  }

  render() {
    const t = theme();
    if (!this.visible(layout())) return div().size_full().overflow_hidden();
    return h_flex()
      .size_full()
      .px(8)
      .py(2)
      .gap(4)
      .items_center()
      .justify_center()
      .overflow_hidden()
      .border_t(1)
      .border_b(1)
      .border_color(t.border)
      .bg(t.surface)
      .children([
        metric("CPU", formatMetric(this.data.cpu), t),
        metric("RAM", formatMetric(this.data.ram), t),
        metric("Disk /", formatMetric(this.data.disk), t),
      ]);
  }
}

function parseSample(text) {
  const num = (pattern) => Number(text.match(pattern)?.[1] ?? NaN);
  // user, nice, system, idle, iowait, irq, softirq, steal. Guest fields are already in user and nice.
  const core = text.match(/^cpu +(.+)$/m)?.[1].trim().split(/ +/).slice(0, 8).map(Number) ?? [];
  const ram = { total_kib: num(/^MemTotal: +(\d+)/m), available_kib: num(/^MemAvailable: +(\d+)/m) };
  // Size, used, available, capacity and mount point end the df line.
  const disk = text.match(/ (\d+) +(\d+) +\d+% +\/$/m);
  return {
    cpu: core.length >= 4 ? { total: core.reduce((s, v) => s + v, 0), idle: core[3] + (core[4] ?? 0) } : null,
    ram: ram.total_kib && ram.available_kib >= 0 ? ram : null,
    disk: disk ? { used: Number(disk[1]), available: Number(disk[2]) } : null,
  };
}

function cpuPercent(prev, curr) {
  if (!prev || !curr) return null;
  const totalDelta = curr.total - prev.total;
  const idleDelta = curr.idle - prev.idle;
  if (!Number.isFinite(totalDelta) || !Number.isFinite(idleDelta) || totalDelta <= 0 || idleDelta < 0) return null;
  return clampPercent(((totalDelta - idleDelta) / totalDelta) * 100);
}

function ramPercent(ram) {
  if (!ram || ram.total_kib <= 0 || ram.available_kib < 0) return null;
  return clampPercent(((ram.total_kib - Math.min(ram.total_kib, ram.available_kib)) / ram.total_kib) * 100);
}

function diskPercent(disk) {
  if (!disk || disk.used < 0 || disk.available < 0) return null;
  const usable = disk.used + disk.available;
  return usable > 0 ? clampPercent((disk.used / usable) * 100) : null;
}

const clampPercent = (value) => Number.isFinite(value) ? Math.max(0, Math.min(100, Math.round(value))) : null;

const formatMetric = (value) => value === undefined ? "—" : value === null ? "Unavailable" : `${value}%`;

function metric(label, value, t) {
  return v_flex()
    .flex_1()
    .h_full()
    .min_w(0)
    .items_center()
    .justify_center()
    .gap(0)
    .child(div().text_size(10).text_color(t.muted).child(label))
    .child(div().text_size(12).text_color(t.foreground).child(value));
}
