// Docked board for the agent system: what needs you, project handoffs/commands, delegations.
// All data comes from `agent-board`; this file only draws it. Rows open in Emacs.
// Esc clears the filter, then hides the board. Enter in the filter opens the first match.

import { div } from "gpui-kit";
import { h_flex, Input, InputState, v_flex } from "gpui-base";
import { agents, checking, exec, focused, layout, openOverlay, run, setShared, shared, spaces, theme, window } from "herdr";
import { chip, clip, errorText, execJson, foldSection, icon, shown } from "./kit.js";
import { hasReport, isLiveRun, openReportArgs, readableRunState, uniqueRuns } from "./run.js";

const BLOCK = "board";
const EMPTY = { tasks: [], waiting: [], permissions: [], runs: [] };
const HANDOFFS_SHOWN = 4;
const COMMANDS_SHOWN = 6;
const FINISHED_SHOWN = 4;
const NEEDS_CONFIRM = /reset|destroy|wipe|drop|delete|clean|deploy|uninstall|prune/i;
const DEFAULT_AGENT = { id: "claude", agent: "claude", model: "default", argv: ["claude"] };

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

export class BoardView {
  init(_props, cx) {
    this.nextRefresh = 0;
    this.handle = cx.focus_handle();
    this.data = EMPTY;
    this.project = null;
    this.projectDir = null;
    this.projectSpace = null;
    this.expanded = {};
    this.items = [];
    this.hot = null;
    this.filter = "";
    this.typing = false;
    this.input = InputState.new({ placeholder: "Filter" });
    this.input.on("change", (_e, cx) => {
      this.filter = this.input.value().trim().toLowerCase();
      cx.notify();
    });
    this.input.on("focus", () => { this.typing = true; });
    this.input.on("blur", () => { this.typing = false; });
    this.input.on("submit", (_e, cx) => this.items[0]?.open(cx));
    this.loadError = "";
    this.projectError = "";
    this.commandError = "";
    this.loading = false;
    this.lastAgentsSig = null;
    if (checking()) return;
    // Loads started in init repaint late, so timers drive both initial and periodic refreshes.
    cx.timer.after(0, (cx) => {
      if (!window()?.visible) return;
      this.syncProject(cx);
      this.refreshDock(cx, false);
    });
    cx.timer.every(500, (cx) => {
      if (!window()?.visible) return;
      this.syncProject(cx);
      this.refreshDock(cx);
    });
  }

  syncAgents(cx) {
    if (checking()) return;
    const sig = agents().map((a) => `${a.address}:${a.status}:${a.seq}`).join(",");
    if (this.lastAgentsSig !== null && this.lastAgentsSig !== sig
      && window()?.visible && shown(layout(), BLOCK)) {
      this.refresh(cx, false);
    }
    this.lastAgentsSig = sig;
  }

