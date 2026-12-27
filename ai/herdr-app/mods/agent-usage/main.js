// Quota left in each agent account, for the Agents sidebar. Click for every
// window and its reset time, and to switch economy mode (e on/off, a automatic).
// Data comes from `agent-quota`, which caches it.

import { View, div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { exec, checking, theme, window, layout, props, openOverlay, shared, setShared } from "herdr";

const POLL_MS = 60000;
const DATA = "agent-usage.data";
const CELLS = 6;
const NAMES = {
  omp: "OpenCode",
  codex: "Codex",
  copilot: "Copilot",
  agy: "Gemini",
  "agy-3p": "AGY Claude",
  claude: "Claude",
  llamacpp: "Llama.cpp",
};

export default class AgentUsage extends View {
  init(_props, cx) {
    this.details = !!props()?.overlay;
    this.nextPoll = 0;
    this.error = "";
    this.busy = false;
    if (this.details) this.handle = cx.focus_handle();
    if (checking()) return;
    if (this.details) {
      this.handle.focus();
      if (!shared(DATA)) this.load(cx);
      return;
    }
    // A cheap tick, so that a sidebar shown again does not wait a whole poll.
    cx.timer.every(2000, (cx) => this.poll(cx));
    this.poll(cx);
  }

  poll(cx) {
    if (Date.now() < this.nextPoll || !window()?.visible || !visible(layout())) return;
    this.nextPoll = Date.now() + POLL_MS;
    this.load(cx);
  }

  load(cx) {
    cx.spawn(async (cx) => {
      try {
        const result = await exec("agent-quota", ["--json"], { on: null, timeout: 90000 });
        if (result.code !== 0) throw new Error(result.stderr.trim() || "agent-quota failed");
        setShared(DATA, JSON.parse(result.stdout));
        this.error = "";
      } catch (error) {
        this.error = String(error);
      }
      cx.notify();
    });
  }

  setEconomy(mode, cx) {
    if (this.busy) return;
    this.busy = true;
    cx.notify();
    cx.spawn(async (cx) => {
      let failure = "";
      try {
        const result = await exec("agent-quota", ["economy", mode], { on: null, timeout: 15000 });
        if (result.code !== 0) failure = result.stderr.trim() || "agent-quota economy failed";
      } catch (error) {
        failure = String(error);
      }
      this.busy = false;
      if (failure) {
        this.error = failure;
        cx.notify();
      } else {
        this.load(cx);
      }
    });
  }

  handleKey(event, cx) {
    const { control, alt, platform } = event.modifiers;
    const economy = shared(DATA)?.economy;
    if (control || alt || platform || !economy) return;
    if (event.key === "e") this.setEconomy(opposite(economy), cx);
    else if (event.key === "a") this.setEconomy("auto", cx);
    else return;
    cx.stop_propagation();
  }

  render(_cx) {
    const data = shared(DATA);
    if (this.details) {
      return details(data, this.error, this.economyControls(data))
        .track_focus(this.handle)
        .on_key_down((event, cx) => this.handleKey(event, cx));
    }
    if (!checking() && !visible(layout())) return div().size_full().overflow_hidden();
    const t = theme();
    const rows = meteredRows(data?.rows ?? []);
    const shownRows = rows.length > CELLS ? rows.slice(0, CELLS - 1) : rows;
    const cells = shownRows.map((row) => cell(row));
    if (rows.length > CELLS) cells.push(note(`+${rows.length - shownRows.length} more`));
    if (!rows.length) cells.push(note(this.error ? "Usage unavailable" : data ? "No usage data" : "Loading usage…"));
    return h_flex()
      .id("agent-usage")
      .size_full()
      .px(10)
      .py(5)
      .flex_wrap()
      .justify_between()
      .overflow_hidden()
      .border_b(1)
      .border_color(t.border)
      .bg(t.surface)
      .cursor_pointer()
      .hover((s) => s.bg(t.hover))
      .accessibility_label("Agent usage")
      .tooltip(this.error || "Usage and reset times")
      .on_click(() => {
        if (data) openOverlay({ mod: "agent-usage", kind: "popup", width: 420, height: detailsHeight(data) });
      })
      .children(cells);
  }

  economyControls(data) {
    const t = theme();
    if (!data) return div();
    const on = data.economy === "on";
    const forced = data.why === "forced";
    return h_flex()
      .flex_none()
      .gap(4)
      .items_center()
      .text_size(11)
      .child(div().text_color(t.dim).child("Economy"))
      .child(chip("economy-toggle", this.busy ? "…" : on ? "On" : "Off", on,
        `Turn economy mode ${opposite(data.economy)} (e)`,
        (_event, cx) => this.setEconomy(opposite(data.economy), cx)))
      .child(chip("economy-auto", "Auto", !forced,
        forced ? "Let quota decide (a)" : data.why,
        (_event, cx) => this.setEconomy("auto", cx)));
  }
}

const opposite = (economy) => economy === "on" ? "off" : "on";

function chip(id, text, active, tip, action) {
  const t = theme();
  return h_flex()
    .id(id)
    .h(20)
    .px(7)
    .items_center()
    .border_1()
    .border_color(active ? t.solid : t.border)
    .bg(active ? t.solid : t.raised)
    .text_color(active ? t.solid_foreground : t.foreground)
    .cursor_pointer()
    .hover((s) => s.opacity(0.85))
    .tooltip(tip)
    .on_click(action)
    .child(text);
}

const isInactive = (row) => row.state === "disabled" || row.state === "unknown";

// `codex` repeats the account with most quota left, so it goes when that account has its own row.
function withoutRepeats(rows) {
  const hasAccounts = rows.some((row) => !isInactive(row) && row.name.startsWith("codex:"));
  return rows.filter((row) => !(hasAccounts && row.name === "codex"));
}

// Sidebar: accounts with a limit to watch, and any that ran out.
const meteredRows = (rows) => withoutRepeats(rows)
  .filter((row) => !isInactive(row) && (row.windows?.length || row.state !== "ok"));

// Details: disabled and unknown accounts go last; the rest keep their order.
const detailRows = (rows) => withoutRepeats(rows).sort((a, b) => isInactive(a) - isInactive(b));

function cell(row) {
  const t = theme();
  const percent = Math.max(0, ...(row.windows ?? []).map((item) => item.used_percent ?? 0));
  const attention = row.state !== "ok";
  return v_flex()
    .w("47%")
    .h(25)
    .gap(3)
    .child(h_flex()
      .h(16)
      .child(div().flex_1().min_w(0).truncate().text_size(11).text_color(t.muted).child(providerName(row)))
      .child(div()
        .flex_none()
        .text_size(11)
        .text_color(attention ? t.foreground : t.muted)
        .child(row.windows?.length ? `${percent}%` : row.state)))
    .child(h_flex().h(4).child(meter(percent, stateColor(row, t), t)));
}

function details(data, error, controls) {
  const t = theme();
  return v_flex()
    .id("agent-usage-details")
    .size_full()
    .p(12)
    .gap(10)
    .overflow_y_scrollbar()
    .bg(t.popover)
    .text_size(12)
    .child(h_flex()
      .flex_none()
      .h(20)
      .items_center()
      .child(div().flex_1().font_semibold().text_color(t.foreground).child("Usage"))
      .child(controls))
    .when(Boolean(data && error), (el) => el.child(div().flex_none().text_color(t.blocked).child(error)))
    .when(!data, (el) => el.child(div().text_color(t.dim).child(error || "Loading usage…")))
    .children(detailRows(data?.rows ?? []).map((row) => v_flex()
      .flex_none()
      .gap(2)
      .child(h_flex()
        .h(18)
        .gap(8)
        .child(div().flex_none().text_color(t.foreground).child(fullName(row)))
        .child(div()
          .flex_1()
          .min_w(0)
          .truncate()
          .text_right()
          .text_size(11)
          .text_color(row.state === "ok" ? t.dim : t.foreground)
          .child(row.windows?.length ? (row.state === "ok" ? "" : row.state) : row.note || row.state)))
      .children((row.windows ?? []).map((item) => h_flex()
        .h(16)
        .gap(8)
        .items_center()
        .text_size(11)
        .text_color(t.muted)
        .child(div().w(50).flex_none().child(item.label))
        .child(meter(item.used_percent ?? 0, stateColor(row, t), t))
        .child(div().w(32).flex_none().text_right().child(`${item.used_percent ?? 0}%`))
        .child(div().w(84).flex_none().text_right().text_color(t.dim)
          .child(item.resets_in ? `in ${item.resets_in}` : "—"))))));
}

function detailsHeight(data) {
  const rows = detailRows(data.rows).reduce((sum, row) => sum + 28 + 18 * (row.windows?.length ?? 0), 0);
  return Math.min(620, 46 + rows);
}

// One neutral hue; color appears only when an account needs attention.
const stateColor = (row, t) => ({ ok: t.muted, low: t.working, out: t.blocked })[row.state] ?? t.dim;

function meter(percent, color, t) {
  const width = Math.max(0, Math.min(100, percent));
  return div()
    .flex_1()
    .min_w(0)
    .h(4)
    .overflow_hidden()
    .bg(t.border)
    .child(div().h_full().w(`${width}%`).bg(color));
}

const note = (text) => div().w("48%").text_size(11).text_color(theme().dim).child(text);

const providerName = (row) => {
  const pool = row.name.split(":")[0];
  return Object.hasOwn(NAMES, pool) ? NAMES[pool] : row.display_name ?? pool;
};

// <Provider> :: <plan> (<account>), with whatever is known. "OpenCode Go" becomes "OpenCode :: Go".
function fullName(row) {
  const provider = providerName(row);
  const plan = row.plan?.startsWith(`${provider} `) ? row.plan.slice(provider.length + 1) : row.plan;
  const rest = [plan, row.account && `(${row.account})`].filter(Boolean).join(" ");
  return rest ? `${provider} :: ${rest}` : provider;
}

function visible(root) {
  const sidebar = find(root, "sidebar");
  return !!sidebar && !sidebar.hidden && (sidebar.size?.px ?? 268) >= 160;
}

function find(node, id) {
  if (node?.id === id) return node;
  for (const child of node?.children ?? []) {
    const found = find(child, id);
    if (found) return found;
  }
  return null;
}
