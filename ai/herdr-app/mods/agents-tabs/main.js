import { View, div, svg, image } from "gpui-kit";
import { Button, h_flex, Scrollbar, ScrollHandle } from "gpui-base";
import {
  spaces, panes, checking, run, openOverlay, theme, window, shared, setShared,
  layout, settings, layoutOptions,
} from "herdr";

// Sidebar helpers, inlined: Herdr rejects symlinked modules.
const SIDEBAR = { id: "sidebar" };
const DEFAULT_SIDEBAR_WIDTH = 268;
const MIN_EXPANDED_SIDEBAR_WIDTH = 160;
const MAC_RAIL_WIDTH = 76;
const RAIL_WIDTH = 44;
const expanded = (width) => typeof width === "number" && width >= MIN_EXPANDED_SIDEBAR_WIDTH;
const railWidth = () => window()?.platform === "macos" ? MAC_RAIL_WIDTH : RAIL_WIDTH;
const sidebarMode = () => layoutOptions().sidebar_button === "hide" ? "hide" : "rail";
const sidebarWidthKey = (name = shared("layout")) => JSON.stringify(["sidebar.width", name]);
const resizeSidebar = px => run("layout.resize", { ...SIDEBAR, px });
// A hidden sidebar leaves the sheet at the window's edge, so a margin takes its place.
// Both changes go out together: one resize for the terminals, not two.
const MARGIN = { id: "sheet-left-margin" };
function hideSidebar() {
  run("layout.hide", SIDEBAR);
  run("layout.show", MARGIN);
}

function showSidebar() {
  run("layout.show", SIDEBAR);
  run("layout.hide", MARGIN);
}

function rememberWidth(root, sidebar) {
  if (!sidebar || (!sidebar.hidden && expanded(sidebar.size?.px))) return;
  const key = sidebarWidthKey();
  if (expanded(shared(key))) return;
  const source = root?.cloned_from?.name;
  const inherited = [
    sidebar.size?.px,
    source ? shared(sidebarWidthKey(source)) : null,
    shared("sidebar.width"),
  ].find(expanded);
  if (inherited !== undefined) setShared(key, inherited);
}

function findNode(node, id) {
  if (node?.id === id) return node;
  for (const child of node?.children ?? []) {
    const found = findNode(child, id);
    if (found) return found;
  }
  return null;
}

function toggleSidebar() {
  const root = layout();
  const sidebar = findNode(root, SIDEBAR.id);
  if (!sidebar) return;
  const width = sidebar.size?.px ?? DEFAULT_SIDEBAR_WIDTH;
  if (sidebar.hidden || !expanded(width)) {
    rememberWidth(root, sidebar);
    const remembered = shared(sidebarWidthKey());
    const fallback = expanded(remembered) ? remembered : DEFAULT_SIDEBAR_WIDTH;
    resizeSidebar(expanded(width) ? width : fallback);
    if (sidebar.hidden) showSidebar();
    return;
  }
  setShared(sidebarWidthKey(), width);
  if (sidebarMode() === "hide") hideSidebar();
  else resizeSidebar(railWidth());
}


// Same as the agents mod: drops a status glyph, keeps a leading bracket or quote.
function clean(title) {
  return (title ?? "")
    .replace(/^[^\p{L}\p{N}\p{Ps}\p{Pi}]+/u, "")
    .replace(/^\[ [!.] \] /, "")
    .trim();
}

