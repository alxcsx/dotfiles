// Shared helpers for agent-panels views: JSON commands, layout checks, chips,
// foldable section headers, text clipping and error lines.

import { div, svg } from "gpui-kit";
import { h_flex } from "gpui-base";
import { exec, shared, setShared, theme } from "herdr";

const ICONS = "mods/workspace-chrome";

export async function execJson(program, args, options) {
  const result = await exec(program, args, options);
  if (result.code !== 0) throw new Error(result.stderr.trim() || `${program} failed`);
  return JSON.parse(result.stdout);
}

export function findNode(node, id) {
  if (node?.id === id) return node;
  for (const child of node?.children ?? []) {
    const found = findNode(child, id);
    if (found) return found;
  }
  return null;
}

export function shown(node, id) {
  return !!node && !node.hidden && (node.id === id || !!node.children?.some((child) => shown(child, id)));
}

export const icon = (file, color, size = 14) =>
  svg(`${ICONS}/${file}`).size(size).flex_none().text_color(color);

export function clip(text, size) {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  return flat.length > size ? `${flat.slice(0, size - 1)}…` : flat;
}

export function errorText(message, pad = true) {
  return div()
    .flex_none()
    .when(pad, (el) => el.px(12).py(8))
    .text_color(theme().blocked)
    .child(clip(message, 200));
}

export function chip(id, label, onClick, {
  active = false,
  height = 22,
  px = 8,
  width = null,
  textSize = 12,
  glyph = null,
  tip = null,
  flat = false,
  onDown = null,
} = {}) {
  const t = theme();
  const hasGlyph = Boolean(glyph);
  const content = !hasGlyph ? label
    : glyph.endsWith(".svg") ? icon(glyph, t.foreground)
    : div().text_size(16).child(glyph);
  return h_flex()
    .id(id)
    .h(height)
    .when(width !== null, (el) => el.w(width))
    .when(width === null && hasGlyph, (el) => el.w(24))
    .when(width === null && !hasGlyph, (el) => el.px(px))
    .flex_none()
    .items_center()
    .justify_center()
    .when(!flat, (el) => el
      .border_1()
      .border_color(active ? t.solid : t.border)
      .bg(active ? t.solid : t.raised)
      .text_color(active ? t.solid_foreground : t.foreground)
      .hover((s) => s.bg(active ? t.solid : t.hover).opacity(active ? 0.85 : 1)))
    .when(flat, (el) => el
      .text_color(t.muted)
      .hover((s) => s.bg(t.hover).text_color(t.foreground)))
    .text_size(textSize)
    .cursor_pointer()
    .when(Boolean(tip || hasGlyph), (el) => el.accessibility_label(tip || label).tooltip(tip || label))
    .on_mouse_down("left", (e, cx) => {
      onDown?.(e, cx);
      cx.stop_propagation();
    })
    .on_click((e, cx) => {
      cx.stop_propagation();
      onClick(e, cx);
    })
    .child(content);
}

// Foldable section header + body; fold state persists in shared() under `<prefix>.fold.<title>`.
export function foldSection(prefix, {
  title,
  icon: iconFile = null,
  color = null,
  trailing = null,
  hint = null,
  foldable = true,
  forceOpen = false,
  actions = [],
  onDown = null,
  height = 32,
  border = "top",
}, draw) {
  const t = theme();
  const key = `${prefix}.fold.${title}`;
  const folded = foldable && !forceOpen && shared(key) === true;
  const header = h_flex()
    .id(key)
    .flex_none()
    .h(height)
    .px(12)
    .gap(7)
    .items_center()
    .when(border === "top", (el) => el.border_t(1))
    .when(border === "bottom", (el) => el.border_b(1))
    .border_color(t.border)
    .bg(t.surface)
    .when(foldable, (el) => el
      .cursor_pointer()
      .accessibility_label(`${folded ? "Expand" : "Collapse"} ${title}`)
      .hover((s) => s.bg(t.hover))
      .on_mouse_down("left", (e, cx) => onDown?.(e, cx))
      .on_click(() => setShared(key, !folded)))
    .when(Boolean(iconFile), (el) => el.child(icon(iconFile, color ?? t.muted)))
    .child(div()
      .flex_none()
      .font_semibold()
      .when(border === "top", (el) => el.text_size(13))
      .text_color(color ?? t.foreground)
      .child(title))
    .when(Boolean(trailing), (el) => el.child(div()
      .flex_none()
      .text_size(12)
      .text_color(t.muted)
      .child(trailing)))
    .child(div().flex_1())
    .when(Boolean(hint), (el) => el.child(div()
      .flex_none()
      .text_size(11)
      .text_color(t.dim)
      .child(hint)))
    .children(actions)
    .when(foldable, (el) => el.child(icon(`chevron-${folded ? "right" : "down"}.svg`, t.dim, 11)));
  return folded ? [header] : [header, ...draw()];
}
