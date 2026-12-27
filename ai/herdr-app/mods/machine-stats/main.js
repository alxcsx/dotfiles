// Compact local CPU, RAM and root-disk usage for the Agents sidebar.
// Polling stops while the block or window is hidden. Sampling uses one
// short-lived shell per tick; without /proc (macOS) only the disk is shown.

import { View, div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { exec, checking, theme, window, layout } from "herdr";

const POLL_MS = 10000;

export default class MachineStats extends View {
  init(_props, cx) {
    this.polling = false;
    this.previousCpu = null;
    this.data = { cpu: undefined, ram: undefined, disk: undefined };
    if (checking()) return;
    cx.timer.every(POLL_MS, (timerCx) => this.poll(timerCx));
    this.poll(cx);
  }

  visible(root) {
    const sidebar = findNode(root, "sidebar");
    const width = sidebar?.size?.px ?? 268;
    return !!sidebar
      && !sidebar.hidden
      && width >= 160
      && shown(root, "machine-stats");
  }

  poll(cx) {
    if (checking() || this.polling) return;
    const root = layout();
    if (!window()?.visible || !this.visible(root)) return;

    this.polling = true;
    cx.spawn(async (sampleCx) => {
      try {
        const result = await exec("sh", ["-c", SAMPLER], { timeout: 5000 });
        if (result.code !== 0) throw new Error(result.stderr || "local stats unavailable");
        const sample = parseSample(result.stdout);

        this.data.cpu = sample.cpu ? calculateCpuPercent(this.previousCpu, sample.cpu) ?? undefined : null;
        this.previousCpu = sample.cpu;
        this.data.ram = calculateRamPercent(sample.ram);
        this.data.disk = calculateDiskPercent(sample.disk);
      } catch (_error) {
        this.previousCpu = null;
        this.data = { cpu: null, ram: null, disk: null };
      }
      this.polling = false;
      sampleCx.notify();
    });
  }

  render(_cx) {
    const t = theme();
    const root = layout();
    if (!this.visible(root)) return div().size_full().overflow_hidden();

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

export function calculateRamPercent(ram) {
  if (!ram) return null;
  const total = Number(ram.total_kib);
  const available = Number(ram.available_kib);
  if (!Number.isFinite(total) || !Number.isFinite(available) || total <= 0 || available < 0) return null;
  return clampPercent((total - Math.min(total, available)) / total * 100);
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

const SAMPLER = `head -n 1 /proc/stat 2>/dev/null
grep -E '^Mem(Total|Available):' /proc/meminfo 2>/dev/null
LC_ALL=C df -Pk /`;

export function parseSample(text) {
  const number = (pattern) => Number(text.match(pattern)?.[1] ?? NaN);
  // user, nice, system, idle, iowait, irq, softirq, steal. The guest fields
  // after them are already included in user and nice.
  const core = text.match(/^cpu +(.+)$/m)?.[1].trim().split(/ +/).slice(0, 8).map(Number) ?? [];
  const ram = { total_kib: number(/^MemTotal: +(\d+)/m), available_kib: number(/^MemAvailable: +(\d+)/m) };
  // Size, used, available, capacity and mount point end the df line.
  const disk = text.match(/ (\d+) +(\d+) +\d+% +\/$/m);
  return {
    cpu: core.length >= 4 ? { total: core.reduce((sum, value) => sum + value, 0), idle: core[3] + (core[4] ?? 0) } : null,
    ram: ram.total_kib && ram.available_kib >= 0 ? ram : null,
    disk: disk ? { used: Number(disk[1]), available: Number(disk[2]) } : null,
  };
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

function clampPercent(value) {
  if (!Number.isFinite(value)) return null;
  return Math.max(0, Math.min(100, Math.round(value)));
}