const TAB_HEIGHT = 35;
const TAB_FONT_SIZE = 12.5;
const TAB_PADDING = 13;
const TAB_GAP = 7;
const TAB_RADIUS = 9;
const TAB_FOOT_SIZE = 9;
const TAB_LABEL_MAX_WIDTH = 170;
const TAB_NARROW_WIDTH = 145;
const MIN_TAB_WIDTH_WITH_LABELS = 110;
const MIN_WIDE_ROW_TAB_ROOM = 90;
const SMALL_GAP = 4;
const PROGRAM_ICON_SIZE = 14;
const TAB_ACTION_ICON_SIZE = 12;
const STATUS_DOT_SIZE = 6;
const SPINNER_PERIOD_MS = 900;
const SCROLLBAR_TOP = 6;
const SCROLLBAR_HEIGHT = 9;
const CHROME_BUTTON_SIZE = 28;
const CHROME_ICON_SIZE = 15;
const CHROME_BUTTON_RADIUS = 6;
const CAPTION_COUNT = 3;
const CAPTION_GAP = 8;
const CAPTION_MARGIN = 16;
const COMPACT_CAPTION_SIZE = 20;
const CAPTION_SIZE = 22;
const WINDOWS_CAPTION_ICON_SIZE = 16;
const LEFT_PADDING = 11;
const RIGHT_PADDING = 12;
const MAC_TITLEBAR_CLEARANCE = 64;
const MENU_HEIGHT = 34;
const MENU_PADDING = 2;
const MENU_RADIUS = 7;
const MENU_BUTTON_HEIGHT = 28;
const MENU_BUTTON_PADDING = 7;
const MENU_LABEL_GAP = 6;
const MENU_BUTTON_RADIUS = 5;
const MENU_ICON_SIZE = 14;
const MENU_INSET = 2 * (MENU_PADDING + 1); // Padding and border on each side.
const MENU_SEPARATOR_MARGIN = 3;
const MENU_SEPARATOR_WIDTH = 1;
const MENU_SEPARATOR_HEIGHT = 16;
const MENU_SEPARATOR = 2 * MENU_SEPARATOR_MARGIN + MENU_SEPARATOR_WIDTH;
const PANEL_SYNC_TIMEOUT_MS = 1000;
const SWIPE_PAUSE_MS = 250;
const FIRST_SWIPE_STEP_PX = 20;
const NEXT_SWIPE_STEP_PX = 60;
const SWIPE_STEP_INTERVAL_MS = 100;

const FILE_MENU = [
  { id: "files", label: "Files", icon: "mods/files/file.svg", width: 60 },
  { id: "changes", label: "Changes", icon: "mods/changes/changes.svg", width: 84 },
];
const AGENT_MENU = [
  { id: "board", label: "Board", icon: "mods/agents-tabs/board.svg", width: 68 },
  { id: "strip", label: "Status", icon: "mods/agents-tabs/status.svg", width: 72 },
  {
    id: "extensions",
    label: "Extensions",
    icon: "mods/agents-tabs/extensions.svg",
    width: 104,
    overlay: "agent-ext",
  },
];

function stopMouseDown(_event, cx) {
  cx.stop_propagation();
}

// A tab Herdr named (unnamed, or after its program) follows its agent's live
// title, as the agents list does; a name the person gave stays.
function label(tab, lead) {
  const prog = lead?.program?.name;
  const base = tab.named ? tab.name : prog ?? "Terminal";
  if (!lead?.program?.agent) return base;
  const live = clean(lead.title);
  // Test the path before clean() strips its leading ~ or /.
  const titleWithoutGlyph = (lead.title ?? "").replace(/^[^\p{L}\p{N}~/]+/u, "");
  const path = /^[~/]|^[A-Za-z]:\\/.test(titleWithoutGlyph);
  const telling = live && live !== lead.terminal && live !== prog
    && !path && !live.includes("@") && live.toLowerCase() !== lead.program.key;
  return (tab.name === prog || !tab.named) && telling ? live : base;
}

