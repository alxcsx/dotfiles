// Board for the agent system: what needs you, what this project offers, delegations.
// All data comes from `agent-board`; this file only draws it. Rows open in Emacs.
// Toggle with ctrl-shift-a. Keys: / filter, up/down or j/k move, Enter open,
// e Emacs, r refresh, Esc back.

import { View, div, svg } from "gpui-kit";
import { v_flex, h_flex, Input, InputState, ScrollHandle } from "gpui-base";
import { agents, exec, run, notify, checking, props, openOverlay, closeOverlay, setBadge, shared, setShared, theme, window, layout, focused, spaces } from "herdr";

const EMPTY = { tasks: [], waiting: [], permissions: [], runs: [] };
const HANDOFFS_SHOWN = 4;
const COMMANDS_SHOWN = 6;
const FINISHED_SHOWN = 4;
const NEEDS_CONFIRM = /reset|destroy|wipe|drop|delete|clean|deploy|uninstall|prune/i;
const ICONS = "mods/workspace-chrome";
// Square and compact, like the classic VS Code workbench: full-width rows
// and one-pixel dividers instead of rounded boxes and gaps.
const SIZES = {
  buttonHeight: 22,
  buttonIcon: 24,
  buttonText: 12,
  buttonIconText: 16,
  cardPadding: 12,
  cardGap: 10,
  cardTextGap: 4,
  chipWidth: 42,
  rowHeight: 28,
  headerHeight: 32,
  pillText: 12,
  boardHeaderHeight: 40,
  boardHeaderPadding: 12,
};

export default class AgentBoard extends View {
  init(_props, cx) {
    const p = props();
    this.run = p?.run;
    this.resume = p?.resume;
    this.docked = !!p?.docked;
    this.nextRefresh = 0;
    this.handle = cx.focus_handle();
    if (!this.docked && !checking()) this.handle.focus();
    if (this.resume) return;
    if (this.run) {
      cx.timer.every(5000, (detailCx) => this.refreshRunDetail(detailCx));
      this.refreshRunDetail(cx);
      return;
    }
    this.data = EMPTY;
    this.project = null;
    this.projectDir = null;
    this.projectSpace = null;
    this.expanded = {};
    this.items = [];
    this.nodes = [];
    this.selected = null;
    this.hot = null;
    this.scroll = ScrollHandle.new();
    this.initFilter();
    this.loadError = "";
    this.commandError = "";
    this.loading = false;
    this.seen = null;
    this.lastAgentsSig = null;
    if (checking()) return;
    // Loads started while rendering repaint late, so a cheap tick starts them.
    cx.timer.every(500, (cx) => {
      if (!window()?.visible) return;
      this.syncProject(cx);
      if (this.docked) this.refreshDock(cx);
      else if (Date.now() >= this.nextRefresh) this.refresh(cx);
    });
    this.syncProject(cx);
    if (!this.docked || shown(layout(), "board")) this.refresh(cx, false);
  }

