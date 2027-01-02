// Modified from Herdr's sheet-tabs/main.js (Apache-2.0): see ../NOTICE.
// Tab row of the agents layout. Always on screen, so it also announces
// permission requests even when the board is closed.

import { div, image, svg } from "gpui-kit";
import { Button, h_flex, Scrollbar, ScrollHandle } from "gpui-base";
import {
  checking, exec, layout, notify, openOverlay, panes, run, setShared, settings,
  shared, spaces, theme, window,
} from "herdr";
import {
  DEFAULT_SIDEBAR_WIDTH, SIDEBAR, expanded, findNode, hideSidebar, railWidth,
  rememberWidth, resizeSidebar, showSidebar, sidebarMode, sidebarWidthKey,
  syncLeftMargin, toggleSidebar,
} from "./sidebar.js";

const TAB_HEIGHT = 35;
const CHROME_SIZE = 28;
const PERMISSION_POLL_MS = 10000;

const FILE_MENU = [
  { id: "files", label: "Files", icon: "mods/files/file.svg", width: 60 },
  { id: "changes", label: "Changes", icon: "mods/changes/changes.svg", width: 84 },
];
const AGENT_MENU = [
  { id: "board", label: "Board", icon: "mods/sharp-side/board.svg", width: 68 },
  { id: "models", label: "Models", icon: "mods/sharp-side/models.svg", width: 78 },
  {
    id: "extensions",
    label: "Extensions",
    icon: "mods/sharp-side/extensions.svg",
    width: 104,
    overlay: "agent-panels",
  },
];

export class Tabs {
  init(_props, cx) {
    this.pressed = null;
    this.scroll = ScrollHandle.new();
    this.swipe = { acc: 0, steps: 0, at: 0, last: 0 };
    this.announced = [];
    this.polling = false;
    if (!checking()) cx.timer.every(PERMISSION_POLL_MS, (cx) => this.pollPermissions(cx));
  }

  pollPermissions(cx) {
    if (this.polling) return;
    this.polling = true;
    cx.spawn(async () => {
      try {
        const result = await exec("agent-board", ["--json"], { on: null, timeout: 90000 });
        if (result.code !== 0) throw new Error(result.stderr.trim() || "agent-board failed");
        this.announce(JSON.parse(result.stdout).permissions);
      } catch (error) {
        console.log(String(error));
      }
      this.polling = false;
    });
  }

