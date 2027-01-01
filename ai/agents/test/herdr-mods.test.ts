// Pure parsing and state helpers in the Herdr mods, imported under stub host modules:
// run summaries, report args, clipping, tree visibility, shortcuts, spaces and sidebar state.
import { deepStrictEqual, equal, match, rejects } from "node:assert/strict";
import {
  hasReport,
  isLiveRun,
  openReportArgs,
  readableRunState,
  uniqueRuns,
} from "../herdr-app/mods/agent-panels/run.js";
import {
  clip,
  execJson,
  findNode as panelFindNode,
  shown as panelShown,
} from "../herdr-app/mods/agent-panels/kit.js";
import { formatShortcut } from "../herdr-app/mods/sharp-side/menus.js";
import { place } from "../herdr-app/mods/sharp-side/spaces.js";
import {
  expanded,
  findNode,
  rememberWidth,
  shown,
  sidebarWidthKey,
  syncLeftMargin,
  toggleSidebar,
} from "../herdr-app/mods/sharp-side/sidebar.js";

type HostCall = [string, unknown];
type ExecResult = { code: number; stdout: string; stderr: string };
type Host = {
  shared: Record<string, unknown>;
  layout: unknown;
  layoutOptions: Record<string, unknown>;
  window: { platform?: string } | null;
  calls: HostCall[];
  exec: (program: string, args: string[], options?: unknown) => Promise<ExecResult>;
};
const host: Host = {
  shared: {},
  layout: null,
  layoutOptions: {},
  window: { platform: "linux" },
  calls: [],
  exec: () => {
    throw new Error("unexpected exec");
  },
};
(globalThis as { __herdr?: Host }).__herdr = host;
const sharedState = (): Record<string, unknown> => host.shared;

function resetHost(patch: Partial<Host> = {}) {
  Object.assign(host, {
    shared: {},
    layout: null,
    layoutOptions: {},
    window: { platform: "linux" },
    calls: [],
    exec: () => {
      throw new Error("unexpected exec");
    },
  }, patch);
}

Deno.test("run summaries detect live runs, reports and readable state", () => {
  equal(isLiveRun({ address: "term-1" }), true);
  equal(isLiveRun({ address: "" }), false);
  equal(isLiveRun({}), false);
  equal(hasReport({ report_path: "/tmp/report.md" }), true);
  equal(hasReport({ report: "done" }), true);
  equal(hasReport({ report: "  \n " }), false);
  equal(hasReport({}), false);
  for (
    const [state, text] of [
      [undefined, "Unknown"],
      ["", "Unknown"],
      ["blocked", "Waiting"],
      ["BLOCKED", "Waiting"],
      ["running", "Running"],
      ["needs_input", "Needs Input"],
      ["timed_out", "Timed Out"],
    ] as const
  ) {
    equal(readableRunState({ state }), text);
  }
  const runs = [
    { id: "a", name: "one", state: "running" },
    { id: "a", name: "dup id", state: "done" },
    { name: "snap", started_at: 1, task: "t", state: "running" },
    { name: "snap", started_at: 1, task: "t", state: "done" },
    { name: "snap", started_at: 2, task: "t" },
    { id: "b", name: "snap", started_at: 1, task: "t" },
  ];
  deepStrictEqual(
    uniqueRuns(runs).map((item: { state?: string; id?: string; started_at?: number }) =>
      item.state ?? item.id ?? item.started_at
    ),
    ["running", "running", 2, "b"],
  );
  deepStrictEqual(uniqueRuns(undefined), []);
});

Deno.test("openReportArgs sanitizes the report name and passes path and text", () => {
  const args = openReportArgs({ id: "a/b c", report_path: "/tmp/r.md", report: "hello" });
  equal(args[0], "-c");
  match(args[1], /exec emacsclient -n -r "\$file"/);
  deepStrictEqual(args.slice(2), ["sh", "/tmp/r.md", "a_b_c", "hello"]);
  deepStrictEqual(openReportArgs({ name: "note 1", report: "text" }).slice(3), ["", "note_1", "text"]);
});

Deno.test("clip flattens text and truncates with an ellipsis", () => {
  equal(clip("  first \n second  ", 20), "first second");
  equal(clip("abcdefghij", 5), "abcd…");
  equal(clip("abcdefghij", 1), "…");
  equal(clip(undefined, 5), "");
});

