// Models ranked by grade, speed and token cost, and each role's models in routing
// order. Click a section title to fold it.
// All data comes from `agent-analytics --ranking`; this file only draws it.
// Toggle with ctrl-shift-m. Keys: r refresh, Esc close.

import { View, div, svg } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { exec, run, checking, props, closeOverlay, shared, setShared, theme, window, layout } from "herdr";

const BLOCK = "models";
const POLL_MS = 60000;
// With fewer reports, a median says little: those models go last.
const ENOUGH_REPORTS = 3;
// Written by the agent-usage mod; adds which pools are low, out or about to reset.
const QUOTA = "agent-usage.data";
// Quota pools named after their provider; the others already are.
const PROVIDERS = { omp: "opencode", agy: "gemini", "agy-3p": "claude" };

export default class AgentModels extends View {
  init(_props, cx) {
    this.docked = !!props()?.docked;
    this.handle = cx.focus_handle();
    this.data = null;
    this.error = "";
    this.loading = false;
    this.nextPoll = 0;
    if (checking()) return;
    if (!this.docked) this.handle.focus();
    // Loads started in init repaint late, so a cheap tick starts them.
    cx.timer.every(250, (cx) => this.poll(cx));
  }

  poll(cx) {
    if (!window()?.visible || (this.docked && !shown(layout(), BLOCK))) return;
    if (Date.now() >= this.nextPoll) this.load(cx);
  }

  load(cx) {
    if (this.loading) return;
    this.loading = true;
    this.nextPoll = Date.now() + POLL_MS;
    cx.spawn(async (cx) => {
      try {
        const result = await exec("agent-analytics", ["--ranking"], { on: null, timeout: 30000 });
        if (result.code !== 0) throw new Error(result.stderr.trim() || "agent-analytics failed");
        this.data = JSON.parse(result.stdout);
        this.error = "";
      } catch (error) {
        this.error = String(error);
      }
      this.loading = false;
      cx.notify();
    });
  }

  handleKey(event, cx) {
    const { control, alt, platform } = event.modifiers;
    if (control || alt || platform) return;
    if (event.key === "escape") this.dismiss();
    else if (event.key === "r") this.load(cx);
    else return;
    cx.stop_propagation();
  }

  dismiss() {
    if (this.docked) run("layout.hide", { id: BLOCK });
    else closeOverlay(props()?.overlay);
  }

  render(_cx) {
    const t = theme();
    const models = this.data?.models ?? [];
    const byId = new Map(models.map((model) => [model.id, model]));
    const pools = new Map((shared(QUOTA)?.rows ?? []).map((row) => [row.name, row]));
    return v_flex()
      .id("agent-models")
      .track_focus(this.handle)
      .on_mouse_down("left", () => this.handle.focus())
      .on_key_down((event, cx) => this.handleKey(event, cx))
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .when(!this.docked, (el) => el.border_1().border_color(t.border))
      .bg(t.background)
      .text_size(12)
      .child(this.header(t))
      .when(Boolean(this.error), (el) => el.child(
        div().flex_none().px(12).py(8).text_color(t.blocked).child(this.error.slice(0, 200))))
      .child(v_flex()
        .id("agent-models-body")
        .flex_1()
        .min_h(0)
        .overflow_y_scrollbar()
        .when(!this.data && !this.error, (el) => el.child(
          div().p(12).text_color(t.dim).child("Loading models…")))
        .when(models.length > 0, (el) => el
          .children(section("Grade", "pass rate · graded runs", t, () =>
            models.map((model, index) => modelRow(model, index, pools, t))))
          .children(section("Speed", "median time per run", t, () => speedRows(models, t)))
          .children(section("Cost effectiveness", "pass rate for token cost", t, () => valueRows(models, t)))
          .children(section("Roles", "in routing order", t, () =>
            this.data.roles.map((role) => roleCard(role, byId, pools, t))))));
  }

  header(t) {
    return h_flex()
      .flex_none()
      .h(40)
      .px(12)
      .gap(8)
      .items_center()
      .border_b(1)
      .border_color(t.border)
      .child(div().flex_1().font_semibold().text_size(13).text_color(t.foreground).child("Models"))
      .child(button("refresh", "↻", "Refresh (r)", (_event, cx) => this.load(cx), t))
      .child(button("close", "×", "Close (Esc)", () => this.dismiss(), t));
  }
}