// Black or white text, whichever reads better on a program's background.
function inkOn(hex) {
  const linear = (channel) => {
    const value = channel / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  const [r, g, b] = [1, 3, 5].map((i) => linear(parseInt(hex.slice(i, i + 2), 16)));
  const light = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  return (light + 0.05) / 0.05 >= 1.05 / (light + 0.05) ? "#000000" : "#ffffff";
}

function mix(background, foreground, weight) {
  return "#" + [1, 3, 5].map(i => {
    const base = parseInt(background.slice(i, i + 2), 16);
    const ink = parseInt(foreground.slice(i, i + 2), 16);
    return Math.round(base + (ink - base) * weight).toString(16).padStart(2, "0");
  }).join("");
}

function shownPanel(panel, body) {
  return panel && !panel.hidden ? body?.active ?? null : null;
}

function savedPanels() {
  try {
    const panels = JSON.parse(localStorage.getItem("panels") ?? "{}");
    if (panels && typeof panels === "object" && !Array.isArray(panels)) return panels;
  } catch {}
  return {};
}

function syncLeftMargin(root, sidebar) {
  const margin = findNode(root, MARGIN.id);
  if (margin && Boolean(margin.hidden) === Boolean(sidebar?.hidden)) {
    run(sidebar?.hidden ? "layout.show" : "layout.hide", MARGIN);
  }
}

function trafficLightPadding(root, sidebar, win, zoom) {
  if (win?.platform !== "macos" || win.titlebar !== "none" || win.fullscreen || !root?.traffic_lights) {
    return 0;
  }
  // A saved rail or dragged-narrow sidebar may not cover the window buttons.
  const sidebarWidth = sidebar?.hidden ? 0 : sidebar?.size?.px ?? 0;
  return Math.max(0, (root.traffic_lights[0] + MAC_TITLEBAR_CLEARANCE) / zoom - sidebarWidth);
}

function rowMetrics(rowWidth, lightsPadding, win, sidebarHidden, files) {
  const windows = win?.platform === "windows";
  const wideCaptionSize = windows ? CHROME_BUTTON_SIZE : CAPTION_SIZE;
  const captions = win?.buttons
    ? CAPTION_COUNT * wideCaptionSize + (CAPTION_COUNT - 1) * CAPTION_GAP + CAPTION_MARGIN
    : 0;
  const restore = sidebarHidden ? CHROME_BUTTON_SIZE : 0;
  const wideTabRoom = rowWidth - Math.max(LEFT_PADDING, lightsPadding)
    - RIGHT_PADDING - captions - restore - CHROME_BUTTON_SIZE;
  const compact = wideTabRoom < MIN_WIDE_ROW_TAB_ROOM;
  const left = Math.max(compact ? SMALL_GAP : LEFT_PADDING, lightsPadding);
  const right = compact ? SMALL_GAP : RIGHT_PADDING;
  const captionWidth = win?.buttons && compact
    ? CAPTION_COUNT * COMPACT_CAPTION_SIZE + (CAPTION_COUNT - 1) * SMALL_GAP
    : captions;
  const tabRoom = rowWidth - left - right - restore - captionWidth - CHROME_BUTTON_SIZE;
  const menuFrame = MENU_INSET + (files.length ? MENU_SEPARATOR : 0);
  const sumWidths = (sum, entry) => sum + entry.width;
  const labelWidth = AGENT_MENU.reduce(sumWidths, files.reduce(sumWidths, menuFrame));
  // Keep enough room for the active tab before showing menu labels.
  const panelLabels = tabRoom >= MIN_TAB_WIDTH_WITH_LABELS + labelWidth;
  const iconWidth = MENU_ICON_SIZE + 2 * MENU_BUTTON_PADDING;
  const menuWidth = panelLabels ? labelWidth : menuFrame + (files.length + AGENT_MENU.length) * iconWidth;
  return { compact, left, right, panelLabels, tabWidth: tabRoom - menuWidth, windows };
}

function sheetColors(allPanes, selected) {
  const onSheet = allPanes.filter((pane) => pane.tab === selected);
  const pane = onSheet.find((pane) => pane.zoomed) ?? (onSheet.length === 1 ? onSheet[0] : null);
  // The active tab joins the sheet painted by a full-screen program.
  const sheetColor = pane?.program_background ?? null;
  const sheetInk = sheetColor && inkOn(sheetColor);
  const closeInk = sheetColor && mix(sheetColor, sheetInk, 0.78);
  return { sheetColor, sheetInk, closeInk };
}

function chromeButton(id, icon, label, action, t, round = false, size = CHROME_BUTTON_SIZE) {
  return div()
    .id(id)
    .size(size)
    .flex_none()
    .flex()
    .items_center()
    .justify_center()
    .rounded(round ? size / 2 : CHROME_BUTTON_RADIUS)
    .when(round, (el) => el.bg(t.raised))
    .text_color(t.muted)
    .hover((s) => s.bg(t.hover).text_color(t.foreground))
    .accessibility_label(label)
    .tooltip(label)
    .on_mouse_down("left", stopMouseDown)
    .on_click(action)
    .child(icon);
}

function tabControlSlot() {
  return h_flex().h(TAB_HEIGHT).self_end().flex_none().items_center();
}

function restoreSidebarButton(t) {
  return tabControlSlot().child(
    Button.new("restore-sidebar")
      .size(CHROME_BUTTON_SIZE)
      .flex_none()
      .flex()
      .items_center()
      .justify_center()
      .rounded(CHROME_BUTTON_RADIUS)
      .text_color(t.muted)
      .hover((s) => s.bg(t.hover).text_color(t.foreground))
      .focus((s) => s.bg(t.selected))
      .accessibility_label("Show sidebar")
      .tooltip("Show sidebar")
      .on_mouse_down("left", stopMouseDown)
      .on_click(toggleSidebar)
      .child(svg("mods/workspace-chrome/sidebar.svg").size(CHROME_ICON_SIZE)),
  );
}

function newTabButton(t) {
  const icon = svg("mods/workspace-chrome/plus.svg").size(CHROME_ICON_SIZE);
  return div()
    .h(TAB_HEIGHT)
    .self_end()
    .flex_none()
    .flex()
    .items_center()
    .child(chromeButton("tab-new", icon, "New tab", () => {
      openOverlay({ mod: "new-menu", kind: "popup", width: 250, height: 512 });
    }, t));
}

function captionButtons(win, { compact, windows }, t) {
  const iconSize = windows && !compact ? WINDOWS_CAPTION_ICON_SIZE : PROGRAM_ICON_SIZE;
  const size = compact ? COMPACT_CAPTION_SIZE : windows ? CHROME_BUTTON_SIZE : CAPTION_SIZE;
  const maximizeLabel = win.maximized ? "Restore" : "Maximize";
  const button = (id, glyph, label, command) => {
    const icon = svg(`mods/tabs/win-${glyph}.svg`).size(iconSize);
    return chromeButton(id, icon, label, () => run(command), t, !windows, size);
  };
  return h_flex()
    .ml(compact ? 0 : CAPTION_MARGIN)
    .gap(compact ? SMALL_GAP : CAPTION_GAP)
    .flex_none()
    .child(button("minimize", "min", "Minimize", "window.minimize"))
    .child(button("maximize", win.maximized ? "restore" : "max", maximizeLabel, "window.maximize"))
    .child(button("close-window", "close", "Close window", "window.close"));
}

function panelButton({ id, label, icon }, on, action, panelLabels, t) {
  return h_flex()
    .id(`panel-${id}`)
    .h(MENU_BUTTON_HEIGHT)
    .px(MENU_BUTTON_PADDING)
    .gap(MENU_LABEL_GAP)
    .flex_none()
    .items_center()
    .rounded(MENU_BUTTON_RADIUS)
    .text_size(TAB_FONT_SIZE)
    .font_medium()
    .text_color(on ? t.foreground : t.muted)
    .when(on, (el) => el.bg(t.selected))
    .hover((s) => s.bg(on ? t.selected : t.hover).text_color(t.foreground))
    .accessibility_label(label)
    .when(!panelLabels, (el) => el.tooltip(label))
    .cursor_pointer()
    .on_mouse_down("left", stopMouseDown)
    .on_click(action)
    .child(svg(icon).size(MENU_ICON_SIZE).flex_none())
    .when(panelLabels, (el) => el.child(label));
}

function menuSeparator(t) {
  return div()
    .h(MENU_SEPARATOR_HEIGHT)
    .w(MENU_SEPARATOR_WIDTH)
    .mx(MENU_SEPARATOR_MARGIN)
    .flex_none()
    .bg(t.border);
}

function tabFoot(side, color) {
  return svg(`mods/agents-tabs/foot-${side}.svg`)
    .size(TAB_FOOT_SIZE)
    .absolute()
    .bottom(0)
    .text_color(color);
}

function tabProgramIcon(program, active, ink) {
  const icon = program.tint ? svg(program.icon).text_color(ink) : image(program.icon);
  return div().flex_none().opacity(active ? 1 : 0.6).child(icon.size(PROGRAM_ICON_SIZE));
}

function statusIcon(status, t) {
  if (status === "working") {
    return svg("mods/workspace-chrome/spinner.svg")
      .size(TAB_ACTION_ICON_SIZE)
      .flex_none()
      .text_color(t.working)
      .spin(SPINNER_PERIOD_MS);
  }
  return div().size(STATUS_DOT_SIZE).rounded(STATUS_DOT_SIZE / 2).bg(t[status]);
}

function settleTabButton(id, color, hoverColor) {
  return div()
    .id(`settle-${id}`)
    .flex_none()
    .text_color(color)
    .hover((s) => s.text_color(hoverColor))
    .accessibility_label("Settle tab")
    .tooltip("Settle tab (hide while keeping running)")
    .on_mouse_down("left", stopMouseDown)
    .on_click((_event, cx) => {
      cx.stop_propagation();
      run("tab.settle", { id });
    })
    .child(svg("mods/tabs/win-min.svg").size(TAB_ACTION_ICON_SIZE));
}

function closeTabButton(id, terminal, color, hoverColor) {
  return div()
    .id(`close-${id}`)
    .flex_none()
    .text_color(color)
    .hover((s) => s.text_color(hoverColor))
    .accessibility_label("Close tab")
    .tooltip(terminal ? "Close tab (Shift+click: kill with sub-agents)" : "Close tab")
    .on_mouse_down("left", stopMouseDown)
    .on_click((event, cx) => {
      cx.stop_propagation();
      if (event.modifiers?.shift && terminal) {
        run("terminal.kill", { terminal });
      } else {
        run("tab.close", { id });
      }
    })
    .child(svg("mods/pane/close.svg").size(TAB_ACTION_ICON_SIZE));
}

export default class Tabs extends View {
  init() {
    this.pressed = null;
    this.scroll = ScrollHandle.new();
    this.swipe = { acc: 0, steps: 0, at: 0, last: 0 };
  }

  savePanel(space, value) {
    const panels = savedPanels();
    if (checking() || panels[space] === value) return;
    localStorage.setItem("panels", JSON.stringify({ ...panels, [space]: value }));
  }

  showPanel(value, cx) {
    const pending = { want: value };
    this.pending = pending;
    // The commands and a reset can both land before the next paint.
    cx.timer.after(PANEL_SYNC_TIMEOUT_MS, (cx) => {
      if (this.pending !== pending) return;
      this.pending = null;
      cx.notify();
    });
    if (value) {
      run("layout.select", { stack: "panel-body", child: value });
      run("layout.show", { id: "panel" });
    } else {
      run("layout.hide", { id: "panel" });
    }
  }

  choosePanel(space, value, cx) {
    if (space) this.savePanel(space.id, value);
    this.showPanel(value, cx);
  }

  syncSidebar(sidebar) {
    const previous = this.sidebarMode;
    const mode = this.sidebarMode = sidebarMode();
    if (!sidebar) return;

    const width = sidebar.size?.px ?? DEFAULT_SIDEBAR_WIDTH;
    // Only on a switch from rail, or while hidden: a visible sidebar being dragged narrow is the user's.
    if (mode === "hide" && !expanded(width) && (previous === "rail" || sidebar.hidden)) {
      if (previous === "rail" && !sidebar.hidden) hideSidebar();
      const remembered = shared(sidebarWidthKey());
      resizeSidebar(expanded(remembered) ? remembered : DEFAULT_SIDEBAR_WIDTH);
    } else if (mode === "rail" && previous === "hide" && sidebar.hidden) {
      if (expanded(width)) setShared(sidebarWidthKey(), width);
      resizeSidebar(railWidth());
      showSidebar();
    }
  }

  // One tab per wheel notch. A touchpad or smooth-scrolling mouse sends many
  // small events per gesture: a short swipe or one smoothed notch (about
  // 25 px) switches one tab, a longer swipe keeps going a tab per 60 px, at
  // most one every 100 ms so each shows.
  wheel(e) {
    if (e.delta_lines) {
      if (e.delta_lines.y) run(e.delta_lines.y > 0 ? "tab.prev" : "tab.next");
      return;
    }
    const s = this.swipe;
    const now = Date.now();
    // A pause or a reversal starts a new gesture even without a start event.
    if (e.touch_phase === "started" || now - s.at > SWIPE_PAUSE_MS || e.delta.y * s.acc < 0) {
      s.acc = 0;
      s.steps = 0;
    }
    s.at = now;
    s.acc += e.delta.y;
    const step = s.steps ? NEXT_SWIPE_STEP_PX : FIRST_SWIPE_STEP_PX;
    if (Math.abs(s.acc) < step || now - s.last < SWIPE_STEP_INTERVAL_MS) return;
    s.acc -= Math.sign(s.acc) * step;
    s.steps++;
    s.last = now;
    run(e.delta.y > 0 ? "tab.prev" : "tab.next");
  }

  // The first space follows the saved layout clicks. Only a space switch
  // restores a panel from the tab row's own store.
  syncPanel(space, panel, body, enabled, cx) {
    if (!space || !panel) return;
    const now = shownPanel(panel, body);
    const stored = savedPanels()[space.id];
    if (space.id !== this.space) {
      const switching = this.space !== undefined;
      this.space = space.id;
      this.pending = null;
      const want = enabled.includes(stored) ? stored : null;
      if (switching && want !== now) {
        this.showPanel(want, cx);
        return;
      }
    }
    if (this.pending && this.pending.want !== now) return;
    this.pending = null;
    // Keep choices for panels available in a different composition.
    if (now !== null || typeof stored !== "string" || enabled.includes(stored)) {
      this.savePanel(space.id, now);
    }
  }

  syncSelectedTab(selected, active) {
    if (selected === this.selected && active === this.selectedIndex) return;
    this.selected = selected;
    this.selectedIndex = active;
    if (active >= 0) this.scroll.scroll_to_item(active);
  }

  finishTabDrag(target, index, tabs) {
    const from = this.pressed;
    this.pressed = null;
    if (from && from !== target && tabs.some((tab) => tab.id === from)) {
      run("tab.move", { id: from, index: index + 1 });
    } else {
      run("tab.select", { id: target });
    }
  }

  tabFace(tab, index, state) {
    const { allPanes, colors, compact, space, tabs, tabWidth, t } = state;
    const { sheetColor, sheetInk, closeInk } = colors;
    const lead = allPanes.find((pane) => pane.tab === tab.id && pane.program?.agent)
      ?? allPanes.find((pane) => pane.tab === tab.id);
    const program = lead?.program;
    const name = label(tab, lead);
    const ink = tab.active ? sheetInk ?? t.foreground : t.muted;
    const squeeze = tab.active && tabWidth < TAB_NARROW_WIDTH;
    const hasStatus = tab.status === "working" || tab.status === "blocked" || tab.status === "done";

    return h_flex()
      .id(`tab-${tab.id}`)
      .h(TAB_HEIGHT)
      .px(squeeze ? SMALL_GAP : TAB_PADDING)
      .gap(squeeze ? SMALL_GAP : TAB_GAP)
      .rounded_t(TAB_RADIUS)
      .items_center()
      .flex_none()
      .text_size(TAB_FONT_SIZE)
      .when(tab.active, (el) => el
        .bg(sheetColor ?? t.background)
        .font_medium()
        .when(Number.isFinite(tabWidth), (el) => el
          .max_w(Math.max(0, tabWidth - (compact ? 0 : 2 * TAB_FOOT_SIZE)))
          .tooltip(name)))
      .when(!(tab.active && sheetColor), (el) => el.hover((s) => s.bg(t.hover)))
      .text_color(ink)
      .on_mouse_down("left", (event, cx) => {
        cx.stop_propagation();
        this.pressed = tab.id;
        if (event.click_count === 2) run("tab.rename", { id: tab.id });
      })
      .on_mouse_up("left", () => this.finishTabDrag(tab.id, index, tabs))
      .on_mouse_down("middle", (_event, cx) => {
        cx.stop_propagation();
        run("tab.close", { id: tab.id });
      })
      .on_mouse_down("right", (_event, cx) => {
        cx.stop_propagation();
        openOverlay({
          mod: "menu",
          kind: "popup",
          width: 200,
          props: { tab: "tab", target: { id: tab.id, space: space.id } },
        });
      })
      .when(Boolean(program?.icon), (el) => el.child(tabProgramIcon(program, tab.active, ink)))
      .child(div().min_w(0).max_w(TAB_LABEL_MAX_WIDTH).truncate().child(name))
      .when(!squeeze && Boolean(tab.zoomed), (el) => el.child(
        svg("mods/pane/unzoom.svg").size(TAB_ACTION_ICON_SIZE).flex_none().text_color(t.accent),
      ))
      .when(!squeeze && hasStatus, (el) => el.child(statusIcon(tab.status, t)))
      .when(tab.active && !squeeze, (el) => el.child(settleTabButton(tab.id, closeInk ?? t.dim, ink)))
      .when(tab.active && !squeeze, (el) => el.child(closeTabButton(tab.id, lead?.terminal ?? null, closeInk ?? t.dim, ink)));
  }

  tabSlot(tab, index, state) {
    const { active, compact, colors, t } = state;
    const feet = tab.active && !compact;
    const color = colors.sheetColor ?? t.background;
    return h_flex()
      .id(`tab-slot-${tab.id}`)
      .relative()
      .h(TAB_HEIGHT)
      .items_start()
      .flex_none()
      .when(feet, (el) => el.px(TAB_FOOT_SIZE))
      // A rename or status dot can push the active tab out of view.
      .when(index <= active, (el) => el.on_size_change((_size, cx) => this.revealTab(active, cx)))
      .child(this.tabFace(tab, index, state))
      .when(feet, (el) => el.child(tabFoot("left", color).left(0)))
      .when(feet, (el) => el.child(tabFoot("right", color).right(0)));
  }

  revealTab(active, cx) {
    if (active < 0) return;
    this.scroll.scroll_to_item(active);
    cx.notify();
  }

  tabScroller(state) {
    const { active, tabs } = state;
    const row = h_flex()
      .id("tab-scroll")
      .h_full()
      .items_end()
      .overflow_x_scroll()
      .track_scroll(this.scroll)
      .on_size_change((_size, cx) => this.revealTab(active, cx))
      .children(tabs.map((tab, index) => this.tabSlot(tab, index, state)));
    return div()
      .relative()
      .flex_initial()
      .min_w(0)
      .h_full()
      .child(row)
      .when(tabs.length > 0, (el) => el.child(
        Scrollbar.horizontal("tab-scroll")
          .viewport_from_layout()
          .absolute()
          .top(SCROLLBAR_TOP)
          .left(0)
          .right(0)
          .h(SCROLLBAR_HEIGHT),
      ));
  }

  agentsMenu(files, root, space, currentPanel, panelLabels, t) {
    const fileButton = (item) => {
      const on = currentPanel === item.id;
      const choose = (_event, cx) => this.choosePanel(space, on ? null : item.id, cx);
      return panelButton(item, on, choose, panelLabels, t);
    };
    const agentButton = (item) => {
      if (item.overlay) {
        const toggle = () => run("mod.open", { name: item.overlay });
        return panelButton(item, false, toggle, panelLabels, t);
      }
      const node = findNode(root, item.id);
      const toggle = () => run("layout.toggle", { id: item.id });
      return panelButton(item, node && !node.hidden, toggle, panelLabels, t);
    };
    return h_flex()
      .id("agents-menu")
      .h(MENU_HEIGHT)
      .px(MENU_PADDING)
      .flex_none()
      .items_center()
      .rounded(MENU_RADIUS)
      .border_1()
      .border_color(t.border)
      .bg(t.chrome)
      .children(files.map(fileButton))
      .when(files.length > 0, (el) => el.child(menuSeparator(t)))
      .children(AGENT_MENU.map(agentButton));
  }

  render(cx) {
    const t = theme();
    const space = spaces().find((space) => space.active);
    const tabs = (space?.tabs ?? []).filter((tab) => !tab.settled || tab.active);
    const active = tabs.findIndex((tab) => tab.active);
    const selected = tabs[active]?.id;
    const allPanes = panes();
    const root = layout();
    const sidebar = findNode(root, SIDEBAR.id);
    const win = window();
    rememberWidth(root, sidebar);
    this.syncSidebar(sidebar);
    syncLeftMargin(root, sidebar);
    this.syncSelectedTab(selected, active);

    const enabled = shared("workspace.panels") ?? ["files", "changes"];
    const files = FILE_MENU.filter(({ id }) => enabled.includes(id));
    const zoom = settings().zoom;
    const rowWidth = (this.rowWidth ?? Infinity) / zoom;
    const padding = trafficLightPadding(root, sidebar, win, zoom);
    const metrics = rowMetrics(rowWidth, padding, win, sidebar?.hidden, files);
    const colors = sheetColors(allPanes, selected);
    const state = { active, allPanes, colors, space, tabs, t, ...metrics };

    const panel = findNode(root, "panel");
    const body = findNode(root, "panel-body");
    this.syncPanel(space, panel, body, enabled, cx);
    const menu = this.agentsMenu(files, root, space, shownPanel(panel, body), metrics.panelLabels, t);

    return h_flex()
      .id("sheet-tab-row")
      .relative()
      .size_full()
      .min_w(0)
      .pl(metrics.left)
      .pr(metrics.right)
      .on_size_change(({ width }, cx) => {
        if (width === this.rowWidth) return;
        this.rowWidth = width;
        cx.notify();
      })
      .on_window_mouse_move((event) => {
        if (event.pressed_button !== "left") this.pressed = null;
      })
      .on_mouse_up("left", () => { this.pressed = null; })
      .on_scroll_wheel((event) => this.wheel(event))
      .when(Boolean(sidebar?.hidden), (el) => el.child(restoreSidebarButton(t)))
      .child(this.tabScroller(state))
      .child(newTabButton(t))
      .child(div().flex_1())
      .child(tabControlSlot().child(menu)
        .when(win?.buttons, (el) => el.child(captionButtons(win, metrics, t))));
  }
}