for (
  const [name, find, isShown] of [
    ["agent-panels", panelFindNode, panelShown],
    ["sharp-side", findNode, shown],
  ] as const
) {
  Deno.test(`${name} finds nested nodes and hides those under a hidden ancestor`, () => {
    const deep = { id: "deep" };
    const hiddenLeaf = { id: "hidden-leaf" };
    const root = {
      id: "root",
      children: [
        { id: "hidden", hidden: true, children: [hiddenLeaf] },
        { id: "branch", children: [deep] },
      ],
    };
    equal(find(root, "deep"), deep);
    equal(find(root, "missing"), null);
    equal(isShown(root, "deep"), true);
    equal(isShown(root, "hidden-leaf"), false);
    equal(isShown({ id: "x", hidden: true }, "x"), false);
    equal(isShown(null, "x"), false);
  });
}

Deno.test("execJson parses stdout and reports command failures", async () => {
  resetHost();
  const seen: unknown[] = [];
  host.exec = (program, args, options) => {
    seen.push([program, args, options]);
    return Promise.resolve({ code: 0, stdout: '{"ok":1}', stderr: "" });
  };
  deepStrictEqual(await execJson("agent-board", ["--json"], { timeout: 10 }), { ok: 1 });
  deepStrictEqual(seen, [["agent-board", ["--json"], { timeout: 10 }]]);
  host.exec = () => Promise.resolve({ code: 1, stdout: "", stderr: "  bad flag \n" });
  await rejects(execJson("agent-board", ["--json"], {}), /bad flag/);
  host.exec = () => Promise.resolve({ code: 2, stdout: "", stderr: "   " });
  await rejects(execJson("agent-board", ["--json"], {}), /agent-board failed/);
  host.exec = () => Promise.resolve({ code: 0, stdout: "not json", stderr: "" });
  await rejects(execJson("agent-board", ["--json"], {}), /JSON/);
});

Deno.test("formatShortcut renders modifiers, aliases and invalid strokes", () => {
  for (
    const [keys, mac, expected] of [
      ["ctrl-shift-A", false, "Ctrl ⇧ A"],
      ["ctrl-shift-A", true, "⌃⇧A"],
      ["cmd-escape", false, "Super Esc"],
      ["cmd-escape", true, "⌘Esc"],
      ["secondary-pageup", false, "Ctrl Page Up"],
      ["secondary-pageup", true, "⌘Page Up"],
      ["alt-fn-pagedown", false, "Alt Fn Page Down"],
      ["CTRL-SHIFT-k", false, "Ctrl ⇧ K"],
      ["ctrl-k ctrl-shift-p", false, "Ctrl K, Ctrl ⇧ P"],
      ["ctrl--", false, "Ctrl -"],
      ["shift", false, "⇧"],
      ["ctrl-a-b", false, "ctrl-a-b"],
      ["", false, ""],
      [undefined, false, ""],
    ] as const
  ) {
    equal(formatShortcut(keys, mac), expected, `${keys} mac=${mac}`);
  }
});

Deno.test("place prefers the first live pane folder of the space and falls back to its folder", () => {
  const space = { folder: "/home/base", tabs: [{ id: "t1" }, { id: "t2" }] };
  deepStrictEqual(place(space, [
    { tab: "other", cwd: "/other" },
    { tab: "t1" },
    { tab: "t2", cwd: "/worktree" },
    { tab: "t1", cwd: "/later" },
  ]), "/worktree");
  equal(place(space, [{ tab: "other", cwd: "/other" }]), "/home/base");
  equal(place({ folder: "/only" }, []), "/only");
  equal(place({ folder: "/only" }, [{ tab: "t1", cwd: "/early" }]), "/only");
});

