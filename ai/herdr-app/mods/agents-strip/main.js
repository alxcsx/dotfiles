import { View, div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { agents, checking, exec, notify, run, theme } from "herdr";

const COLUMNS = [
  ["blocked", "Needs you"],
  ["working", "Working"],
  ["done", "Done"],
  ["idle", "Idle"],
];
const LIMIT = 3;
const LAYOUT = {
  inset: 8,
  columnGap: 8,
  columnPadding: 4,
  itemGap: 4,
  headerHeight: 16,
  cardHeight: 36,
  cardPadding: 4,
  statusDot: 6,
  badgePadding: 4,
};
const TYPE = {
  card: 12,
  detail: 11,
  header: 11,
};

function readable(text, agent) {
  const name = text?.trim();
  return name && name !== agent.address && !/^(?:[^/\s]+\/)*t\d+$/i.test(name) ? name : "";
}

function liveTitle(agent) {
  const title = (agent.title ?? "").trim();
  const plain = title.replace(/^[^\p{L}\p{N}~/]+/u, "");
  if (/^[~/]|^[A-Za-z]:[\\/]/.test(plain) || plain.includes("@")) return "";
  const name = readable(title.replace(/^(?:\[ [!.] \] |[^\p{L}\p{N}\p{Ps}\p{Pi}])+/u, ""), agent);
  if (name === agent.program.name || name.toLowerCase() === agent.program.key) return "";
  return name;
}

function agentLabel(agent, task) {
  if (task) {
    const role = readable(task.role, agent);
    const who = role
      ? role.replace(/[-_]+/g, " ").replace(/\b\p{L}/gu, (c) => c.toUpperCase())
      : readable(task.name, agent);
    // Older ask labels contain parts of the spec wrapper after the goal.
    const goal = task.task?.startsWith("Goal: ")
      ? task.task.slice(6).split(/ (?:Read first:|You may edit only:|Read-only:|Acceptance:)/, 1)[0]
      : task.task;
    const label = [who, readable(goal, agent)].filter(Boolean).join(" · ");
    if (label) return label;
  }
  return readable(agent.pane_name, agent) || liveTitle(agent)
    || (/^\d+$/.test(agent.tab_name) ? "" : readable(agent.tab_name, agent));
}

// Task models are `agent:provider/model`; generic omp falls back to its default pool.
function providerLabel(agent, task) {
  const [harness, routedModel = ""] = (task?.model ?? "").trim().toLowerCase().split(":", 2);
  const provider = routedModel.split("/", 1)[0];

  if (harness === "omp") {
    if (/^(llamacpp$|llama\.cpp$|local-)/.test(provider)) return "Llama.Cpp";
    if (provider === "openai-codex") return "Codex";
    if (provider === "github-copilot") return "Copilot";
    return "OpenCode GO";
  }
  if (harness === "agy") {
    const agyClaude = ["agy-3p", "opus", "sonnet", "gpt-oss"].includes(provider)
      || routedModel.startsWith("claude-");
    return agyClaude ? "AGY-Claude" : "AGY-Gemini";
  }
  if (harness === "claude") return "Claude";

  const programKey = (agent.program?.key ?? "").trim().toLowerCase();
  const programName = (agent.program?.name ?? "").trim().toLowerCase();
  const isProgram = (...names) => names.includes(programKey) || names.includes(programName);
  if (isProgram("llamacpp", "llama.cpp", "llama-cpp")) return "Llama.Cpp";
  if (isProgram("codex", "openai-codex", "openai codex")) return "Codex";
  if (isProgram("copilot", "github-copilot", "github copilot")) return "Copilot";
  if (isProgram("opencode", "opencode-go", "opencode go")) return "OpenCode GO";
  if (isProgram("agy-3p", "agy-claude", "agy claude")) return "AGY-Claude";
  if (isProgram("agy", "agy-gemini", "agy gemini", "antigravity", "antigravity-cli", "antigravity cli")) {
    return "AGY-Gemini";
  }
  if (isProgram("claude", "claude-code", "claude code")) return "Claude";
  if (programKey === "omp" || programName === "omp") return "OpenCode GO";
  return readable(agent.program?.name, agent) || "Agent";
}

function cardTitle(name, t) {
  return div()
    .min_w(0)
    .truncate()
    .text_size(TYPE.card)
    .text_color(t.foreground)
    .child(name);
}

function cardDetail(detail, t) {
  return div()
    .min_w(0)
    .truncate()
    .text_size(TYPE.detail)
    .text_color(t.muted)
    .child(detail);
}

function card(agent, task, t) {
  const provider = providerLabel(agent, task);
  const space = readable(agent.space_name, agent);
  const label = agentLabel(agent, task);
  const name = label || [provider, space].filter(Boolean).join(" · ");
  const detail = label ? [space, provider].filter(Boolean).join(" · ") : "";

  return v_flex()
    .id(agent.address)
    .h(LAYOUT.cardHeight)
    .flex_none()
    .justify_center()
    .px(LAYOUT.cardPadding)
    .rounded(4)
    .bg(t.raised)
    .tooltip(detail ? `${name}\n${detail}` : name)
    .border_1()
    .border_color(t.border)
    .hover((style) => style.bg(t.hover))
    .cursor_pointer()
    .on_click(() => run("agent.focus", { terminal: agent.address }))
    .child(cardTitle(name, t))
    .when(Boolean(detail), (element) => element.child(cardDetail(detail, t)));
}

function statusHeader(status, label, count, t, onCloseAll) {
  const dot = div()
    .size(LAYOUT.statusDot)
    .flex_none()
    .rounded_full()
    .bg(t[status]);
  const title = div()
    .flex_1()
    .min_w(0)
    .truncate()
    .text_size(TYPE.header)
    .font_semibold()
    .text_color(t.muted)
    .child(label);
  const badge = div()
    .flex_none()
    .px(LAYOUT.badgePadding)
    .rounded_full()
    .bg(t.raised)
    .text_size(TYPE.header)
    .text_color(t.foreground)
    .child(String(count));
  const closeAll = onCloseAll && count > 0
    ? div()
      .id(`strip-close-${status}`)
      .flex_none()
      .px(LAYOUT.badgePadding)
      .rounded(4)
      .bg(t.raised)
      .text_size(TYPE.header)
      .text_color(t.muted)
      .hover((s) => s.bg(t.hover).text_color(t.foreground))
      .cursor_pointer()
      .tooltip(`Close all ${label.toLowerCase()} agents`)
      .on_click((_e, cx) => {
        cx.stop_propagation();
        onCloseAll();
      })
      .child("×")
    : null;

  return h_flex()
    .h(LAYOUT.headerHeight)
    .flex_none()
    .gap(LAYOUT.itemGap)
    .items_center()
    .child(dot)
    .child(title)
    .when(Boolean(closeAll), (el) => el.child(closeAll))
    .child(badge);
}

function moreAgents(count, t) {
  return div()
    .px(LAYOUT.cardPadding)
    .truncate()
    .text_size(TYPE.detail)
    .text_color(t.dim)
    .child(`+${count} more`);
}

function column(status, label, group, tasks, t) {
  const visible = group.slice(0, LIMIT);
  const hiddenCount = group.length - visible.length;
  const onCloseAll = status === "done"
    ? () => {
      for (const agent of group) run("terminal.kill", { terminal: agent.address });
    }
    : null;

  return v_flex()
    .flex_1()
    .min_w(0)
    .overflow_hidden()
    .gap(LAYOUT.itemGap)
    .p(LAYOUT.columnPadding)
    .rounded(8)
    .border_1()
    .border_color(t.border)
    .child(statusHeader(status, label, group.length, t, onCloseAll))
    .children(visible.map((agent) => card(agent, tasks.get(agent.address), t)))
    .when(hiddenCount > 0, (element) => element.child(moreAgents(hiddenCount, t)));
}

function groupAgents(list) {
  const groups = { blocked: [], working: [], done: [], idle: [] };
  for (const agent of list) groups[agent.status]?.push(agent);
  return groups;
}

export default class AgentsStrip extends View {
  // The strip stays alive in this layout, so it watches for permission requests.
  init(_props, cx) {
    this.seen = null;
    this.tasks = new Map();
    this.polling = false;
    this.lastAgentsSig = null;
    if (checking()) return;
    cx.timer.every(10000, (cx) => this.poll(cx));
    this.poll(cx);
  }

  poll(cx) {
    if (this.polling) return;
    this.polling = true;
    cx.spawn(async (cx) => {
      try {
        const result = await exec("agent-board", ["--json"], { timeout: 90000 });
        if (result.code === 0) {
          const { tasks, permissions } = JSON.parse(result.stdout);
          this.tasks = new Map(tasks.map((task) => [task.address, task]));
          this.announce(permissions);
          cx.notify();
        }
      } catch (error) {
        console.log(String(error));
      }
      this.polling = false;
    });
  }

  announce(permissions) {
    for (const permission of permissions.filter((item) => !this.seen?.includes(item.id))) {
      notify({
        title: `Permission: ${permission.tag}`,
        body: permission.detail.slice(0, 120),
        level: "warning",
      });
    }
    this.seen = permissions.map((permission) => permission.id);
  }

  render(cx) {
    const t = theme();
    const list = agents();
    if (!checking()) {
      const sig = list.map((a) => `${a.address}:${a.status}:${a.seq}`).join(",");
      if (this.lastAgentsSig !== null && this.lastAgentsSig !== sig) this.poll(cx);
      this.lastAgentsSig = sig;
    }
    const groups = groupAgents(list);
    const columns = COLUMNS.map(([status, label]) =>
      column(status, label, groups[status], this.tasks, t)
    );

    return h_flex()
      .size_full()
      .min_w(0)
      .overflow_hidden()
      .items_stretch()
      .p(LAYOUT.inset)
      .gap(LAYOUT.columnGap)
      .bg(t.background)
      .children(columns);
  }
}