function modelRow(model, index, pools, t) {
  const [status, color] = availability(model, pools, t);
  const scored = model.graded > 0;
  const meta = [
    scored ? `${model.pass} pass / ${model.partial} partial / ${model.fail} fail` : "",
    model.started ? `${model.started} ${model.started === 1 ? "run" : "runs"}` : "no runs",
    model.checked ? `${model.passed}/${model.checked} checks` : "",
    model.p50_s ? `median ${duration(model.p50_s)}` : "",
  ].filter(Boolean).join(" · ");
  return v_flex()
    .id(`model-${model.id}`)
    .flex_none()
    .px(12)
    .py(6)
    .gap(3)
    .border_b(1)
    .border_color(t.border)
    .hover((s) => s.bg(t.hover))
    .tooltip(`${model.id}\nRoles: ${model.roles.join(", ") || "none"}`)
    .child(h_flex()
      .gap(8)
      .items_center()
      .child(div().w(18).flex_none().text_color(t.dim).child(scored ? String(index + 1) : "–"))
      .child(div().flex_1().min_w(0).truncate()
        .text_color(model.disabled ? t.dim : t.foreground).child(label(model.id, model.pool)))
      .when(Boolean(status), (el) => el.child(div().flex_none().text_size(11).text_color(color).child(status)))
      .child(div().w(76).flex_none().text_right().text_color(scored ? t.foreground : t.dim)
        .child(scored ? `${Math.round(model.quality_pct)}% · ${model.graded}` : "not graded")))
    .when(scored, (el) => el.child(h_flex().pl(26).h(4).child(gradeBar(model, t))))
    .child(div().pl(26).truncate().text_size(11).text_color(t.muted).child(meta));
}

function speedRows(models, t) {
  const few = (model) => model.reported < ENOUGH_REPORTS;
  const timed = models.filter((model) => Number.isFinite(model.p50_s))
    .sort((a, b) => few(a) - few(b) || a.p50_s - b.p50_s);
  return timed.map((model, index) => compactRow("speed", model, few(model) ? "–" : index + 1,
    duration(model.p50_s), `${model.reported} ${model.reported === 1 ? "report" : "reports"}`, t));
}

// Measured dollars per run first; models without enough measured runs follow by list price.
function valueRows(models, t) {
  const measured = (model) => model.token_runs >= ENOUGH_REPORTS && Number.isFinite(model.cost_per_run);
  const cost = (model) => measured(model) ? model.cost_per_run : model.price;
  const value = (model) => cost(model) ? model.score / cost(model) : Infinity;
  const first = (model) => measured(model) || !model.price;
  const priced = models.filter((model) => model.graded > 0 && Number.isFinite(model.price))
    .sort((a, b) => first(b) - first(a) || (value(a) === value(b) ? b.score - a.score : value(b) - value(a)));
  return priced.map((model, index) => {
    const quota = Object.entries(model.quota_per_run_pct).filter(([, used]) => used > 0)
      .map(([window, used]) => `${used}% of ${window}`).join(", ");
    const meta = [`${Math.round(model.quality_pct)}% of ${model.graded} passed`,
      model.tokens_per_run && `${Math.round(model.tokens_per_run / 1000)}k tokens per run`,
      quota && `quota per run: ${quota}`].filter(Boolean).join(" · ");
    return compactRow("value", model, index + 1, costText(model, measured(model)), meta, t);
  });
}

function costText(model, measured) {
  if (!model.price) return "free";
  return measured ? `$${model.cost_per_run.toFixed(2)}/run` : `$${model.price.toFixed(2)}/M`;
}

function compactRow(kind, model, rank, value, meta, t) {
  return v_flex()
    .id(`${kind}-${model.id}`)
    .flex_none()
    .px(12)
    .py(5)
    .gap(2)
    .border_b(1)
    .border_color(t.border)
    .hover((s) => s.bg(t.hover))
    .tooltip(model.id)
    .child(h_flex()
      .gap(8)
      .items_center()
      .child(div().w(18).flex_none().text_color(t.dim).child(String(rank)))
      .child(div().flex_1().min_w(0).truncate()
        .text_color(model.disabled ? t.dim : t.foreground).child(label(model.id, model.pool)))
      .child(div().flex_none().text_color(t.foreground).child(value)))
    .child(div().pl(26).truncate().text_size(11).text_color(t.muted).child(meta));
}