Deno.test("sidebar width expansion, inheritance and margin sync follow layout state", () => {
  equal(expanded(160), true);
  equal(expanded(159), false);
  equal(expanded("160"), false);
  equal(expanded(undefined), false);

  resetHost({ shared: { layout: "main" } });
  equal(sidebarWidthKey(), JSON.stringify(["sidebar.width", "main"]));
  equal(sidebarWidthKey("other"), JSON.stringify(["sidebar.width", "other"]));
  rememberWidth({}, { hidden: false, size: { px: 200 } });
  deepStrictEqual(sharedState(), { layout: "main" });

  resetHost({ shared: { layout: "main", "sidebar.width": 300 } });
  const visibleNarrowKey = sidebarWidthKey();
  rememberWidth({}, { hidden: false, size: { px: 100 } });
  equal(sharedState()[visibleNarrowKey], 300);

  resetHost({ shared: { layout: "main", [sidebarWidthKey("base")]: 240 } });
  const inheritedKey = sidebarWidthKey();
  rememberWidth({ cloned_from: { name: "base" } }, { hidden: true, size: { px: 100 } });
  equal(sharedState()[inheritedKey], 240);

  resetHost({ shared: { layout: "main", [sidebarWidthKey()]: 220, "sidebar.width": 300 } });
  const existingKey = sidebarWidthKey();
  rememberWidth({}, { hidden: true, size: { px: 100 } });
  equal(sharedState()[existingKey], 220);

  resetHost({ shared: { layout: "main", "sidebar.width": 300 } });
  const fallbackKey = sidebarWidthKey();
  rememberWidth({}, { hidden: true, size: { px: 100 } });
  equal(sharedState()[fallbackKey], 300);

  resetHost({ shared: { layout: "main" } });
  rememberWidth({}, { hidden: true, size: { px: 100 } });
  equal(sharedState()[sidebarWidthKey()], undefined);

  const layout = { id: "root", children: [{ id: "sheet-left-margin", hidden: true }] };
  resetHost({ layout });
  syncLeftMargin(layout, { hidden: true });
  deepStrictEqual(host.calls, [["layout.show", { id: "sheet-left-margin" }]]);
  host.calls = [];
  layout.children[0].hidden = false;
  syncLeftMargin(layout, { hidden: false });
  deepStrictEqual(host.calls, [["layout.hide", { id: "sheet-left-margin" }]]);
  host.calls = [];
  syncLeftMargin(layout, { hidden: true });
  deepStrictEqual(host.calls, []);
  syncLeftMargin({ id: "root", children: [] }, { hidden: true });
  deepStrictEqual(host.calls, []);
});

Deno.test("toggleSidebar collapses to a rail, hides or restores the remembered width", () => {
  for (const [platform, rail] of [["linux", 44], ["macos", 76]] as const) {
    resetHost({
      shared: { layout: "main" },
      window: { platform },
      layout: { id: "root", children: [{ id: "sidebar", hidden: false, size: { px: 200 } }] },
      layoutOptions: { sidebar_button: "rail" },
    });
    toggleSidebar();
    equal(sharedState()[sidebarWidthKey()], 200);
    deepStrictEqual(host.calls, [["layout.resize", { id: "sidebar", px: rail }]]);
  }

  resetHost({
    shared: { layout: "main" },
    layout: { id: "root", children: [{ id: "sidebar", hidden: false, size: { px: 200 } }] },
    layoutOptions: { sidebar_button: "hide" },
  });
  toggleSidebar();
  equal(sharedState()[sidebarWidthKey()], 200);
  deepStrictEqual(host.calls, [
    ["layout.hide", { id: "sidebar" }],
    ["layout.show", { id: "sheet-left-margin" }],
  ]);

  resetHost({
    shared: { layout: "main", [sidebarWidthKey()]: 220 },
    layout: { id: "root", children: [{ id: "sidebar", hidden: true, size: { px: 100 } }] },
  });
  toggleSidebar();
  deepStrictEqual(host.calls, [
    ["layout.resize", { id: "sidebar", px: 220 }],
    ["layout.show", { id: "sidebar" }],
    ["layout.hide", { id: "sheet-left-margin" }],
  ]);

  resetHost({
    shared: { layout: "main", [sidebarWidthKey()]: 220 },
    layout: { id: "root", children: [{ id: "sidebar", hidden: false, size: { px: 100 } }] },
  });
  toggleSidebar();
  deepStrictEqual(host.calls, [["layout.resize", { id: "sidebar", px: 220 }]]);

  resetHost({
    shared: { layout: "main" },
    layout: { id: "root", children: [{ id: "sidebar", hidden: true, size: { px: 100 } }] },
  });
  toggleSidebar();
  deepStrictEqual(host.calls, [
    ["layout.resize", { id: "sidebar", px: 268 }],
    ["layout.show", { id: "sidebar" }],
    ["layout.hide", { id: "sheet-left-margin" }],
  ]);

  resetHost({ layout: { id: "root", children: [] } });
  toggleSidebar();
  deepStrictEqual(host.calls, []);
});