  initFilter() {
    this.filter = "";
    this.typing = false;
    this.input = InputState.new({ placeholder: "Filter  /" });
    this.input.on("change", (_e, cx) => {
      this.filter = this.input.value().trim().toLowerCase();
      this.selected = null;
      cx.notify();
    });
    this.input.on("focus", () => { this.typing = true; });
    this.input.on("blur", () => { this.typing = false; });
    this.input.on("submit", (_e, cx) => this.items[0]?.open(cx));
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
    this.loadProject(cx);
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

  // Follow the focused terminal. Focusing the board itself keeps the last folder.
  syncProject(cx) {
    if (this.docked && !shown(layout(), "board")) return;
    const space = spaces().find((item) => item.active);
    const sameSpace = space?.id === this.projectSpace;
    const dir = space?.machine ? null
      : focused()?.cwd || (sameSpace && this.projectDir) || space?.folder || null;
    this.projectSpace = space?.id ?? null;
    if (dir === this.projectDir) return;
    this.projectDir = dir;
    this.loadProject(cx);
  }

  loadProject(cx) {
    const dir = this.projectDir;
    if (!dir) {
      this.project = null;
      return;
    }
    cx.spawn(async (cx) => {
      let project = null;
      try {
        const result = await exec("agent-board", ["--project", dir, "--json"], { on: null, timeout: 15000 });
        if (result.code !== 0) throw new Error(result.stderr.trim() || "agent-board --project failed");
        project = JSON.parse(result.stdout);
        this.projectError = "";
      } catch (error) {
        this.projectError = `${dir}: ${error}`;
      }
      if (dir !== this.projectDir) return;
      this.project = project;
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

  // At its line, in the running Emacs: -r reuses a frame, or creates one for a bare daemon.
  openInEmacs(path, line, cx) {
    this.execute("emacsclient", ["-n", "-r", ...(line ? [`+${line}`] : []), path], cx);
  }

  // Children without a report file only have its text, so Emacs gets a temporary copy.
  openReport(item, cx) {
    const name = String(item.id ?? item.name).replace(/[^\w-]/g, "_");
    this.execute("sh", ["-c", OPEN_REPORT, "sh", item.report_path ?? "", name, item.report ?? ""], cx);
  }

  command(program, args, cx) {
    this.execute(program, args, cx, (doneCx) => this.refresh(doneCx, false));
  }

  execute(program, args, cx, after = null) {
    cx.spawn(async (cx) => {
      try {
        const result = await exec(program, args, { on: null });
        this.commandError = result.code === 0 ? "" : result.stderr.trim() || result.stdout.trim()
          || `${program} exited with code ${result.code}`;
      } catch (error) {
        this.commandError = String(error);
      }
      after?.(cx);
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
      .border_1()
      .border_color(primary ? t.solid : t.border)
      .bg(primary ? t.solid : t.raised)
      .text_color(primary ? t.solid_foreground : t.foreground)
      .text_size(SIZES.buttonText)
      .cursor_pointer()
      .hover((s) => s.bg(primary ? t.solid : t.hover).opacity(primary ? 0.85 : 1))
      .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
      .on_click((e, cx) => {
        cx.stop_propagation();
        onClick(e, cx);
      })
      .child(!icon ? label
        : icon.endsWith(".svg") ? this.icon(icon, t.foreground)
        : div().text_size(SIZES.buttonIconText).child(icon));
  }

  icon(file, color) {
    return svg(`${ICONS}/${file}`).size(14).flex_none().text_color(color);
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
        .truncate()
        .text_size(SIZES.pillText)
        .text_color(color)
        .child(status)));
  }

  card(id, title, detail, status, color, buttons = [], onClick = null) {
    const t = theme();
    return h_flex()
      .id(id)
      .when(Boolean(onClick), (el) => el
        .cursor_pointer()
        .hover((s) => s.bg(t.hover))
        .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
        .on_click(onClick))
      .flex_none()
      .px(SIZES.cardPadding)
      .py(8)
      .gap(SIZES.cardGap)
      .items_center()
      .border_b(1)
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

  // One line: a lead mark, a title, a dim detail, and actions that replace the
  // trailing text while the row is hovered or selected.
  row(item, { lead, title, detail, trailing, trailingColor, tooltip, actions = [], pinned = [] }) {
    const t = theme();
    this.items.push(item);
    const selected = this.selected === item.id;
    const active = selected || this.hot === item.id;
    item.node = h_flex()
      .id(item.id)
      .flex_none()
      .h(SIZES.rowHeight)
      .px(SIZES.cardPadding)
      .gap(SIZES.cardGap)
      .items_center()
      .cursor_pointer()
      .when(selected, (el) => el.bg(t.selected))
      .hover((s) => s.bg(selected ? t.selected : t.hover))
      .accessibility_label(title)
      .tooltip(tooltip || title)
      .on_hover((hovered, cx) => {
        if (!hovered && this.hot !== item.id) return;
        this.hot = hovered ? item.id : null;
        cx.notify();
      })
      .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
      .on_click((_e, cx) => {
        this.selected = item.id;
        item.open(cx);
        cx.notify();
      })
      .when(Boolean(lead), (el) => el.child(lead))
      .child(div()
        .min_w(0)
        .truncate()
        .text_color(t.foreground)
        .when(!detail, (el) => el.flex_1())
        .when(Boolean(detail), (el) => el.flex_none().max_w("55%"))
        .child(title))
      .when(Boolean(detail), (el) => el.child(div()
        .flex_1()
        .min_w(0)
        .truncate()
        .text_size(SIZES.pillText)
        .text_color(t.dim)
        .child(detail)))
      .when(Boolean(trailing) && !(active && actions.length), (el) => el.child(div()
        .flex_none()
        .text_size(SIZES.pillText)
        .text_color(trailingColor ?? t.dim)
        .child(trailing)))
      .children(active ? actions : [])
      .children(pinned);
    return item.node;
  }

  chip(text) {
    return div()
      .w(SIZES.chipWidth)
      .flex_none()
      .truncate()
      .text_size(11)
      .text_color(theme().dim)
      .child(text);
  }

  dot(color) {
    return div().size(7).flex_none().bg(color);
  }

  // The first few items, and a line that shows the others. A filter shows every match.
  limited(key, items, limit, draw) {
    const t = theme();
    if (this.filter) return items.map(draw);
    const open = Boolean(this.expanded[key]);
    const nodes = (open ? items : items.slice(0, limit)).map(draw);
    if (items.length > limit) {
      nodes.push(div()
        .id(`more-${key}`)
        .flex_none()
        .px(SIZES.cardPadding)
        .py(6)
        .text_size(SIZES.pillText)
        .text_color(t.muted)
        .cursor_pointer()
        .hover((s) => s.text_color(t.foreground))
        .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
        .on_click((_e, cx) => {
          this.expanded[key] = !open;
          cx.notify();
        })
        .child(open ? "Show fewer" : `Show all ${items.length}`));
    }
    return nodes;
  }

  sectionHeader(key, { title, icon, color, trailing, foldable, folded, actions = [] }) {
    const t = theme();
    return h_flex()
      .id(key)
      .flex_none()
      .h(SIZES.headerHeight)
      .px(SIZES.cardPadding)
      .gap(7)
      .items_center()
      .border_t(1)
      .border_color(t.border)
      .bg(t.surface)
      .when(foldable, (el) => el
        .cursor_pointer()
        .accessibility_label(`${folded ? "Expand" : "Collapse"} ${title}`)
        .hover((s) => s.bg(t.hover))
        .on_mouse_down("left", (e, cx) => this.focusControl(e, cx))
        .on_click(() => setShared(key, !folded)))
      .child(this.icon(icon, color ?? t.muted))
      .child(div()
        .flex_none()
        .font_semibold()
        .text_size(13)
        .text_color(color ?? t.foreground)
        .child(title))
      .when(Boolean(trailing), (el) => el.child(div()
        .flex_none()
        .text_size(SIZES.pillText)
        .text_color(t.muted)
        .child(trailing)))
      .child(div().flex_1())
      .children(actions)
      .when(foldable, (el) => el.child(
        svg(`${ICONS}/chevron-${folded ? "right" : "down"}.svg`).size(11).flex_none().text_color(t.dim)));
  }

  // Flat nodes, because the scroll handle only reveals direct children of the body.
  section(nodes, options, draw) {
    const key = `agent-board.fold.${options.title}`;
    const folded = Boolean(options.foldable) && !this.filter && shared(key) === true;
    nodes.push(this.sectionHeader(key, { ...options, folded }));
    if (folded) return;
    nodes.push(...draw());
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
      (_e, cx) => this.openInEmacs(permission.file, null, cx),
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

  handoffRows(project, handoffs, now) {
    const agents = project.agents?.length ? project.agents : [DEFAULT_AGENT];
    const last = (choice) => choice.id === shared("agent-board.agent");
    const choices = [...agents.filter(last), ...agents.filter((choice) => !last(choice))];
    return this.limited("handoffs", handoffs, HANDOFFS_SHOWN, (note) => this.row({
      id: `handoff-${note.path}`,
      open: (cx) => this.openInEmacs(note.path, null, cx),
    }, {
      lead: this.icon("file-text.svg", theme().dim),
      title: note.title,
      trailing: relativeTime(note.at, now),
      tooltip: note.path,
      actions: [
        this.button(`done-${note.path}`, "Mark done", false,
          (_e, cx) => this.command("agent-context", ["mark", note.path, "done"], cx), "check.svg"),
      ],
      pinned: [
        this.button(`resume-${note.path}`, "Resume ▾", false, () => openOverlay({
          mod: "agent-board",
          kind: "popup",
          width: 300,
          height: Math.min(460, 30 + choices.length * SIZES.rowHeight),
          props: { resume: { note, choices } },
        })),
      ],
    }));
  }

  commandRows(project, commands) {
    const used = shared("agent-board.used")?.[project.root] ?? [];
    const rank = (item) => used.includes(item.id) ? used.indexOf(item.id) : used.length;
    const items = [...commands].sort((a, b) => rank(a) - rank(b));
    return this.limited("commands", items, COMMANDS_SHOWN, (item) => {
      const edit = (cx) => this.openInEmacs(item.file, item.line, cx);
      return this.row({ id: `command-${item.id}`, open: () => runCommand(project, item), edit }, {
        lead: this.chip(item.source),
        title: item.args ? `${item.name} …` : item.name,
        detail: item.about || " ",
        tooltip: [item.argv.join(" "), item.about].filter(Boolean).join(" — "),
        actions: [this.button(`edit-${item.id}`, "Open definition in Emacs", false,
          (_e, cx) => edit(cx), "square-pen.svg")],
      });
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

  runCards(runs, now) {
    const live = runs.filter(isLiveRun);
    const finished = runs.filter((item) => !isLiveRun(item));
    return [
      ...live.map((item) => this.runCard(item, now)),
      ...this.limited("finished", finished, FINISHED_SHOWN, (item) => this.runCard(item, now)),
    ];
  }

  runCard(item, now) {
    const key = item.id ?? item.address ?? item.name;
    const [status, color] = runOutcome(item, theme());
    const title = clip(item.task, 110) || item.name;
    const about = [item.role, item.model, item.project].filter(Boolean).join(" · ");
    const open = () => this.openRun(item);
    if (!isLiveRun(item)) {
      const age = relativeTime(item.ended_at ?? item.started_at, now);
      const openRow = hasReport(item) ? (cx) => this.openReport(item, cx) : open;
      return this.row({ id: `run-${key}`, open: openRow }, {
        lead: this.dot(color),
        title,
        trailing: [status, age].filter(Boolean).join(" · "),
        tooltip: about,
        actions: [this.button(`details-${key}`, "Details", false, open)],
      });
    }
    return this.card(`run-${key}`, title, about, status, color, [
      this.button(`open-${key}`, "Open", false, () => run("agent.focus", { terminal: item.address })),
      this.button(`stop-${key}`, "Stop", false, (_e, cx) => {
        run("terminal.kill", { terminal: item.address });
        this.refresh(cx, false);
      }),
    ], open);
  }

  detailRow(label, value) {
    if (value === undefined || value === null || value === "") return null;
    return h_flex()
      .gap(8)
      .items_start()
      .child(div().w(100).flex_none().text_size(11).text_color(theme().dim).child(label))
      .child(div().flex_1().min_w(0).whitespace_normal().text_color(theme().foreground).child(String(value)));
  }

  dialog(id, t, { header, body, onClose, headerGap = 8, bodyGap = 0 }) {
    return v_flex()
      .id(id)
      .track_focus(this.handle)
      .on_key_down((e, cx) => {
        if (e.key !== "escape") return;
        onClose();
        cx.stop_propagation();
      })
      .size_full()
      .min_h(0)
      .bg(t.popover)
      .text_size(13)
      .child(h_flex().flex_none().px(14).py(8).gap(headerGap).items_center()
        .border_b(1).border_color(t.border).children(header))
      .child(v_flex().id(`${id}-text`).flex_1().min_h(0).p(14).gap(bodyGap)
        .overflow_y_scrollbar().children(body));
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

    const historyNotice = summaryOnly ? "Historical summary only; detailed telemetry is absent."
      : historical && !acceptance ? "Detailed acceptance telemetry is absent." : "";
    const body = [
      this.commandError ? this.boardError(this.commandError) : null,
      historyNotice ? div().text_size(11).text_color(t.dim).child(historyNotice) : null,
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
      ...acceptanceRows,
    ];

    const reportText = typeof item.report === "string" && item.report.trim()
      ? item.report
      : (historical ? "No report recorded." : "Report pending or unavailable.");

    body.push(v_flex()
      .gap(4)
      .child(div().font_semibold().text_size(12).text_color(t.muted).child("Report"))
      .child(div().w_full().whitespace_normal().text_color(t.foreground).child(reportText)));

    const header = [div().flex_1().min_w(0).font_semibold().truncate().child(item.name || item.task || "Run details")];
    const onClose = () => closeOverlay(props()?.overlay);
    if (live) {
      header.push(this.button(`detail-open-${item.address}`, "Open", false,
        () => {
          onClose();
          run("agent.focus", { terminal: item.address });
        }));
      header.push(this.button(`detail-peek-${item.address}`, "Peek", false,
        () => {
          onClose();
          run("terminal.peek", { terminal: item.address });
        }));
      header.push(this.button(`detail-stop-${item.address}`, "Stop", false,
        () => run("terminal.kill", { terminal: item.address })));
    }
    if (hasReport(item)) {
      header.push(this.button("detail-report", "Open in Emacs", true, (_e, cx) => {
        this.openReport(item, cx);
        cx.notify();
      }));
    }
    header.push(this.button("close-run-detail", "Close", false, onClose));

    return this.dialog("agent-board-run-detail", t, { header, body: body.filter(Boolean), onClose, bodyGap: 10 });
  }

  // The Resume dropdown. The last choice is listed first next time.
  renderResume() {
    const t = theme();
    const { note, choices } = this.resume;
    const current = shared("agent-board.agent") ?? choices[0]?.id;
    return v_flex()
      .id("agent-board-resume")
      .size_full()
      .overflow_y_scrollbar()
      .bg(t.popover)
      .text_size(13)
      .child(div().flex_none().px(SIZES.cardPadding).py(6).text_size(SIZES.pillText).text_color(t.dim).child("Resume with"))
      .children(choices.map((choice) => h_flex()
        .id(`choice-${choice.id}`)
        .flex_none()
        .h(SIZES.rowHeight)
        .px(SIZES.cardPadding)
        .gap(8)
        .items_center()
        .cursor_pointer()
        .hover((s) => s.bg(t.hover))
        .accessibility_label(choiceLabel(choice))
        .tooltip(choice.argv.join(" "))
        .on_click(() => {
          setShared("agent-board.agent", choice.id);
          closeOverlay(props()?.overlay);
          resumeHandoff(note, choice);
        })
        .child(div().w(62).flex_none().text_color(t.muted).child(choice.agent))
        .child(div().flex_1().min_w(0).truncate().text_color(t.foreground).child(shortModel(choice)))
        .when(choice.id === current, (el) => el.child(this.icon("check.svg", t.accent)))));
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
        .flex_none()
        .max_w("45%")
        .truncate()
        .font_semibold()
        .text_size(13)
        .text_color(t.foreground)
        .child(this.project?.name ?? "Agent board"))
      .child(h_flex()
        .id("board-filter")
        .flex_1()
        .min_w(0)
        .h(26)
        .px(8)
        .gap(6)
        .items_center()
        .border_1()
        .border_color(this.filter ? t.accent : t.border)
        // The board takes the keyboard on a press; the field keeps its own.
        .on_mouse_down("left", (_e, cx) => {
          this.input.focus();
          cx.stop_propagation();
        })
        .child(this.icon("search.svg", t.dim))
        .child(Input.new(this.input).flex_1().h_full().text_size(13).text_color(t.foreground)))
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
    this.items = [];
    const nodes = [];
    const matches = (...texts) => !this.filter || texts.join(" ").toLowerCase().includes(this.filter);
    const focusAgent = (address) => (_e, _cx) => run("agent.focus", { terminal: address });
    const project = this.project;
    const handoffs = (project?.handoffs ?? []).filter((note) => matches(note.title));
    const commands = (project?.commands ?? []).filter((item) => matches(item.source, item.name, item.about));
    const runs = uniqueRuns(data.runs)
      .filter((item) => matches(item.task, item.name, item.role, item.model, item.project));
    const live = runs.filter(isLiveRun);
    const actions = [];
    if (live.some((item) => !["working", "blocked", "running"].includes(item.state))) {
      actions.push(this.button("tasks-close-done", "Close done", false,
        (_e, cx) => this.command("ask", ["--prune"], cx)));
    }
    if (live.length) {
      actions.push(this.button("tasks-stop-all", "Stop all", false,
        (_e, cx) => this.command("ask", ["--done", "--all"], cx)));
    }
    if (data.permissions.length) {
      this.section(nodes, {
        title: "Permissions", icon: "settings.svg", color: t.blocked, trailing: String(data.permissions.length),
      }, () => this.permissionCards(data));
    }
    if (data.waiting.length) {
      this.section(nodes, {
        title: "Waiting on you", icon: "clock.svg", color: t.blocked, trailing: String(data.waiting.length),
      }, () => this.waitingCards(data, focusAgent));
    }
    if (handoffs.length) {
      this.section(nodes, {
        title: "Handoffs", icon: "files.svg", trailing: String(handoffs.length), foldable: true,
      }, () => this.handoffRows(project, handoffs, now));
    }
    if (commands.length) {
      this.section(nodes, {
        title: "Commands", icon: "terminal.svg", trailing: String(commands.length), foldable: true,
      }, () => this.commandRows(project, commands));
    }
    if (runs.length) {
      this.section(nodes, {
        title: "Delegations",
        icon: "layers.svg",
        trailing: live.length ? `${live.length} running` : String(runs.length),
        foldable: true,
        actions,
      }, () => this.runCards(runs, now));
    }
    if (!nodes.length) {
      const message = data === EMPTY ? (this.loadError ? "" : "Loading board…")
        : this.filter ? "Nothing matches the filter." : "Nothing pending here.";
      nodes.push(div().p(SIZES.cardPadding).text_color(t.dim).child(message));
    }
    this.nodes = nodes;
    return v_flex()
      .id("agent-board-body")
      .flex_1()
      .min_h(0)
      .overflow_y_scrollbar()
      .track_scroll(this.scroll)
      .children(nodes);
  }

  move(step) {
    if (!this.items.length) return;
    const from = this.items.findIndex((item) => item.id === this.selected);
    const last = this.items.length - 1;
    const to = from < 0 ? (step > 0 ? 0 : last) : Math.max(0, Math.min(last, from + step));
    this.selected = this.items[to].id;
    const at = this.nodes.indexOf(this.items[to].node);
    if (at >= 0) this.scroll.scroll_to_item(at);
  }

  clearFilter() {
    this.input.set_value("");
    this.filter = "";
    this.selected = null;
  }

  // While typing, only the keys that leave the field are the board's.
  handleBoardKey(e, cx) {
    const { key } = e;
    const item = this.items.find((candidate) => candidate.id === this.selected);
    if (e.modifiers.control || e.modifiers.alt || e.modifiers.platform) return;
    if (this.typing) {
      if (key === "escape") this.clearFilter();
      else if (key === "down") this.move(1);
      else return;
      this.handle.focus();
    } else if (key === "escape") {
      if (this.filter) this.clearFilter();
      else this.dismiss();
    } else if (key === "/") this.input.focus();
    else if (key === "down" || key === "j") this.move(1);
    else if (key === "up" || key === "k") this.move(-1);
    else if (key === "enter" && item) item.open(cx);
    else if (key === "e" && item) (item.edit ?? item.open)(cx);
    else if (key === "r") this.refresh(cx);
    else return;
    cx.stop_propagation();
    cx.notify();
  }

  render(cx) {
    if (this.resume) return this.renderResume();
    if (this.run) return this.renderRunDetail();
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
        .border_1()
        .border_color(t.border))
      .bg(t.background)
      .text_size(13)
      .child(this.boardHeader(t))
      .when(Boolean(this.commandError), (el) => el.child(this.boardError(this.commandError)))
      .when(Boolean(this.loadError), (el) => el.child(this.boardError(this.loadError)))
      .when(Boolean(this.projectError), (el) => el.child(this.boardError(this.projectError)))
      .child(this.boardSections(this.data, now));
  }
}

// Starting work

const DEFAULT_AGENT = { id: "claude", agent: "claude", model: "default", argv: ["claude"] };

function resumeHandoff(note, choice) {
  const task = `Resume the handoff ${note.path}`;
  run("tab.new", {
    folder: noteFolder(note),
    ...(choice.prompt_flag
      ? { argv: [...choice.argv, choice.prompt_flag, task] }
      : { argv: choice.argv, task }),
  });
}

// Without the provider: "opencode-go/deepseek-v4-pro" is "deepseek-v4-pro".
const shortModel = (choice) => choice.model.split("/").pop();

const choiceLabel = (choice) => `${choice.agent} (${shortModel(choice)})`;

const noteFolder = (note) => note.path.split("/.agents/handoff/")[0];

function runCommand(project, item) {
  const used = shared("agent-board.used") ?? {};
  const recent = [item.id, ...(used[project.root] ?? []).filter((id) => id !== item.id)].slice(0, COMMANDS_SHOWN);
  setShared("agent-board.used", { ...used, [project.root]: recent });
  const command = {
    name: "tab.new",
    args: { name: item.name, folder: project.root, argv: launchArgv(item) },
  };
  if (NEEDS_CONFIRM.test(item.name)) {
    openOverlay({
      mod: "confirm",
      kind: "dialog",
      width: 440,
      height: 190,
      props: { title: `Run ${item.name}?`, detail: `${item.argv.join(" ")} in ${project.root}. ${item.about}`, command },
    });
  } else {
    run(command.name, command.args);
  }
}

// $0 is "ask" when the person should type the arguments first. Ctrl-C stops the command, not the tab.
const RUN_AND_STAY = `trap : INT
if [ "$0" = ask ]; then
  printf '%s ' "$*"; read -r line; set -f; set -- "$@" $line; set +f
else
  printf '$ %s\\n' "$*"
fi
"$@"
printf '\\n[exit %s]\\n' "$?"
exec "\${SHELL:-sh}"`;

// Through the person's interactive shell, which has the mise tools on PATH.
const launchArgv = (item) => [
  "sh", "-c", `exec "\${SHELL:-sh}" -ic 'exec sh -c "$0" "$@"' "$0" "$@"`,
  RUN_AND_STAY, item.args ? "ask" : "run", ...item.argv,
];

// $1 report file, $2 name for the copy, $3 report text.
const OPEN_REPORT = `file="$1"
if [ ! -f "$file" ]; then
  dir="\${XDG_RUNTIME_DIR:-\${TMPDIR:-/tmp}}/agent-reports"
  mkdir -p "$dir" && file="$dir/$2.md" && printf '%s\\n' "$3" > "$file" || exit
fi
exec emacsclient -n -r "$file"`;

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
  if (state === "blocked") return "Waiting";
  return state ? state.replace(/_/g, " ").replace(/\b\w/g, (c) => c.toUpperCase()) : "Unknown";
}

// The most telling result: the grade, then failed checks, then the state.
function runOutcome(item, t) {
  if (isLiveRun(item)) {
    const colors = { working: t.working, blocked: t.blocked, done: t.done };
    return [readableRunState(item), colors[item.state] ?? t.muted];
  }
  const { passed, total } = item.acceptance ?? {};
  const checks = total ? `${passed}/${total} checks` : "";
  const grades = { pass: t.done, partial: t.working, fail: t.blocked };
  if (item.grade) return [[item.grade, checks].filter(Boolean).join(" · "), grades[item.grade] ?? t.muted];
  if (checks) return [checks, passed === total ? t.done : t.working];
  return [readableRunState(item), item.state === "reported" ? t.done : t.muted];
}

function isLiveRun(run) {
  return Boolean(run?.address);
}

const hasReport = (run) => Boolean(run?.report_path || run?.report?.trim());

const deliveryText = (delivery) => delivery === "sent" ? "Sent" : delivery === "saved" ? "Saved" : "Unknown";

function uniqueRuns(runs) {
  const seen = new Set();
  return (runs ?? []).filter((run) => {
    const key = run?.id ? `id:${run.id}` : `snapshot:${run?.name}:${run?.started_at}:${run?.task}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}
