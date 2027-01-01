// Run detail dialog for a delegated agent run: metadata, acceptance checks,
// report text, and live controls. Herdr closes dialogs on Esc by itself.

import { div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { checking, closeOverlay, exec, props, run, theme } from "herdr";
import { chip, errorText, execJson } from "./kit.js";

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

// $1 report file, $2 name for the copy, $3 report text.
const OPEN_REPORT = `file="$1"
if [ ! -f "$file" ]; then
  dir="\${XDG_RUNTIME_DIR:-\${TMPDIR:-/tmp}}/agent-reports"
  mkdir -p "$dir" && file="$dir/$2.md" && printf '%s\\n' "$3" > "$file" || exit
fi
exec emacsclient -n -r "$file"`;

export class RunView {
  init(_props, cx) {
    this.run = props()?.run;
    this.commandError = "";
    this.loading = false;
    if (checking()) return;
    cx.timer.after(0, (cx) => this.refresh(cx));
    cx.timer.every(5000, (cx) => this.refresh(cx));
  }

  refresh(cx) {
    if (checking() || this.loading) return;
    this.loading = true;
    cx.spawn(async (cx) => {
      try {
        const data = await execJson("agent-board", ["--json"], { timeout: 90000 });
        const fresh = uniqueRuns(data.runs).find((c) =>
          c.id === this.run.id || (!c.id && c.address === this.run.address));
        if (fresh) this.run = { ...this.run, ...fresh };
      } catch (_error) {
        // Keep the initial snapshot visible when a refresh fails.
      }
      this.loading = false;
      cx.notify();
    });
  }

  openReport(cx) {
    cx.spawn(async (cx) => {
      try {
        const result = await exec("sh", openReportArgs(this.run), { on: null });
        this.commandError = result.code === 0 ? "" : result.stderr.trim() || result.stdout.trim()
          || `sh exited with code ${result.code}`;
      } catch (error) {
        this.commandError = String(error);
      }
      cx.notify();
    });
  }

  render() {
    const t = theme();
    const item = this.run;
    const live = isLiveRun(item);
    const acceptance = item.acceptance;
    const acceptanceRows = [];
    if (acceptance) {
      acceptanceRows.push(detailRow("Acceptance", `${acceptance.passed ?? 0}/${acceptance.total ?? 0} passed`, t));
      for (const result of acceptance.results ?? []) {
        const status = ["passed", "failed", "timed_out", "skipped"].includes(result.status)
          ? result.status.replace(/_/g, " ") : (result.status ?? "unknown");
        acceptanceRows.push(detailRow(`#${result.index ?? "?"} ${status}`, result.command ?? "No command recorded", t));
      }
    } else {
      acceptanceRows.push(detailRow("Acceptance",
        Number.isFinite(item.accept_n) ? `${item.accept_n} planned` : "No telemetry", t));
    }

    const historical = !live;
    const summaryOnly = historical && !item.report && !item.report_path && !acceptance
      && item.grade == null && item.exit_code == null;
    const historyNotice = summaryOnly ? "Historical summary only; detailed telemetry is absent."
      : historical && !acceptance ? "Detailed acceptance telemetry is absent." : "";

    const body = [
      this.commandError ? errorText(this.commandError) : null,
      historyNotice ? div().text_size(11).text_color(t.dim).child(historyNotice) : null,
      detailRow("State", readableRunState(item), t),
      detailRow("Task", item.task, t),
      detailRow("Role", item.role, t),
      detailRow("Model", item.model, t),
      detailRow("Kits", item.kit?.replaceAll(",", ", "), t),
      detailRow("Project", item.project || item.project_id, t),
      detailRow("Worktree", item.worktree, t),
      detailRow("CWD", item.cwd, t),
      detailRow("Parent", item.parent, t),
      detailRow("Started", epochText(item.started_at), t),
      detailRow("Ended", epochText(item.ended_at), t),
      detailRow("Duration", durationText(item.started_at, item.ended_at), t),
      detailRow("Delivery", item.delivery === "sent" ? "Sent" : item.delivery === "saved" ? "Saved" : "Unknown", t),
      detailRow("Grade", item.grade, t),
      detailRow("Exit code", item.exit_code, t),
      detailRow("Report path", item.report_path, t),
      ...acceptanceRows,
      v_flex()
        .gap(4)
        .child(div().font_semibold().text_size(12).text_color(t.muted).child("Report"))
        .child(div().w_full().whitespace_normal().text_color(t.foreground).child(
          typeof item.report === "string" && item.report.trim()
            ? item.report
            : (historical ? "No report recorded." : "Report pending or unavailable."),
        )),
    ].filter(Boolean);

    const close = () => closeOverlay(props()?.overlay);
    const header = [
      div().flex_1().min_w(0).font_semibold().truncate().child(item.name || item.task || "Run details"),
    ];
    if (live) {
      header.push(
        chip(`detail-open-${item.address}`, "Open", () => {
          close();
          run("agent.focus", { terminal: item.address });
        }),
        chip(`detail-peek-${item.address}`, "Peek", () => {
          close();
          run("terminal.peek", { terminal: item.address });
        }),
        chip(`detail-stop-${item.address}`, "Stop", () => run("terminal.kill", { terminal: item.address })),
      );
    }
    if (hasReport(item)) {
      header.push(chip("detail-report", "Open in Emacs", (_e, cx) => this.openReport(cx), { active: true }));
    }
    header.push(chip("close-run-detail", "Close", close));

    return v_flex()
      .id("agent-board-run-detail")
      .size_full()
      .min_h(0)
      .bg(t.popover)
      .text_size(13)
      .child(h_flex().flex_none().px(14).py(8).gap(8).items_center()
        .border_b(1).border_color(t.border).children(header))
      .child(v_flex().id("agent-board-run-detail-text").flex_1().min_h(0).p(14).gap(10)
        .overflow_y_scrollbar().children(body));
  }
}

// Children without a report file only have its text, so Emacs gets a temporary copy.
export function openReportArgs(item) {
  const name = String(item.id ?? item.name).replace(/[^\w-]/g, "_");
  return ["-c", OPEN_REPORT, "sh", item.report_path ?? "", name, item.report ?? ""];
}

export const isLiveRun = (item) => Boolean(item?.address);

export const hasReport = (item) => Boolean(item?.report_path || item?.report?.trim());

export function readableRunState(item) {
  const state = String(item?.state ?? "").toLowerCase();
  if (state === "blocked") return "Waiting";
  return state ? state.replace(/_/g, " ").replace(/\b\w/g, (c) => c.toUpperCase()) : "Unknown";
}

export function uniqueRuns(runs) {
  const seen = new Set();
  return (runs ?? []).filter((item) => {
    const key = item?.id ? `id:${item.id}` : `snapshot:${item?.name}:${item?.started_at}:${item?.task}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

function detailRow(label, value, t) {
  if (value === undefined || value === null || value === "") return null;
  return h_flex()
    .gap(8)
    .items_start()
    .child(div().w(100).flex_none().text_size(11).text_color(t.dim).child(label))
    .child(div().flex_1().min_w(0).whitespace_normal().text_color(t.foreground).child(String(value)));
}

function epochText(at) {
  if (!Number.isFinite(at) || at <= 0) return "";
  const d = new Date(at * 1000);
  const pad = (v) => String(v).padStart(2, "0");
  return `${MONTHS[d.getMonth()]} ${d.getDate()}, ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function durationText(started, ended) {
  if (!Number.isFinite(started) || started <= 0) return "";
  const finish = Number.isFinite(ended) && ended > 0 ? ended : Date.now() / 1000;
  const seconds = Math.max(0, Math.floor(finish - started));
  if (seconds < 60) return `${seconds}s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
  return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m`;
}
