// Skills, plugins, extensions and MCP servers of every harness, with switches.
// All data and changes go through `agent-ext`; this file only draws.
// Toggle with ctrl-shift-e. Keys: r refresh, Esc close.

import { View, div } from "gpui-kit";
import { v_flex, h_flex } from "gpui-base";
import { exec, checking, props, closeOverlay, theme } from "herdr";

const HARNESSES = ["all", "omp", "claude", "agy"];
const LAYOUT = {
  controlHeight: 24,
  controlPadding: 8,
  controlRadius: 4,
  pillRadius: 12,
  switchWidth: 56,
  headerHeight: 40,
  headerPadding: 12,
  listPadding: 12,
  rowPadding: 8,
  rowGap: 8,
  itemGap: 4,
  footerPadding: 8,
  radius: 8,
};
const TYPE = {
  control: 12,
  title: 13,
  body: 12,
  meta: 11,
};
const CLIP = {
  detail: 80,
  status: 200,
};

function clip(text, size) {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  return flat.length > size ? `${flat.slice(0, size - 1)}…` : flat;
}

export default class AgentExt extends View {
  init(_props, cx) {
    this.handle = cx.focus_handle();
    this.handle.focus();
    this.items = null;
    this.harness = "all";
    this.busy = "";
    this.status = "Changes apply to new sessions.";
    this.failed = false;
    if (!checking()) this.refresh(cx);
  }

  refresh(cx) {
    cx.spawn(async (cx) => {
      await this.load();
      cx.notify();
    });
  }