function gradeBar(model, t) {
  const part = (count, color) => div().h_full().w(`${(100 * count) / model.graded}%`).bg(color);
  return h_flex()
    .flex_1()
    .h(4)
    .overflow_hidden()
    .bg(t.border)
    .child(part(model.pass, t.done))
    .child(part(model.partial, t.working))
    .child(part(model.fail, t.blocked));
}

function roleCard(role, byId, pools, t) {
  const expiring = role.expiring.map((id) => label(id, byId.get(id)?.pool)).join(", ");
  return v_flex()
    .id(`role-${role.name}`)
    .flex_none()
    .px(12)
    .py(8)
    .gap(3)
    .border_b(1)
    .border_color(t.border)
    .tooltip(role.when)
    .child(h_flex()
      .child(div().flex_1().font_semibold().text_color(t.foreground).child(role.name))
      .when(Boolean(role.effort), (el) => el.child(
        div().text_size(11).text_color(t.dim).child(`${role.effort} effort`))))
    .children(role.agents.map((id, index) => {
      const model = byId.get(id);
      const [status, color] = availability(model, pools, t);
      return h_flex()
        .h(18)
        .gap(8)
        .items_center()
        .child(div().w(18).flex_none().text_color(t.dim).child(String(index + 1)))
        .child(div().flex_1().min_w(0).truncate()
          .text_color(model?.disabled ? t.dim : t.muted).child(label(id, model?.pool)))
        .when(Boolean(status), (el) => el.child(div().flex_none().text_size(11).text_color(color).child(status)))
        .child(div().w(40).flex_none().text_right().text_color(t.dim)
          .child(model?.graded ? `${Math.round(model.quality_pct)}%` : "–"));
    }))
    .when(Boolean(expiring), (el) => el.child(
      div().pl(26).truncate().text_size(11).text_color(t.dim).child(`First while quota expires: ${expiring}`)));
}

// Why routing would skip or prefer the model now; empty when nothing is special.
function availability(model, pools, t) {
  if (model?.disabled) return ["off", t.dim];
  const pool = pools.get(model?.pool);
  if (pool?.state === "out") return ["out", t.blocked];
  if (pool?.state === "low") return ["low", t.working];
  if (pool?.route === "prefer-now") return ["prefer now", t.done];
  return ["", t.dim];
}

// The title, then the rows unless folded. Herdr keeps the fold across restarts.
function section(title, hint, t, draw) {
  const key = `agent-models.fold.${title}`;
  const folded = shared(key) === true;
  return [sectionTitle(title, hint, folded, () => setShared(key, !folded), t), ...(folded ? [] : draw())];
}

function sectionTitle(title, hint, folded, toggle, t) {
  return h_flex()
    .id(`section-${title}`)
    .gap(8)
    .cursor_pointer()
    .hover((s) => s.bg(t.hover))
    .accessibility_label(`${folded ? "Expand" : "Collapse"} ${title}`)
    .on_click(toggle)
    .flex_none()
    .h(28)
    .px(12)
    .items_center()
    .bg(t.surface)
    .border_b(1)
    .border_color(t.border)
    .child(div().flex_1().font_semibold().text_color(t.foreground).child(title))
    .child(div().text_size(11).text_color(t.dim).child(hint))
    .child(svg(`mods/workspace-chrome/chevron-${folded ? "right" : "down"}.svg`).size(11).flex_none().text_color(t.dim));
}

function button(id, text, tip, action, t) {
  return h_flex()
    .id(id)
    .size(24)
    .flex_none()
    .items_center()
    .justify_center()
    .text_size(16)
    .text_color(t.muted)
    .cursor_pointer()
    .hover((s) => s.bg(t.hover).text_color(t.foreground))
    .accessibility_label(tip)
    .tooltip(tip)
    .on_mouse_down("left", (_event, cx) => cx.stop_propagation())
    .on_click(action)
    .child(text);
}

// "omp:openai-codex/gpt-6.2-sol" is "gpt-6.2-sol (codex::omp)": provider, then agent.
function label(id, pool) {
  const at = id.indexOf(":");
  const agent = id.slice(0, at);
  const provider = PROVIDERS[pool] ?? pool ?? agent;
  return `${id.slice(at + 1).split("/").pop()} (${provider}::${agent})`;
}

const duration = (seconds) => seconds < 60 ? `${Math.round(seconds)}s` : `${Math.round(seconds / 60)}m`;

function shown(node, id, hidden = false) {
  const gone = hidden || Boolean(node?.hidden);
  if (node?.id === id) return !gone;
  return (node?.children ?? []).some((child) => shown(child, id, gone));
}