  refreshDock(cx, repaint = true) {
    if (!window()?.visible || !shown(layout(), BLOCK)) {
      this.nextRefresh = 0;
    } else if (!this.loading && Date.now() >= this.nextRefresh) {
      this.refresh(cx, repaint);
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
        this.data = await execJson("agent-board", ["--json"], { timeout: 90000 });
        this.loadError = "";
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
    if (!shown(layout(), BLOCK)) return;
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
        project = await execJson("agent-board", ["--project", dir, "--json"], { on: null, timeout: 15000 });
        this.projectError = "";
      } catch (error) {
        this.projectError = `${dir}: ${error}`;
      }
      if (dir !== this.projectDir) return;
      this.project = project;
      cx.notify();
    });
  }

  // At its line, in the running Emacs: -r reuses a frame, or creates one for a bare daemon.
  openInEmacs(path, line, cx) {
    this.execute("emacsclient", ["-n", "-r", ...(line ? [`+${line}`] : []), path], cx);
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

  focusControl = (_e, cx) => {
    this.handle.focus();
    cx?.stop_propagation();
  };

  button(id, label, primary, onClick, glyph = null) {
    return chip(id, label, onClick, { active: primary, glyph, onDown: () => this.handle.focus() });
  }

  card(id, title, detail, status, color, buttons = [], onClick = null) {
    const t = theme();
    return h_flex()
      .id(id)
      .when(Boolean(onClick), (el) => el
        .cursor_pointer()
        .hover((s) => s.bg(t.hover))
        .on_mouse_down("left", this.focusControl)
        .on_click(onClick))
      .flex_none()
      .px(12)
      .py(8)
      .gap(10)
      .items_center()
      .border_b(1)
      .border_color(t.border)
      .bg(t.raised)
      .child(v_flex()
        .flex_1()
        .min_w(0)
        .gap(4)
        .child(h_flex()
          .gap(4)
          .items_center()
          .child(div().flex_1().min_w(0).truncate().font_medium().text_color(t.foreground).child(title))
          .when(Boolean(status), (el) => el.child(div()
            .max_w("50%").truncate().text_size(12).text_color(color).child(status))))
        .when(Boolean(detail), (el) => el.child(div().text_size(12).text_color(t.muted).child(detail))))
      .children(buttons);
  }

  // One line: a lead mark, a title, a dim detail, and actions that replace the
  // trailing text while the row is hovered.
  row(item, { lead, title, detail, trailing, trailingColor, tooltip, actions = [], pinned = [] }) {
    const t = theme();
    this.items.push(item);
    const active = this.hot === item.id;
    return h_flex()
      .id(item.id)
      .flex_none()
      .h(28)
      .px(12)
      .gap(10)
      .items_center()
      .cursor_pointer()
      .hover((s) => s.bg(t.hover))
      .accessibility_label(title)
      .tooltip(tooltip || title)
      .on_hover((hovered, cx) => {
        if (!hovered && this.hot !== item.id) return;
        this.hot = hovered ? item.id : null;
        cx.notify();
      })
      .on_mouse_down("left", this.focusControl)
      .on_click((_e, cx) => {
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
        .flex_1().min_w(0).truncate().text_size(12).text_color(t.dim).child(detail)))
      .when(Boolean(trailing) && !(active && actions.length), (el) => el.child(div()
        .flex_none().text_size(12).text_color(trailingColor ?? t.dim).child(trailing)))
      .children(active ? actions : [])
      .children(pinned);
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
        .px(12)
        .py(6)
        .text_size(12)
        .text_color(t.muted)
        .cursor_pointer()
        .hover((s) => s.text_color(t.foreground))
        .on_mouse_down("left", this.focusControl)
        .on_click((_e, cx) => {
          this.expanded[key] = !open;
          cx.notify();
        })
        .child(open ? "Show fewer" : `Show all ${items.length}`));
    }
    return nodes;
  }

  section(nodes, options, draw) {
    nodes.push(...foldSection("agent-board", {
      foldable: false,
      ...options,
      forceOpen: Boolean(this.filter),
      onDown: this.focusControl,
    }, draw));
  }

  handoffRows(project, handoffs, now) {
    const choicesBase = project.agents?.length ? project.agents : [DEFAULT_AGENT];
    const last = (c) => c.id === shared("agent-board.agent");
    const choices = [...choicesBase.filter(last), ...choicesBase.filter((c) => !last(c))];
    return this.limited("handoffs", handoffs, HANDOFFS_SHOWN, (note) => this.row({
      id: `handoff-${note.path}`,
      open: (cx) => this.openInEmacs(note.path, null, cx),
    }, {
      lead: icon("file-text.svg", theme().dim),
      title: note.title,
      trailing: relativeTime(note.at, now),
      tooltip: note.path,
      actions: [
        this.button(`done-${note.path}`, "Mark done", false,
          (_e, cx) => this.command("agent-context", ["mark", note.path, "done"], cx), "check.svg"),
      ],
      pinned: [
        this.button(`resume-${note.path}`, "Resume ▾", false, () => openOverlay({
          mod: "agent-panels",
          kind: "popup",
          width: 300,
          height: Math.min(460, 30 + choices.length * 28),
          props: { part: "resume", resume: { note, choices } },
        })),
      ],
    }));
  }

  commandRows(project, commands) {
    const used = shared("agent-board.used")?.[project.root] ?? [];
    const rank = (item) => used.includes(item.id) ? used.indexOf(item.id) : used.length;
    const items = [...commands].sort((a, b) => rank(a) - rank(b));
    return this.limited("commands", items, COMMANDS_SHOWN, (item) => this.row({
      id: `command-${item.id}`,
      open: () => runCommand(project, item),
    }, {
      lead: div().w(42).flex_none().truncate().text_size(11).text_color(theme().dim).child(item.source),
      title: item.args ? `${item.name} …` : item.name,
      detail: item.about || " ",
      tooltip: [item.argv.join(" "), item.about].filter(Boolean).join(" — "),
      actions: [this.button(`edit-${item.id}`, "Open definition in Emacs", false,
        (_e, cx) => this.openInEmacs(item.file, item.line, cx), "square-pen.svg")],
    }));
  }

  runCard(item, now) {
    const key = item.id ?? item.address ?? item.name;
    const [status, color] = runOutcome(item, theme());
    const title = clip(item.task, 110) || item.name;
    const about = [item.role, item.model, item.kit && `kit ${item.kit.replaceAll(",", ", ")}`, item.project].filter(Boolean).join(" · ");
    const open = () => openOverlay({
      mod: "agent-panels",
      kind: "dialog",
      width: 700,
      height: 0.75,
      props: { part: "run", run: item },
    });
    if (!isLiveRun(item)) {
      const age = relativeTime(item.ended_at ?? item.started_at, now);
      const openRow = hasReport(item) ? (cx) => this.execute("sh", openReportArgs(item), cx) : open;
      return this.row({ id: `run-${key}`, open: openRow }, {
        lead: div().size(7).flex_none().bg(color),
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

  boardSections(data, now) {
    const t = theme();
    this.items = [];
    const nodes = [];
    const matches = (...texts) => !this.filter || texts.join(" ").toLowerCase().includes(this.filter);
    const project = this.project;
    const handoffs = (project?.handoffs ?? []).filter((note) => matches(note.title));
    const commands = (project?.commands ?? []).filter((item) => matches(item.source, item.name, item.about));
    const runs = uniqueRuns(data.runs)
      .filter((item) => matches(item.task, item.name, item.role, item.model, item.kit, item.project));
    const live = runs.filter(isLiveRun);
    const finished = runs.filter((item) => !isLiveRun(item));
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
      }, () => data.permissions.map((p) => this.card(
        `perm-${p.id}`,
        p.tag,
        [p.worker, clip(p.detail, 160)].filter(Boolean).join(" · "),
        "Pending",
        t.blocked,
        [
          this.button(`allow-${p.id}`, "Allow", true,
            (_e, cx) => this.command("ask", ["--allow", p.id, "approved on the board"], cx)),
          this.button(`deny-${p.id}`, "Deny", false,
            (_e, cx) => this.command("ask", ["--deny", p.id, "denied on the board"], cx)),
        ],
        (_e, cx) => this.openInEmacs(p.file, null, cx),
      )));
    }
    if (data.waiting.length) {
      this.section(nodes, {
        title: "Waiting on you", icon: "clock.svg", color: t.blocked, trailing: String(data.waiting.length),
      }, () => data.waiting.map((w) => this.card(
        `wait-${w.address}`,
        w.name,
        clip(w.message, 200),
        w.kind,
        t.blocked,
        [this.button(`answer-${w.address}`, "Answer", true, () => run("agent.focus", { terminal: w.address }))],
      )));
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
      }, () => [
        ...live.map((item) => this.runCard(item, now)),
        ...this.limited("finished", finished, FINISHED_SHOWN, (item) => this.runCard(item, now)),
      ]);
    }
    if (!nodes.length) {
      const message = data === EMPTY ? (this.loadError ? "" : "Loading board…")
        : this.filter ? "Nothing matches the filter." : "Nothing pending here.";
      nodes.push(div().p(12).text_color(t.dim).child(message));
    }
    return v_flex().id("agent-board-body").flex_1().min_h(0).overflow_y_scrollbar().children(nodes);
  }

  handleKey(event, cx) {
    if (event.key !== "escape") return;
    if (this.filter) {
      this.input.set_value("");
      this.filter = "";
    } else if (this.typing) {
      this.handle.focus();
    } else {
      run("layout.hide", { id: BLOCK });
    }
    cx.stop_propagation();
    cx.notify();
  }

  render(cx) {
    this.syncAgents(cx);
    const t = theme();
    const now = Date.now() / 1000;
    const header = h_flex()
      .h(40)
      .flex_none()
      .px(12)
      .items_center()
      .gap(8)
      .border_b(1)
      .border_color(t.border)
      .child(div()
        .flex_none().max_w("45%").truncate().font_semibold().text_size(13).text_color(t.foreground)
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
        .child(icon("search.svg", t.dim))
        .child(Input.new(this.input).flex_1().h_full().text_size(13).text_color(t.foreground)))
      .child(this.button("refresh", "Refresh", false, (_e, cx) => this.refresh(cx), "↻"));

    return v_flex()
      .id("agent-board")
      .track_focus(this.handle)
      .on_mouse_down("left", () => this.handle.focus())
      .on_key_down((e, cx) => this.handleKey(e, cx))
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .bg(t.background)
      .text_size(13)
      .child(header)
      .when(Boolean(this.commandError), (el) => el.child(errorText(this.commandError)))
      .when(Boolean(this.loadError), (el) => el.child(errorText(this.loadError)))
      .when(Boolean(this.projectError), (el) => el.child(errorText(this.projectError)))
      .child(this.boardSections(this.data, now));
  }
}

function runCommand(project, item) {
  const used = shared("agent-board.used") ?? {};
  const recent = [item.id, ...(used[project.root] ?? []).filter((id) => id !== item.id)].slice(0, COMMANDS_SHOWN);
  setShared("agent-board.used", { ...used, [project.root]: recent });
  // Through the person's interactive shell, which has the mise tools on PATH.
  const argv = [
    "sh", "-c", `exec "\${SHELL:-sh}" -ic 'exec sh -c "$0" "$@"' "$0" "$@"`,
    RUN_AND_STAY, item.args ? "ask" : "run", ...item.argv,
  ];
  const command = { name: "tab.new", args: { name: item.name, folder: project.root, argv } };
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

function relativeTime(at, now) {
  if (!Number.isFinite(at) || at <= 0) return "";
  const seconds = Math.max(0, Math.floor(now - at));
  if (seconds < 60) return "just now";
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ago`;
  return `${Math.floor(seconds / 86400)}d ago`;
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
