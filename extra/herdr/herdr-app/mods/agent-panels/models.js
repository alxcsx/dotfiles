// Docked models panel: ranked by grade, speed and token cost, plus each role's
// routing order and the skill kits. The numbers come from `agent-analytics --ranking`,
// the kits in use now from the `kit` label `ask` puts on its children.

import { div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { checking, focused, layout, run, shared, terminals, theme, window } from "herdr";
import { chip, errorText, execJson, foldSection, shown } from "./kit.js";

const BLOCK = "models";
const POLL_MS = 60000;
// `agent-doctor` asks the other machine too, so it runs less often.
const DOCTOR = ["--json", "--host", "agent@derby"];
const DOCTOR_MS = 15 * 60000;
// With fewer reports, a median says little: those models go last.
const ENOUGH_REPORTS = 3;
// Written by usage.js; adds which pools are low, out or about to reset.
const QUOTA = "agent-usage.data";
// Quota pools named after their provider; the others already are.
const PROVIDERS = { omp: "opencode", agy: "gemini", "agy-3p": "claude" };

export class ModelsView {
  init(_props, cx) {
    this.data = null;
    this.error = "";
    this.loading = false;
    this.nextPoll = 0;
    this.health = null;
    this.healthError = "";
    this.checkingHealth = false;
    this.nextHealth = 0;
    if (checking()) return;
    // Loads started in init repaint late, so a cheap tick starts them.
    cx.timer.every(250, (cx) => this.poll(cx));
  }

  poll(cx) {
    if (!window()?.visible || !shown(layout(), BLOCK)) return;
    if (Date.now() >= this.nextPoll) this.load(cx);
    if (Date.now() >= this.nextHealth) this.loadHealth(cx);
  }

  loadHealth(cx) {
    if (this.checkingHealth) return;
    this.checkingHealth = true;
    this.nextHealth = Date.now() + DOCTOR_MS;
    cx.spawn(async (cx) => {
      try {
        this.health = (await execJson("agent-doctor", DOCTOR, { on: null, timeout: 120000 })).machines;
        this.healthError = "";
      } catch (error) {
        this.healthError = String(error);
      }
      this.checkingHealth = false;
      cx.notify();
    });
  }

  load(cx) {
    if (this.loading) return;
    this.loading = true;
    this.nextPoll = Date.now() + POLL_MS;
    cx.spawn(async (cx) => {
      try {
        this.data = await execJson("agent-analytics", ["--ranking"], { on: null, timeout: 30000 });
        this.error = "";
      } catch (error) {
        this.error = String(error);
      }
      this.loading = false;
      cx.notify();
    });
  }

  render() {
    const t = theme();
    const models = this.data?.models ?? [];
    const byId = new Map(models.map((m) => [m.id, m]));
    const pools = new Map((shared(QUOTA)?.rows ?? []).map((r) => [r.name, r]));
    const kits = this.data?.kits ?? [];
    const using = kits.length ? kitsInUse() : new Map();
    const section = (title, hint, draw) =>
      foldSection("agent-models", { title, hint, height: 28, border: "bottom" }, draw);

    return v_flex()
      .id("agent-models")
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .bg(t.background)
      .text_size(12)
      .child(h_flex()
        .flex_none()
        .h(40)
        .px(12)
        .gap(8)
        .items_center()
        .border_b(1)
        .border_color(t.border)
        .child(div().flex_1().font_semibold().text_size(13).text_color(t.foreground).child("Models"))
        .child(chip("refresh", "Refresh", (_e, cx) => { this.load(cx); this.loadHealth(cx); }, { glyph: "↻", height: 24, flat: true }))
        .child(chip("close", "Close", () => run("layout.hide", { id: BLOCK }), { glyph: "×", height: 24, flat: true })))
      .when(Boolean(this.error), (el) => el.child(errorText(this.error)))
      .child(v_flex()
        .id("agent-models-body")
        .flex_1()
        .min_h(0)
        .overflow_y_scrollbar()
        .children(section("Health", healthHint(this.health), () => healthRows(this.health, this.healthError, t)))
        .when(!this.data && !this.error, (el) => el.child(div().p(12).text_color(t.dim).child("Loading models…")))
        .when(models.length > 0, (el) => el
          .children(section("Grade", "pass rate · graded runs", () =>
            models.map((model, index) => modelRow(model, index, pools, t))))
          .children(section("Speed", "median time per run", () => speedRows(models, t)))
          .children(section("Cost effectiveness", "pass rate for token cost", () => valueRows(models, t)))
          .children(section("Roles", "in routing order", () =>
            this.data.roles.map((role) => roleCard(role, byId, pools, t)))))
        .when(kits.length > 0, (el) => el
          .children(section("Kits", using.size ? `${using.size} in use` : "pass rate · graded runs", () =>
            kits.map((kit) => kitRow(kit, using.get(kit.name), t))))));
  }
}

const healthHint = (machines) => {
  const count = (machines ?? []).reduce((sum, m) => sum + m.findings.length, 0);
  return !machines ? "checking…" : count ? `${count} to look at` : "all good";
};

// What `agent-doctor` found on each machine; the tooltip says how to fix it.
function healthRows(machines, error, t) {
  const rows = (machines ?? []).flatMap((machine) => [
    div().flex_none().px(12).pt(6).text_size(11).text_color(t.dim)
      .child(`${machine.host}${machine.findings.length ? "" : ": all good"}`),
    ...machine.findings.map((f, i) => h_flex()
      .id(`health-${machine.host}-${i}`)
      .flex_none()
      .px(12)
      .py(4)
      .gap(8)
      .hover((s) => s.bg(t.hover))
      .tooltip(`${f.text}\nFix: ${f.fix}`)
      .child(div().w(52).flex_none().text_size(11)
        .text_color(f.level === "bad" ? t.blocked : t.working).child(f.area))
      .child(div().flex_1().min_w(0).truncate().text_color(t.foreground).child(f.text))),
  ]);
  return error ? [errorText(error), ...rows] : rows;
}

// Kit name -> how many live agents carry it, and whether the focused session is or started one.
function kitsInUse() {
  const live = terminals().filter((k) => k.state === "live");
  const parents = new Map(live.map((k) => [k.address, k.parent]));
  const focus = focused();
  const session = focus?.agent ?? focus?.terminal;
  const inSession = (address) => {
    const seen = new Set();
    for (let at = address; at && !seen.has(at); at = parents.get(at)) {
      if (at === session) return true;
      seen.add(at);
    }
    return false;
  };
  const using = new Map();
  for (const k of live) {
    for (const name of (k.labels?.kit ?? "").split(",").filter(Boolean)) {
      const entry = using.get(name) ?? { agents: [], here: false };
      entry.agents.push(k.name || k.address);
      entry.here ||= inSession(k.address);
      using.set(name, entry);
    }
  }
  return using;
}

function kitRow(kit, use, t) {
  const scored = kit.graded > 0;
  const meta = [
    kit.runs ? `${kit.runs} ${kit.runs === 1 ? "run" : "runs"}` : "no runs",
    kit.checked ? `${kit.passed}/${kit.checked} clean checks` : "",
    kit.bounces ? `${kit.bounces} sent back` : "",
    Number.isFinite(kit.cost_per_run) ? `$${kit.cost_per_run.toFixed(2)}/run` : "",
  ].filter(Boolean).join(" · ");
  const tip = [
    `Skills: ${kit.skills.join(", ") || "none"}`,
    `Checks: ${kit.checks.join(", ") || "none"}`,
    use && `In use by: ${use.agents.join(", ")}`,
  ].filter(Boolean).join("\n");
  return v_flex()
    .id(`kit-${kit.name}`)
    .flex_none()
    .px(12)
    .py(6)
    .gap(3)
    .border_b(1)
    .border_color(t.border)
    .hover((s) => s.bg(t.hover))
    .tooltip(tip)
    .child(h_flex()
      .gap(8)
      .items_center()
      .child(div().flex_1().min_w(0).truncate().text_color(t.foreground).child(kit.name))
      .when(Boolean(use), (el) => el.child(div().flex_none().text_size(11).text_color(t.working)
        .child(use.here ? "this session" : `${use.agents.length} running`)))
      .child(div().w(76).flex_none().text_right().text_color(scored ? t.foreground : t.dim)
        .child(scored ? `${Math.round(kit.pass_pct)}% · ${kit.graded}` : "not graded")))
    .when(scored, (el) => el.child(h_flex().h(4).child(gradeBar(kit, t))))
    .child(div().truncate().text_size(11).text_color(t.muted).child(meta));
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
  const few = (m) => m.reported < ENOUGH_REPORTS;
  return models
    .filter((m) => Number.isFinite(m.p50_s))
    .sort((a, b) => few(a) - few(b) || a.p50_s - b.p50_s)
    .map((m, i) => compactRow("speed", m, few(m) ? "–" : i + 1,
      duration(m.p50_s), `${m.reported} ${m.reported === 1 ? "report" : "reports"}`, t));
}

// Measured dollars per run first; models without enough measured runs follow by list price.
function valueRows(models, t) {
  const measured = (m) => m.token_runs >= ENOUGH_REPORTS && Number.isFinite(m.cost_per_run);
  const cost = (m) => measured(m) ? m.cost_per_run : m.price;
  const value = (m) => cost(m) ? m.score / cost(m) : Infinity;
  const first = (m) => measured(m) || !m.price;
  return models
    .filter((m) => m.graded > 0 && Number.isFinite(m.price))
    .sort((a, b) => first(b) - first(a) || (value(a) === value(b) ? b.score - a.score : value(b) - value(a)))
    .map((m, i) => {
      const quota = Object.entries(m.quota_per_run_pct).filter(([, used]) => used > 0)
        .map(([win, used]) => `${used}% of ${win}`).join(", ");
      const meta = [`${Math.round(m.quality_pct)}% of ${m.graded} passed`,
        m.tokens_per_run && `${Math.round(m.tokens_per_run / 1000)}k tokens per run`,
        quota && `quota per run: ${quota}`].filter(Boolean).join(" · ");
      const price = !m.price ? "free" : measured(m) ? `$${m.cost_per_run.toFixed(2)}/run` : `$${m.price.toFixed(2)}/M`;
      return compactRow("value", m, i + 1, price, meta, t);
    });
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

// "omp:openai-codex/gpt-6.2-sol" is "gpt-6.2-sol (codex::omp)": provider, then agent.
function label(id, pool) {
  const at = id.indexOf(":");
  const agent = id.slice(0, at);
  const provider = PROVIDERS[pool] ?? pool ?? agent;
  return `${id.slice(at + 1).split("/").pop()} (${provider}::${agent})`;
}

const duration = (seconds) => seconds < 60 ? `${Math.round(seconds)}s` : `${Math.round(seconds / 60)}m`;