  announce(permissions) {
    for (const { id, tag, detail } of permissions) {
      if (this.announced.includes(id)) continue;
      notify({ title: `Permission: ${tag}`, body: detail.slice(0, 120), level: "warning" });
    }
    this.announced = permissions.map(({ id }) => id);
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
    cx.timer.after(1000, (cx) => {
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
    if (e.touch_phase === "started" || now - s.at > 250 || e.delta.y * s.acc < 0) {
      s.acc = 0;
      s.steps = 0;
    }
    s.at = now;
    s.acc += e.delta.y;
    const step = s.steps ? 60 : 20;
    if (Math.abs(s.acc) < step || now - s.last < 100) return;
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

  revealTab(active, cx) {
    if (active < 0) return;
    this.scroll.scroll_to_item(active);
    cx.notify();
  }

  tabFace(tab, index, state) {
    const { allPanes, colors, space, tabs, tabWidth, t } = state;
    const { sheetColor, sheetInk, closeInk } = colors;
    const lead = allPanes.find((p) => p.tab === tab.id && p.program?.agent)
      ?? allPanes.find((p) => p.tab === tab.id);
    const program = lead?.program;
    const name = label(tab, lead);
    const ink = tab.active ? sheetInk ?? t.foreground : t.muted;
    const squeeze = tab.active && tabWidth < 145;
    const hasStatus = tab.status === "working" || tab.status === "blocked" || tab.status === "done";

    return h_flex()
      .id(`tab-${tab.id}`)
      .h(TAB_HEIGHT)
      .px(squeeze ? 4 : 13)
      .gap(squeeze ? 4 : 7)
      .items_center()
      .flex_none()
      .text_size(12.5)
      .when(tab.active, (el) => el
        .bg(sheetColor ?? t.background)
        .font_medium()
        .when(Number.isFinite(tabWidth), (el) => el.max_w(tabWidth).tooltip(name)))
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
      .child(div().min_w(0).max_w(170).truncate().child(name))
      .when(!squeeze && Boolean(tab.zoomed), (el) => el.child(
        svg("mods/pane/unzoom.svg").size(12).flex_none().text_color(t.accent),
      ))
      .when(!squeeze && hasStatus, (el) => el.child(statusIcon(tab.status, t)))
      .when(tab.active && !squeeze, (el) => el.child(
        tabActionButton(`settle-${tab.id}`, "mods/tabs/win-min.svg", "Settle tab",
          "Settle tab (hide while keeping running)", closeInk ?? t.dim, ink, () => run("tab.settle", { id: tab.id })),
      ))
      .when(tab.active && !squeeze, (el) => el.child(closeTabButton(tab.id, lead?.terminal ?? null, closeInk ?? t.dim, ink)));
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
      .children(tabs.map((tab, index) => h_flex()
        .id(`tab-slot-${tab.id}`)
        .relative()
        .h(TAB_HEIGHT)
        .items_start()
        .flex_none()
        // A rename or status dot can push the active tab out of view.
        .when(index <= active, (el) => el.on_size_change((_size, cx) => this.revealTab(active, cx)))
        .child(this.tabFace(tab, index, state))));
    return div()
      .relative()
      .flex_initial()
      .min_w(0)
      .h_full()
      .child(row)
      .when(tabs.length > 0, (el) => el.child(
        Scrollbar.horizontal("tab-scroll").viewport_from_layout().absolute().top(6).left(0).right(0).h(9),
      ));
  }

  agentsMenu(files, root, space, currentPanel, panelLabels, t) {
    const fileButton = (item) => {
      const on = currentPanel === item.id;
      return panelButton(item, on, (_e, cx) => this.choosePanel(space, on ? null : item.id, cx), panelLabels, t);
    };
    const agentButton = (item) => {
      if (item.overlay) {
        return panelButton(item, false, () => run("mod.open", { name: item.overlay }), panelLabels, t);
      }
      const node = findNode(root, item.id);
      return panelButton(item, Boolean(node && !node.hidden), () => run("layout.toggle", { id: item.id }), panelLabels, t);
    };
    return h_flex()
      .id("agents-menu")
      .h(34)
      .px(2)
      .flex_none()
      .items_center()
      .border_1()
      .border_color(t.border)
      .bg(t.chrome)
      .children(files.map(fileButton))
      .when(files.length > 0, (el) => el.child(div().h(16).w(1).mx(3).flex_none().bg(t.border)))
      .children(AGENT_MENU.map(agentButton));
  }

  render(cx) {
    const t = theme();
    const space = spaces().find((s) => s.active);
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
    const metrics = rowMetrics(rowWidth, trafficLightPadding(root, sidebar, win, zoom), win, sidebar?.hidden, files);
    const state = { active, allPanes, colors: sheetColors(allPanes, selected), space, tabs, t, ...metrics };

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
      .when(Boolean(sidebar?.hidden), (el) => el.child(
        tabControlSlot().child(chromeButton("restore-sidebar",
          svg("mods/workspace-chrome/sidebar.svg").size(15), "Show sidebar", toggleSidebar, t, { focusable: true })),
      ))
      .child(this.tabScroller(state))
      .child(tabControlSlot().child(chromeButton("tab-new",
        svg("mods/workspace-chrome/plus.svg").size(15), "New tab",
        () => openOverlay({ mod: "new-menu", kind: "popup", width: 250, height: 512 }), t)))
      .child(div().flex_1())
      .child(tabControlSlot().child(menu)
        .when(win?.buttons, (el) => el.child(captionButtons(win, metrics, t))));
  }
}

// Same as the agents mod: drops a status glyph, keeps a leading bracket or quote.
const clean = (title) => (title ?? "")
  .replace(/^[^\p{L}\p{N}\p{Ps}\p{Pi}]+/u, "")
  .replace(/^\[ [!.] \] /, "")
  .trim();

const stopMouseDown = (_event, cx) => cx.stop_propagation();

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
    const v = channel / 255;
    return v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
  };
  const [r, g, b] = [1, 3, 5].map((i) => linear(parseInt(hex.slice(i, i + 2), 16)));
  const light = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  return (light + 0.05) / 0.05 >= 1.05 / (light + 0.05) ? "#000000" : "#ffffff";
}

function mix(background, foreground, weight) {
  return "#" + [1, 3, 5].map((i) => {
    const base = parseInt(background.slice(i, i + 2), 16);
    const ink = parseInt(foreground.slice(i, i + 2), 16);
    return Math.round(base + (ink - base) * weight).toString(16).padStart(2, "0");
  }).join("");
}

const shownPanel = (panel, body) => panel && !panel.hidden ? body?.active ?? null : null;

function savedPanels() {
  try {
    const panels = JSON.parse(localStorage.getItem("panels") ?? "{}");
    if (panels && typeof panels === "object" && !Array.isArray(panels)) return panels;
  } catch {}
  return {};
}

function trafficLightPadding(root, sidebar, win, zoom) {
  if (win?.platform !== "macos" || win.titlebar !== "none" || win.fullscreen || !root?.traffic_lights) return 0;
  // A saved rail or dragged-narrow sidebar may not cover the window buttons.
  const sidebarWidth = sidebar?.hidden ? 0 : sidebar?.size?.px ?? 0;
  return Math.max(0, (root.traffic_lights[0] + 64) / zoom - sidebarWidth);
}

function rowMetrics(rowWidth, lightsPadding, win, sidebarHidden, files) {
  const windows = win?.platform === "windows";
  const captions = win?.buttons ? 3 * (windows ? CHROME_SIZE : 22) + 32 : 0;
  const restore = sidebarHidden ? CHROME_SIZE : 0;
  const compact = rowWidth - Math.max(11, lightsPadding) - 12 - captions - restore - CHROME_SIZE < 90;
  const left = Math.max(compact ? 4 : 11, lightsPadding);
  const right = compact ? 4 : 12;
  const captionWidth = win?.buttons && compact ? 68 : captions;
  const tabRoom = rowWidth - left - right - restore - captionWidth - CHROME_SIZE;
  const menuFrame = 6 + (files.length ? 7 : 0);
  const sumWidths = (sum, entry) => sum + entry.width;
  const labelWidth = AGENT_MENU.reduce(sumWidths, files.reduce(sumWidths, menuFrame));
  // Keep enough room for the active tab before showing menu labels.
  const panelLabels = tabRoom >= 110 + labelWidth;
  const menuWidth = panelLabels ? labelWidth : menuFrame + (files.length + AGENT_MENU.length) * 28;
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

const tabControlSlot = () => h_flex().h(TAB_HEIGHT).self_end().flex_none().items_center();

function chromeButton(id, icon, label, action, t, { round = false, size = CHROME_SIZE, focusable = false } = {}) {
  return (focusable ? Button.new(id).focus((s) => s.bg(t.selected)) : div().id(id))
    .size(size)
    .flex_none()
    .flex()
    .items_center()
    .justify_center()
    .when(round, (el) => el.bg(t.raised))
    .text_color(t.muted)
    .hover((s) => s.bg(t.hover).text_color(t.foreground))
    .accessibility_label(label)
    .tooltip(label)
    .on_mouse_down("left", stopMouseDown)
    .on_click(action)
    .child(icon);
}

function captionButtons(win, { compact, windows }, t) {
  const iconSize = windows && !compact ? 16 : 14;
  const size = compact ? 20 : windows ? CHROME_SIZE : 22;
  const button = (id, glyph, label, command) =>
    chromeButton(id, svg(`mods/tabs/win-${glyph}.svg`).size(iconSize), label, () => run(command), t, { round: !windows, size });
  return h_flex()
    .ml(compact ? 0 : 16)
    .gap(compact ? 4 : 8)
    .flex_none()
    .child(button("minimize", "min", "Minimize", "window.minimize"))
    .child(button("maximize", win.maximized ? "restore" : "max", win.maximized ? "Restore" : "Maximize", "window.maximize"))
    .child(button("close-window", "close", "Close window", "window.close"));
}

function panelButton({ id, label, icon }, on, action, panelLabels, t) {
  return h_flex()
    .id(`panel-${id}`)
    .h(28)
    .px(7)
    .gap(6)
    .flex_none()
    .items_center()
    .text_size(12.5)
    .font_medium()
    .text_color(on ? t.foreground : t.muted)
    .when(on, (el) => el.bg(t.selected))
    .hover((s) => s.bg(on ? t.selected : t.hover).text_color(t.foreground))
    .accessibility_label(label)
    .when(!panelLabels, (el) => el.tooltip(label))
    .cursor_pointer()
    .on_mouse_down("left", stopMouseDown)
    .on_click(action)
    .child(svg(icon).size(14).flex_none())
    .when(panelLabels, (el) => el.child(label));
}

function tabProgramIcon(program, active, ink) {
  const icon = program.tint ? svg(program.icon).text_color(ink) : image(program.icon);
  return div().flex_none().opacity(active ? 1 : 0.6).child(icon.size(14));
}

function statusIcon(status, t) {
  if (status === "working") {
    return svg("mods/workspace-chrome/spinner.svg").size(12).flex_none().text_color(t.working).spin(900);
  }
  return div().size(6).bg(t[status]);
}

function tabActionButton(id, icon, label, tooltip, color, hoverColor, action) {
  return div()
    .id(id)
    .flex_none()
    .text_color(color)
    .hover((s) => s.text_color(hoverColor))
    .accessibility_label(label)
    .tooltip(tooltip)
    .on_mouse_down("left", stopMouseDown)
    .on_click((event, cx) => {
      cx.stop_propagation();
      action(event);
    })
    .child(svg(icon).size(12));
}

function closeTabButton(id, terminal, color, hoverColor) {
  const tooltip = terminal ? "Close tab (Shift+click: kill with sub-agents)" : "Close tab";
  return tabActionButton(`close-${id}`, "mods/pane/close.svg", "Close tab", tooltip, color, hoverColor, (event) => {
    if (event.modifiers?.shift && terminal) run("terminal.kill", { terminal });
    else run("tab.close", { id });
  });
}
