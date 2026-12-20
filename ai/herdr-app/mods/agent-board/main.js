// Board for the agent system: permissions, questions, tasks, usage, reports.
// All data comes from `agent-board --json`; this file only draws it.
// Toggle with ctrl-shift-a. Keys: r refresh, Esc close.

import { View, div, svg } from "gpui-kit";
import { v_flex, h_flex } from "gpui-base";
import { agents, exec, run, notify, checking, props, openOverlay, closeOverlay, setBadge, shared, setShared, theme, window, layout } from "herdr";

const EMPTY = { usage: { rows: [], economy: "unknown" }, tasks: [], waiting: [], permissions: [], history: [], runs: [] };
const SIZES = {
  buttonHeight: 24,
  buttonIcon: 24,
  buttonText: 12,
  buttonIconText: 17,
  cardPadding: 8,
  cardGap: 8,
  cardRadius: 8,
  cardTextGap: 4,
  pillText: 11,
  boardHeaderHeight: 40,
  boardHeaderPadding: 12,
  bodyPadding: 12,
  bodyGap: 12,
  boardRadius: 8,
};

const USAGE_SIZES = {
  rowGap: 2,
  rowPaddingX: 8,
  rowPaddingY: 6,
  windowGap: 2,
  windowTopPadding: 2,
  providerText: 13,
  detailText: 10,
  progressHeight: 8,
};

// Backend provider keys stay unchanged; only their labels are presentation-specific.

const PROVIDER_NAMES = {
  omp: "OpenCode GO",
  codex: "Codex",
  copilot: "Copilot",
  agy: "AGY-Gemini",
  "agy-3p": "AGY-Claude",
  claude: "Claude",
  llamacpp: "Llama.Cpp",
};

function providerDisplayName(row) {
  const mappedName = PROVIDER_NAMES[row.name];
  return typeof mappedName === "string"
    ? mappedName
    : row.display_name ?? row.name;
}

const clip = (text, size) => {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  return flat.length > size ? `${flat.slice(0, size - 1)}…` : flat;
};

function shown(node, id) {
  return !!node && !node.hidden && (node.id === id || !!node.children?.some((child) => shown(child, id)));
}