  async load() {
    try {
      const result = await exec("agent-ext", ["list", "--json"], { timeout: 90000 });
      if (result.code !== 0) throw new Error(result.stderr || "agent-ext failed");
      this.items = JSON.parse(result.stdout);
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

  chip(id, label, active, onClick, pill = false) {
    const t = theme();
    return h_flex()
      .id(id)
      .h(LAYOUT.controlHeight)
      .px(LAYOUT.controlPadding)
      .flex_none()
      .when(pill, (element) => element.w(LAYOUT.switchWidth))
      .items_center()
      .justify_center()
      .rounded(pill ? LAYOUT.pillRadius : LAYOUT.controlRadius)
      .border_1()
      .border_color(active ? t.solid : t.border)
      .bg(active ? t.solid : t.raised)
      .text_color(active ? t.solid_foreground : t.foreground)
      .text_size(TYPE.control)
      .cursor_pointer()
      .hover((style) => style.bg(active ? t.solid : t.hover).opacity(active ? 0.85 : 1))
      .on_mouse_down("left", (_event, cx) => cx.stop_propagation())
      .on_click(onClick)
      .child(label);
  }

  rowMeta(item) {
    const meta = [`${item.harness} · ${item.kind}`];
    if (Number.isFinite(item.tokens) && item.tokens > 0) {
      meta.push(`~${item.tokens} tok`);
    }
    const detail = clip(item.detail, CLIP.detail);
    if (detail) meta.push(detail);
    return meta.join(" · ");
  }

  rowCopy(item, t) {
    return v_flex()
      .flex_1()
      .min_w(0)
      .gap(LAYOUT.itemGap)
      .child(
        div()
          .font_medium()
          .text_color(t.foreground)
          .child(item.name),
      )
      .child(
        div()
          .text_size(TYPE.meta)
          .text_color(t.muted)
          .child(this.rowMeta(item)),
      );
  }

  lockedControl(label, t) {
    return h_flex()
      .w(LAYOUT.switchWidth)
      .h(LAYOUT.controlHeight)
      .flex_none()
      .items_center()
      .justify_center()
      .rounded_full()
      .bg(t.background)
      .text_size(TYPE.meta)
      .text_color(t.dim)
      .child(label);
  }

  rowControl(item, label, t) {
    if (item.locked) return this.lockedControl(label, t);
    return this.chip(
      `switch-${item.id}`,
      label,
      item.enabled,
      (_event, cx) => this.toggle(item, cx),
      true,
    );
  }

  row(item) {
    const t = theme();
    const label = item.locked ? "Locked" : this.busy === item.id ? "…" : item.enabled ? "On" : "Off";

    return h_flex()
      .id(`ext-${item.id}`)
      .flex_none()
      .p(LAYOUT.rowPadding)
      .gap(LAYOUT.rowGap)
      .items_center()
      .rounded(LAYOUT.radius)
      .border_1()
      .border_color(t.border)
      .bg(t.raised)
      .child(this.rowCopy(item, t))
      .child(this.rowControl(item, label, t));
  }

  shownItems() {
    return this.items?.filter((item) =>
      this.harness === "all" || item.harness === this.harness
    ) ?? [];
  }

  enabledTokens(items) {
    return items.reduce(
      (sum, item) => sum + (item.enabled && Number.isFinite(item.tokens) ? item.tokens : 0),
      0,
    );
  }

  handleKey(event, cx) {
    if (event.key === "escape") closeOverlay(props()?.overlay);
    else if (event.key === "r") this.refresh(cx);
    else return;
    cx.stop_propagation();
  }

  header(total, t) {
    const title = div()
      .flex_1()
      .font_semibold()
      .text_size(TYPE.title)
      .text_color(t.foreground)
      .child("Extensions");

    return h_flex()
      .h(LAYOUT.headerHeight)
      .flex_none()
      .px(LAYOUT.headerPadding)
      .items_center()
      .gap(LAYOUT.rowGap)
      .border_b(1)
      .border_color(t.border)
      .child(title)
      .when(this.items !== null, (element) => element.child(
        div().text_size(TYPE.meta).text_color(t.muted).child(`~${total} tok enabled`),
      ))
      .child(this.chip("refresh", "Refresh", false, (_event, cx) => this.refresh(cx)))
      .child(this.chip("close", "Close", false, () => closeOverlay(props()?.overlay)));
  }

  harnessFilters() {
    return h_flex()
      .flex_none()
      .flex_wrap()
      .px(LAYOUT.headerPadding)
      .pt(LAYOUT.footerPadding)
      .gap(LAYOUT.itemGap)
      .children(HARNESSES.map((harness) =>
        this.chip(
          `tab-${harness}`,
          harness,
          this.harness === harness,
          (_event, cx) => {
            this.harness = harness;
            cx.notify();
          },
        )
      ));
  }

  emptyListState(shown, t) {
    if (this.items === null && !this.failed) {
      return div().text_color(t.dim).child("Loading extensions…");
    }
    if (this.items !== null && !shown.length) {
      return div().text_color(t.dim).child("No matching extensions.");
    }
    return null;
  }

  list(shown, t) {
    const empty = this.emptyListState(shown, t);
    return v_flex()
      .id("agent-ext-list")
      .flex_1()
      .min_h(0)
      .p(LAYOUT.listPadding)
      .gap(LAYOUT.itemGap)
      .overflow_y_scrollbar()
      .children(shown.map((item) => this.row(item)))
      .when(Boolean(empty), (element) => element.child(empty));
  }

  statusFooter(t) {
    return div()
      .flex_none()
      .px(LAYOUT.headerPadding)
      .py(LAYOUT.footerPadding)
      .border_t(1)
      .border_color(t.border)
      .text_size(TYPE.meta)
      .text_color(t.muted)
      .child(clip(this.status, CLIP.status));
  }

  render(cx) {
    const t = theme();
    const shown = this.shownItems();
    const total = this.enabledTokens(shown);

    return v_flex()
      .id("agent-ext")
      .track_focus(this.handle)
      .on_key_down((event, context) => this.handleKey(event, context))
      .size_full()
      .min_h(0)
      .overflow_hidden()
      .rounded(LAYOUT.radius)
      .border_1()
      .border_color(t.border)
      .bg(t.background)
      .text_size(TYPE.body)
      .child(this.header(total, t))
      .child(this.harnessFilters())
      .child(this.list(shown, t))
      .when(Boolean(this.status), (element) => element.child(this.statusFooter(t)));
  }
}
