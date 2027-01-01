// Skills, plugins, extensions and MCP servers of every harness, with switches.
// All data and changes go through `agent-ext`; this file only draws.

import { div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { checking, closeOverlay, exec, props, theme } from "herdr";
import { chip, clip, execJson } from "./kit.js";

const HARNESSES = ["all", "omp", "claude", "agy"];

export class ExtensionsView {
  init(_props, cx) {
    this.items = null;
    this.harness = "all";
    this.busy = "";
    this.status = "Changes apply to new sessions.";
    this.failed = false;
    if (!checking()) cx.timer.after(0, (cx) => this.refresh(cx));
  }

  refresh(cx) {
    cx.spawn(async (cx) => {
      await this.load();
      cx.notify();
    });
  }

  async load() {
    try {
      this.items = await execJson("agent-ext", ["list", "--json"], { timeout: 90000 });
      this.failed = false;
    } catch (error) {
      this.failed = true;
      this.status = String(error);
    }
  }

  toggle(item, cx) {
    if (this.busy || item.locked) return;
    this.busy = item.id;
    cx.notify();
    cx.spawn(async (cx) => {
      try {
        const result = await exec("agent-ext", [item.enabled ? "disable" : "enable", item.id], { timeout: 90000 });
        this.status = (result.code === 0 ? result.stdout : result.stderr).trim();
      } catch (error) {
        this.status = String(error);
      }
      await this.load();
      this.busy = "";
      cx.notify();
    });
  }

  row(item, t) {
    const label = item.locked ? "Locked" : this.busy === item.id ? "…" : item.enabled ? "On" : "Off";
    const meta = [
      `${item.harness} · ${item.kind}`,
      Number.isFinite(item.tokens) && item.tokens > 0 && `~${item.tokens} tok`,
      clip(item.detail, 80),
    ].filter(Boolean).join(" · ");

    const control = item.locked
      ? h_flex().w(56).h(24).flex_none().items_center().justify_center()
          .bg(t.background).text_size(11).text_color(t.dim).child(label)
      : chip(`switch-${item.id}`, label, (_e, cx) => this.toggle(item, cx), {
          active: item.enabled, height: 24, width: 56,
        });

    return h_flex()
      .id(`ext-${item.id}`)
      .flex_none()
      .p(8)
      .gap(8)
      .items_center()
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .child(v_flex()
        .flex_1()
        .min_w(0)
        .gap(4)
        .child(div().font_medium().text_color(t.foreground).child(item.name))
        .child(div().text_size(11).text_color(t.muted).child(meta)))
      .child(control);
  }

  render() {
    const t = theme();
    const shown = this.items?.filter((item) => this.harness === "all" || item.harness === this.harness) ?? [];
    const total = shown.reduce((sum, item) => sum + (item.enabled && Number.isFinite(item.tokens) ? item.tokens : 0), 0);
    const empty = this.items === null && !this.failed ? "Loading extensions…"
      : this.items !== null && !shown.length ? "No matching extensions." : "";

    return v_flex()
      .id("agent-ext")
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .border_1()
      .border_color(t.border)
      .bg(t.background)
      .text_size(12)
      .child(h_flex()
        .h(40)
        .flex_none()
        .px(12)
        .items_center()
        .gap(8)
        .border_b(1)
        .border_color(t.border)
        .child(div().flex_1().font_semibold().text_size(13).text_color(t.foreground).child("Extensions"))
        .when(this.items !== null, (el) => el.child(
          div().text_size(11).text_color(t.muted).child(`~${total} tok enabled`)))
        .child(chip("refresh", "Refresh", (_e, cx) => this.refresh(cx), { height: 24 }))
        .child(chip("close", "Close", () => closeOverlay(props()?.overlay), { height: 24 })))
      .child(h_flex()
        .flex_none()
        .flex_wrap()
        .px(12)
        .pt(8)
        .gap(4)
        .children(HARNESSES.map((harness) => chip(`tab-${harness}`, harness, (_e, cx) => {
          this.harness = harness;
          cx.notify();
        }, { active: this.harness === harness, height: 24 }))))
      .child(v_flex()
        .id("agent-ext-list")
        .flex_1()
        .min_h(0)
        .p(12)
        .gap(4)
        .overflow_y_scrollbar()
        .children(shown.map((item) => this.row(item, t)))
        .when(Boolean(empty), (el) => el.child(div().text_color(t.dim).child(empty))))
      .when(Boolean(this.status), (el) => el.child(div()
        .flex_none()
        .px(12)
        .py(8)
        .border_t(1)
        .border_color(t.border)
        .text_size(11)
        .text_color(t.muted)
        .child(clip(this.status, 200))));
  }
}