function relativeTime(at, now) {
  if (!Number.isFinite(at) || at <= 0) return "";
  const seconds = Math.max(0, Math.floor(now - at));
  if (seconds < 60) return "just now";
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ago`;
  return `${Math.floor(seconds / 86400)}d ago`;
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function resetText(window, now) {
  if (!window.resets_in) return "";
  if (window.reset_epoch - now <= 86400) return window.resets_in;
  const date = new Date(window.reset_epoch * 1000);
  const hour = String(date.getHours()).padStart(2, "0");
  const minute = String(date.getMinutes()).padStart(2, "0");
  return `${window.resets_in} · ${MONTHS[date.getMonth()]} ${date.getDate()}, ${hour}:${minute}`;
}

function epochText(at) {
  if (!Number.isFinite(at) || at <= 0) return "";
  const date = new Date(at * 1000);
  const pad = (value) => String(value).padStart(2, "0");
  return `${MONTHS[date.getMonth()]} ${date.getDate()}, ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

function durationText(started, ended) {
  if (!Number.isFinite(started) || started <= 0) return "";
  const finish = Number.isFinite(ended) && ended > 0 ? ended : Date.now() / 1000;
  const seconds = Math.max(0, Math.floor(finish - started));
  if (seconds < 60) return `${seconds}s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  return `${hours}h ${minutes}m`;
}

function readableRunState(run) {
  const state = String(run?.state ?? "").toLowerCase();
  const names = {
    working: "Working", running: "Running", blocked: "Waiting",
    reported: "Reported", closed: "Closed", exited: "Exited", unknown: "Unknown",
  };
  if (names[state]) return names[state];
  return state ? state.replace(/_/g, " ").replace(/\b\w/g, (c) => c.toUpperCase()) : "Unknown";
}

function isLiveRun(run) {
  return Boolean(run?.address);
}

function deliveryText(delivery) {
  if (delivery === "sent") return "Sent";
  if (delivery === "saved") return "Saved";
  if (delivery === "unknown") return "Unknown";
  return "Unknown";
}

function uniqueRuns(runs) {
  const seen = new Set();
  return (runs ?? []).filter((run) => {
    const key = run?.id ? `id:${run.id}` : `snapshot:${run?.name}:${run?.started_at}:${run?.task}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

export default class AgentBoard extends View {
  init(_props, cx) {
    const p = props();
    this.entry = p?.entry;
    this.run = p?.run;
    this.docked = !!p?.docked;
    this.nextRefresh = 0;
    this.handle = cx.focus_handle();
    if (!this.docked && !checking()) this.handle.focus();
    if (this.entry) return;
    if (this.run) {
      cx.timer.every(5000, (detailCx) => this.refreshRunDetail(detailCx));
      this.refreshRunDetail(cx);
      return;
    }
    this.data = EMPTY;
    this.loadError = "";
    this.commandError = "";
    this.loading = false;
    this.seen = null;
    this.lastAgentsSig = null;
    if (checking()) return;
    cx.timer.every(5000, (cx) => {
      if (this.docked) this.refreshDock(cx);
      else if (window()?.visible) this.refresh(cx);
    });
    if (!this.docked) this.refresh(cx, false);
  }

  syncAgents(cx) {
    if (checking()) return;
    const sig = agents().map((a) => `${a.address}:${a.status}:${a.seq}`).join(",");
    if (this.lastAgentsSig !== null && this.lastAgentsSig !== sig) {
      if (this.docked) {
        if (window()?.visible && shown(layout(), "board")) this.refresh(cx, false);
      } else if (window()?.visible) {
        this.refresh(cx, false);
      }
    }
    this.lastAgentsSig = sig;
  }

  refreshDock(cx, repaint = true) {
    if (!window()?.visible || !shown(layout(), "board")) {
      this.nextRefresh = 0;
    } else if (!this.loading && Date.now() >= this.nextRefresh) {
      this.refresh(cx, repaint);
    }
  }

  dismiss() {
    if (this.docked) {
      run("layout.hide", { id: "board" });
    } else {
      closeOverlay(props()?.overlay);
    }
  }

  refresh(cx, repaint = true) {
    if (this.loading) return;
    this.nextRefresh = Date.now() + 5000;
    this.loading = true;
    if (repaint) cx.notify();
    cx.spawn(async (cx) => {
      try {
        const result = await exec("agent-board", ["--json"], { timeout: 90000 });
        if (result.code !== 0) throw new Error(result.stderr || "agent-board failed");
        this.data = JSON.parse(result.stdout);
        this.loadError = "";
        if (!this.docked) this.announce();
      } catch (error) {
        this.loadError = String(error);
      }
      if (this.nextRefresh) this.nextRefresh = Date.now() + 5000;
      this.loading = false;
      cx.notify();
    });
  }

  refreshRunDetail(cx) {
    if (checking() || this.detailLoading) return;
    this.detailLoading = true;
    cx.spawn(async (detailCx) => {
      try {
        const result = await exec("agent-board", ["--json"], { timeout: 90000 });
        if (result.code === 0) {
          const data = JSON.parse(result.stdout);
          const fresh = uniqueRuns(data.runs ?? []).find((candidate) =>
            candidate.id === this.run.id || (!candidate.id && candidate.address === this.run.address));
          if (fresh) this.run = { ...this.run, ...fresh };
        }
      } catch (_error) {
        // Keep the initial snapshot visible when a refresh fails.
      }
      this.detailLoading = false;
      detailCx.notify();
    });
  }

  // Herdr already announces blocked agents; permission requests are ours.
  announce() {
    const ids = this.data.permissions.map((p) => p.id);
    // In the agents layout the strip sends these, even with the board closed.
    if (this.seen && shared("layout") !== "agents") {
      for (const p of this.data.permissions.filter((p) => !this.seen.includes(p.id)))
        notify({ title: `Permission: ${p.tag}`, body: clip(p.detail, 120), level: "warning" });
    }
    this.seen = ids;
    const count = ids.length + this.data.waiting.length;
    setBadge(count ? String(count) : null);
  }

  command(program, args, cx) {
    cx.spawn(async (cx) => {
      try {
        const result = await exec(program, args);
        this.commandError = result.code === 0 ? "" : result.stderr.trim() || result.stdout.trim()
          || `${program} exited with code ${result.code}`;
      } catch (error) {
        this.commandError = String(error);
      }
      this.refresh(cx, false);
      cx.notify();
    });
  }

  focusControl(_e, cx) {
    this.handle.focus();
    cx.stop_propagation();
  }

  button(id, label, primary, onClick, icon) {
    const t = theme();
    return h_flex()
      .id(id)
      .h(SIZES.buttonHeight)
      .when(Boolean(icon), (el) => el
        .w(SIZES.buttonIcon)
        .accessibility_label(label)
        .tooltip(label))
      .when(!icon, (el) => el.px(8))
      .flex_none()
      .items_center()
      .justify_center()
      .rounded(4)
      .border_1()
      .border_color(primary ? t.solid : t.border)
      .bg(primary ? t.solid : t.raised)
      .text_color(primary ? t.solid_foreground : t.foreground)
      .text_size(SIZES.buttonText)
      .cursor_pointer()
      .hover((s) => s.bg(primary ? t.solid : t.hover).opacity(primary ? 0.85 : 1))
      .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
      .on_click(onClick)
      .child(icon
        ? div().text_size(SIZES.buttonIconText).child(icon)
        : label);
  }

  cardHeading(title, status, color) {
    const t = theme();
    return h_flex()
      .gap(4)
      .items_center()
      .child(div()
        .flex_1()
        .min_w(0)
        .truncate()
        .font_medium()
        .text_color(t.foreground)
        .child(title))
      .when(Boolean(status), (el) => el.child(div()
        .max_w("50%")
        .px(4)
        .truncate()
        .rounded_full()
        .bg(t.background)
        .text_size(SIZES.pillText)
        .text_color(color)
        .child(status)));
  }

  card(id, title, detail, status, color, buttons = []) {
    const t = theme();
    return h_flex()
      .id(id)
      .flex_none()
      .p(SIZES.cardPadding)
      .gap(SIZES.cardGap)
      .items_center()
      .rounded(SIZES.cardRadius)
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .child(v_flex()
        .flex_1()
        .min_w(0)
        .gap(SIZES.cardTextGap)
        .child(this.cardHeading(title, status, color))
        .when(Boolean(detail), (el) => el.child(div()
          .text_size(SIZES.pillText)
          .text_color(t.muted)
          .child(detail))))
      .children(buttons);
  }

  sectionHeader(key, title, trailing, foldable, folded, actions = []) {
    const t = theme();
    return h_flex()
      .id(key)
      .gap(8)
      .items_center()
      .when(foldable, (el) => el
        .h(26)
        .px(4)
        .rounded(5)
        .cursor_pointer()
        .accessibility_label(`${folded ? "Expand" : "Collapse"} ${title}`)
        .hover((s) => s.bg(t.hover))
        .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
        .on_click(() => setShared(key, !folded))
        .child(svg(`mods/workspace-chrome/chevron-${folded ? "right" : "down"}.svg`)
          .size(11)
          .flex_none()
          .text_color(t.muted)))
      .child(div()
        .flex_1()
        .font_semibold()
        .text_size(12)
        .text_color(t.muted)
        .child(title))
      .children(actions)
      .when(Boolean(trailing), (el) => el.child(div()
        .flex_none()
        .text_size(SIZES.pillText)
        .text_color(t.dim)
        .child(trailing)));
  }

  section(title, trailing, cards, foldable = false, actions = []) {
    // Folded card builders stay lazy so closed sections do no render work.
    const key = `agent-board.fold.${title}`;
    const folded = foldable && shared(key) === true;
    return v_flex()
      .flex_none()
      .gap(4)
      .child(this.sectionHeader(key, title, trailing, foldable, folded, actions))
      .when(!folded, (el) => el.children(cards()));
  }

  usageWindow(window, now, color) {
    const t = theme();
    const used = window.used_percent;
    const width = Math.max(0, Math.min(100, used));
    const reset = resetText(window, now);
    return v_flex()
      .gap(USAGE_SIZES.windowGap)
      .pt(USAGE_SIZES.windowTopPadding)
      .child(h_flex()
        .gap(8)
        .items_center()
        .text_size(USAGE_SIZES.detailText)
        .text_color(t.muted)
        .child(div()
          .flex_1()
          .min_w(0)
          .truncate()
          .child(window.label))
        .child(div()
          .flex_none()
          .child(`${used}%`)))
      .child(h_flex()
        .gap(8)
        .items_center()
        .child(div()
          .w("40%")
          .h(USAGE_SIZES.progressHeight)
          .flex_none()
          .rounded_full()
          .bg(t.background)
          .overflow_hidden()
          .when(width > 0, (el) => el.child(div()
            .w(`${width}%`)
            .h_full()
            .rounded_full()
            .bg(color))))
        .when(Boolean(reset), (el) => el.child(div()
          .flex_1()
          .min_w(0)
          .text_right()
          .text_size(USAGE_SIZES.detailText)
          .text_color(t.muted)
          .child(reset))));
  }

  usageRow(row, now) {
    const t = theme();
    const color = { ok: t.done, low: t.accent, out: t.blocked }[row.state] ?? t.muted;
    const windows = row.windows ?? [];
    return v_flex()
      .gap(USAGE_SIZES.rowGap)
      .px(USAGE_SIZES.rowPaddingX)
      .py(USAGE_SIZES.rowPaddingY)
      .rounded(SIZES.cardRadius)
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .child(h_flex()
        .gap(8)
        .items_center()
        .child(div()
          .flex_1()
          .font_medium()
          .text_size(USAGE_SIZES.providerText)
          .text_color(t.foreground)
          .child(providerDisplayName(row)))
        .child(div()
          .px(4)
          .rounded_full()
          .bg(t.background)
          .text_size(USAGE_SIZES.detailText)
          .text_color(color)
          .child(row.state)))
      .children(windows.length
        ? windows.map((window) => this.usageWindow(window, now, color))
        : [div()
          .text_size(USAGE_SIZES.detailText)
          .text_color(t.dim)
          .child(row.note)]);
  }

  permissionCards(data) {
    const t = theme();
    return data.permissions.map((permission) => this.card(
      `perm-${permission.id}`,
      permission.tag,
      [permission.worker, clip(permission.detail, 160)].filter(Boolean).join(" · "),
      "Pending",
      t.blocked,
      [
        this.button(
          `allow-${permission.id}`,
          "Allow",
          true,
          (_e, cx) => this.command(
            "ask",
            ["--allow", permission.id, "approved on the board"],
            cx,
          ),
        ),
        this.button(
          `deny-${permission.id}`,
          "Deny",
          false,
          (_e, cx) => this.command(
            "ask",
            ["--deny", permission.id, "denied on the board"],
            cx,
          ),
        ),
      ],
    ));
  }

  waitingCards(data, focusAgent) {
    const t = theme();
    return data.waiting.map((waiting) => this.card(
      `wait-${waiting.address}`,
      waiting.name,
      clip(waiting.message, 200),
      waiting.kind,
      t.blocked,
      [this.button(
        `answer-${waiting.address}`,
        "Answer",
        true,
        focusAgent(waiting.address),
      )],
    ));
  }

  taskCards(data, focusAgent) {
    const t = theme();
    if (!data.tasks.length) {
      return [div().text_color(t.dim).child("No delegated tasks.")];
    }
    return data.tasks.map((task) => {
      const stateColors = { working: t.working, done: t.done, blocked: t.blocked };
      return this.card(
        `task-${task.address}`,
        task.name,
        [task.model, clip(task.task, 110)].filter(Boolean).join(" · "),
        task.state,
        stateColors[task.state] ?? t.muted,
        [
          this.button(`open-${task.address}`, "Open", false, focusAgent(task.address)),
          this.button(
            `stop-${task.address}`,
            "Stop",
            false,
            (_e, cx) => {
              run("terminal.kill", { terminal: task.address });
              this.refresh(cx, false);
            },
          ),
        ],
      );
    });
  }

  openRun(runItem) {
    openOverlay({
      mod: "agent-board",
      kind: "dialog",
      width: 700,
      height: 0.75,
      props: { run: runItem },
    });
  }

  runCards(runs) {
    const t = theme();
    const live = uniqueRuns(runs).sort((a, b) => (b.started_at ?? 0) - (a.started_at ?? 0));
    if (!live.length) return [div().text_color(t.dim).child("No task runs.")];

    const groups = new Map();
    for (const runItem of live) {
      const project = runItem.project || runItem.project_id || "Unknown project";
      const worktree = runItem.worktree || "Unknown worktree";
      const key = `${project}\u0000${worktree}`;
      if (!groups.has(key)) groups.set(key, { project, worktree, runs: [] });
      groups.get(key).runs.push(runItem);
    }

    const nodes = [];
    for (const group of groups.values()) {
      nodes.push(v_flex()
        .flex_none()
        .gap(4)
        .mt(nodes.length ? 6 : 0)
        .child(div()
          .text_size(SIZES.pillText)
          .text_color(t.dim)
          .child(`${group.project} · ${group.worktree}`)));
      for (const runItem of group.runs) {
        const liveRun = isLiveRun(runItem);
        const stateColor = liveRun ? (runItem.state === "blocked" ? t.blocked : t.working)
          : (runItem.state === "reported" ? t.done : runItem.state === "exited" ? t.accent : t.muted);
        const buttons = [this.button(
          `details-${runItem.id ?? runItem.address ?? runItem.name}`,
          "Details",
          false,
          () => this.openRun(runItem),
        )];
        if (liveRun) {
          buttons.unshift(this.button(
            `peek-${runItem.address}`,
            "Peek",
            false,
            () => run("terminal.peek", { terminal: runItem.address }),
          ));
          buttons.unshift(this.button(
            `open-${runItem.address}`,
            "Open",
            false,
            () => run("agent.focus", { terminal: runItem.address }),
          ));
          buttons.push(this.button(
            `stop-run-${runItem.address}`,
            "Stop",
            false,
            (_e, cx) => {
              run("terminal.kill", { terminal: runItem.address });
              this.refresh(cx, false);
            },
          ));
        }
        nodes.push(this.card(
          `run-${runItem.id ?? runItem.address ?? runItem.name}`,
          runItem.name || runItem.task || "Untitled run",
          [runItem.role, runItem.model, clip(runItem.task, 90)].filter(Boolean).join(" · "),
          readableRunState(runItem),
          stateColor,
          buttons,
        ));
      }
    }
    return nodes;
  }

  usageCards(data, now) {
    const t = theme();
    return data.usage.rows.length
      ? data.usage.rows.map((row) => this.usageRow(row, now))
      : [div().text_color(t.dim).child("No usage data.")];
  }

  recentCards(data, now) {
    const t = theme();
    return data.history.length
      ? data.history.map((entry, index) => this.recentRow(entry, index, now, t))
      : [div().text_color(t.dim).child("No recent activity.")];
  }

  eventHeader(entry, now, t) {
    const time = relativeTime(entry.at, now);
    return h_flex()
      .gap(8)
      .items_center()
      .child(div()
        .flex_none()
        .px(6)
        .py(2)
        .rounded_full()
        .bg(t.background)
        .text_size(SIZES.pillText)
        .text_color(entry.event === "report" ? t.done : t.accent)
        .child(entry.event))
      .child(div()
        .flex_1()
        .min_w(0)
        .truncate()
        .font_medium()
        .text_color(t.foreground)
        .child(entry.name))
      .when(Boolean(time), (el) => el.child(div()
        .flex_none()
        .text_size(SIZES.pillText)
        .text_color(t.dim)
        .child(time)));
  }

  recentRow(entry, index, now, t) {
    return v_flex()
      .id(`log-${index}`)
      .flex_none()
      .p(SIZES.cardPadding)
      .gap(SIZES.cardTextGap)
      .rounded(SIZES.cardRadius)
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .hover((s) => s.bg(t.hover))
      .accessibility_label(`${entry.event}: ${entry.name}. Open full text`)
      .cursor_pointer()
      .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
      .on_click(() => openOverlay({
        mod: "agent-board",
        kind: "dialog",
        width: 600,
        height: 0.65,
        props: { entry },
      }))
      .child(this.eventHeader(entry, now, t))
      .child(div()
        .min_w(0)
        .max_h(32)
        .overflow_hidden()
        .text_size(12)
        .line_height(1.33)
        .text_color(t.muted)
        .child(clip(entry.text, 180)));
  }

  detailRow(label, value) {
    if (value === undefined || value === null || value === "") return null;
    return h_flex()
      .gap(8)
      .items_start()
      .child(div().w(100).flex_none().text_size(11).text_color(theme().dim).child(label))
      .child(div().flex_1().min_w(0).whitespace_normal().text_color(theme().foreground).child(String(value)));
  }

  renderRunDetail() {
    const t = theme();
    const item = this.run;
    const live = isLiveRun(item);
    const acceptance = item.acceptance;
    const acceptanceRows = [];
    if (acceptance) {
      acceptanceRows.push(this.detailRow("Acceptance", `${acceptance.passed ?? 0}/${acceptance.total ?? 0} passed`));
      for (const result of acceptance.results ?? []) {
        const status = ["passed", "failed", "timed_out", "skipped"].includes(result.status)
          ? result.status.replace(/_/g, " ") : (result.status ?? "unknown");
        acceptanceRows.push(this.detailRow(
          `#${result.index ?? "?"} ${status}`,
          result.command ?? "No command recorded",
        ));
      }
    } else if (Number.isFinite(item.accept_n)) {
      acceptanceRows.push(this.detailRow("Acceptance", `${item.accept_n} planned`));
    } else {
      acceptanceRows.push(this.detailRow("Acceptance", "No telemetry"));
    }

    const historical = !live;
    const summaryOnly = historical && !item.report && !item.report_path && !acceptance
      && item.grade == null && item.exit_code == null;

    const fields = [
      this.detailRow("State", readableRunState(item)),
      this.detailRow("Task", item.task),
      this.detailRow("Role", item.role),
      this.detailRow("Model", item.model),
      this.detailRow("Project", item.project || item.project_id),
      this.detailRow("Worktree", item.worktree),
      this.detailRow("CWD", item.cwd),
      this.detailRow("Parent", item.parent),
      this.detailRow("Started", epochText(item.started_at)),
      this.detailRow("Ended", epochText(item.ended_at)),
      this.detailRow("Duration", durationText(item.started_at, item.ended_at)),
      this.detailRow("Delivery", deliveryText(item.delivery)),
      this.detailRow("Grade", item.grade),
      this.detailRow("Exit code", item.exit_code),
      this.detailRow("Report path", item.report_path),
    ];

    const reportText = typeof item.report === "string" && item.report.trim()
      ? item.report
      : (historical ? "No report recorded." : "Report pending or unavailable.");

    const closeAction = this.button("close-run-detail", "Close", false,
      () => closeOverlay(props()?.overlay));
    const reportPanel = v_flex()
      .gap(4)
      .child(div().font_semibold().text_size(12).text_color(t.muted).child("Report"))
      .child(div().w_full().whitespace_normal().text_color(t.foreground).child(reportText));

    const actions = [];
    if (live) {
      actions.push(this.button(`detail-open-${item.address}`, "Open", false,
        () => {
          closeOverlay(props()?.overlay);
          run("agent.focus", { terminal: item.address });
        }));
      actions.push(this.button(`detail-peek-${item.address}`, "Peek", false,
        () => {
          closeOverlay(props()?.overlay);
          run("terminal.peek", { terminal: item.address });
        }));
      actions.push(this.button(`detail-stop-${item.address}`, "Stop", false,
        () => run("terminal.kill", { terminal: item.address })));
    }

    return v_flex()
      .id("agent-board-run-detail")
      .track_focus(this.handle)
      .on_key_down((e, cx) => {
        if (e.key !== "escape") return;
        closeOverlay(props()?.overlay);
        cx.stop_propagation();
      })
      .size_full()
      .min_h(0)
      .rounded(SIZES.boardRadius)
      .bg(t.popover)
      .text_size(13)
      .child(h_flex()
        .flex_none()
        .px(14)
        .py(8)
        .gap(8)
        .items_center()
        .border_b(1)
        .border_color(t.border)
        .child(div().flex_1().min_w(0).font_semibold().truncate().child(item.name || item.task || "Run details"))
        .children(actions)
        .child(closeAction))
      .child(v_flex()
        .id("agent-board-run-detail-text")
        .flex_1()
        .min_h(0)
        .p(14)
        .gap(10)
        .overflow_y_scrollbar()
        .when(summaryOnly, (el) => el.child(div().text_size(11).text_color(t.dim).child("Historical summary only; detailed telemetry is absent.")))
        .when(historical && !summaryOnly && !acceptance, (el) => el.child(div().text_size(11).text_color(t.dim).child("Detailed acceptance telemetry is absent.")))
        .children(fields.filter(Boolean))
        .children(acceptanceRows.filter(Boolean))
        .child(reportPanel));
  }

  renderEntry() {
    const t = theme();
    return v_flex()
      .id("agent-board-entry")
      .track_focus(this.handle)
      .on_key_down((e, cx) => {
        if (e.key !== "escape") return;
        this.dismiss();
        cx.stop_propagation();
      })
      .size_full()
      .min_h(0)
      .rounded(SIZES.boardRadius)
      .bg(t.popover)
      .text_size(13)
      .child(h_flex()
        .flex_none()
        .px(14)
        .py(8)
        .gap(12)
        .items_center()
        .border_b(1)
        .border_color(t.border)
        .child(div()
          .flex_1()
          .min_w(0)
          .child(this.eventHeader(this.entry, Date.now() / 1000, t)))
        .child(this.button("close-entry", "Close", false, () => this.dismiss())))
      .child(v_flex()
        .id("agent-board-entry-text")
        .flex_1()
        .min_h(0)
        .p(14)
        .overflow_y_scrollbar()
        .child(div()
          .flex_none()
          .w_full()
          .whitespace_normal()
          .text_color(t.foreground)
          .child(this.entry.text)));
  }

  boardHeader(t) {
    return h_flex()
      .h(SIZES.boardHeaderHeight)
      .flex_none()
      .px(SIZES.boardHeaderPadding)
      .items_center()
      .gap(8)
      .border_b(1)
      .border_color(t.border)
      .child(div()
        .flex_1()
        .font_semibold()
        .text_size(13)
        .text_color(t.foreground)
        .child("Agent board"))
      .when(this.loading && this.data !== EMPTY, (el) => el.child(div()
        .text_size(SIZES.pillText)
        .text_color(t.dim)
        .child("Refreshing…")))
      .child(this.button(
        "refresh",
        "Refresh",
        false,
        (_e, clickCx) => this.refresh(clickCx),
        "↻",
      ))
      .when(!this.docked, (el) => el.child(
        this.button("close", "Close", false, () => this.dismiss()),
      ));
  }

  boardError(message) {
    return div()
      .px(SIZES.boardHeaderPadding)
      .pt(8)
      .text_color(theme().blocked)
      .child(clip(message, 200));
  }

  boardSections(data, now) {
    const t = theme();
    const permissions = this.permissionCards(data);
    const focusAgent = (address) => (_e, _cx) => run("agent.focus", { terminal: address });
    const waiting = this.waitingCards(data, focusAgent);
    const taskActions = [];
    if (data.tasks.some((task) => !["working", "blocked", "running"].includes(task.state))) {
      taskActions.push(this.button("tasks-close-done", "Close done", false, (_e, cx) => {
        cx.stop_propagation();
        this.command("ask", ["--prune"], cx);
      }));
    }
    if (data.tasks.length > 0) {
      taskActions.push(this.button("tasks-stop-all", "Stop all", false, (_e, cx) => {
        cx.stop_propagation();
        this.command("ask", ["--done", "--all"], cx);
      }));
    }
    return v_flex()
      .id("agent-board-body")
      .flex_1()
      .min_h(0)
      .p(SIZES.bodyPadding)
      .gap(SIZES.bodyGap)
      .overflow_y_scrollbar()
      .when(Boolean(permissions.length), (el) => el.child(
        this.section("Permissions", String(permissions.length), () => permissions),
      ))
      .when(Boolean(waiting.length), (el) => el.child(
        this.section("Waiting on you", String(waiting.length), () => waiting),
      ))
      .when(data !== EMPTY, (el) => el
        .child(this.section(
          "Tasks",
          String(data.tasks.length),
          () => this.taskCards(data, focusAgent),
          true,
          taskActions,
        ))
        .child(this.section(
          "Runs",
          String(uniqueRuns(data.runs ?? []).length),
          () => this.runCards(data.runs ?? []),
          true,
        ))
        .child(this.section(
          "Usage",
          `Economy: ${data.usage.economy}`,
          () => this.usageCards(data, now),
          true,
        ))
        .child(this.section(
          "Recent",
          String(data.history.length),
          () => this.recentCards(data, now),
          true,
        )))
      .when(data === EMPTY && !this.loadError, (el) => el.child(div()
        .text_color(t.dim)
        .child("Loading board…")));
  }

  handleBoardKey(e, cx) {
    if (e.key === "escape") this.dismiss();
    else if (e.key === "r") this.refresh(cx);
    else return;
    cx.stop_propagation();
  }

  render(cx) {
    if (this.entry) return this.renderEntry();
    if (this.run) return this.renderRunDetail();
    if (this.docked && !checking()) this.refreshDock(cx, false);
    this.syncAgents(cx);
    const t = theme();
    const now = Date.now() / 1000;
    return v_flex()
      .id("agent-board")
      .track_focus(this.handle)
      .when(this.docked, (el) => el.on_mouse_down("left", () => this.handle.focus()))
      .on_key_down((e, keyCx) => this.handleBoardKey(e, keyCx))
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .when(!this.docked, (el) => el
        .rounded(SIZES.boardRadius)
        .border_1()
        .border_color(t.border))
      .bg(t.background)
      .text_size(12)
      .child(this.boardHeader(t))
      .when(Boolean(this.commandError), (el) => el.child(this.boardError(this.commandError)))
      .when(Boolean(this.loadError), (el) => el.child(this.boardError(this.loadError)))
      .child(this.boardSections(this.data, now));
  }
}
