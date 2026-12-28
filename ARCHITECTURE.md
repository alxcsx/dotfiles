# Architecture

This repository turns a checkout into a configured workstation or server. The
installer applies changes to a machine; the scripts and config it installs are
what run afterward. Start with `README.md` for commands, `hosts/README.md` for
machine profiles, and `arch_server/README.md` for server setup.

## Floorplan

```mermaid
flowchart LR
    Host[Machine selection] --> Dot[Installer engine]
    Dot --> Base[Toolchain and Unix base]
    Dot --> Work[Shell, terminal and editor]
    Dot --> OS[Desktop and server integration]
    Dot --> Agents[Agent tools and adapters]
    Dot --> Models[Local model service]
    Agents -. optional local models .-> Models
```

## Reading order

1. **Installer.** Read `dot`, then `src/dot/main.clj` and `src/dot/resolve.clj` for the path from command to ordered modules.
   Read `src/dot/module.clj`, `src/dot/step.clj`, `src/dot/exec.clj`, and `src/dot/state.clj` to see how declarations become actions and recorded results.
2. **Host inputs.** Read `hosts/janga/modules`, `hosts/varzea/modules`, or `hosts/derby/modules` to see what the machine requests.
   For an example of module-owned machine settings, open `local-ai/hosts/janga/preset.ini`.
3. **Dev.** Start in `dev/module.clj` to see how package tools and language tools get onto a fresh machine.
   Read `dev/shell/env.zsh` to see the environment those tools expect.
4. **Unix base.** Start in `unix_base/module.clj` for shared machine setup, including Linux DNS configuration.
   Open `unix_base/bin/mntssh` for an example of a helper installed by the manifest but run on demand.
5. **Zsh.** Read `zsh/module.clj` to find the startup files and where they are installed.
   Compare `zsh/.zshenv` and `zsh/.zshrc` to see where environment and interactive snippets enter the shell. Shared aliases live in `zsh/modules/aliases.zsh`; a module's own go in its shell folder, such as `ai/shell/rc.zsh`.
6. **Kitty.** Read `kitty/module.clj` for the small install surface.
   Terminal behavior and appearance live in `kitty/kitty.conf` and `kitty/theme.conf`, not in installer code.
7. **Emacs.** Read `emacs/module.clj` for editor installation and launchers.
   Start at `emacs/config/init.el` for behavior inside the running editor.
8. **Arch desktop.** Read `arch_desktop/module.clj` to see how the installer builds and places desktop config.
   Open `arch_desktop/hypr/hyprland.fnl` to follow the compositor config from its entry point; keybindings are in `arch_desktop/hypr/input.fnl`.
9. **Arch server.** Read `arch_server/module.clj` to see the shared setup and the opt-in boundary for `arch_server/network/`, `arch_server/healthguard/`, and `arch_server/backup/`.
   The maintenance launcher under `arch_server/maint_console/` is linked by this manifest, while `arch_server/services/` is operated separately as described in `arch_server/SERVICES.md`.
10. **macOS.** Read `macos/module.clj` for OS preferences and desktop tools, then `macos/aerospace/aerospace.toml` for workspace behavior.
    The nested `macos/emacs-client/module.clj` builds the app and registers its LaunchAgent; the parent calls its install phase rather than selecting it as a host module.
11. **AI.** Start in `ai/module.clj` to see what is installed, linked, merged into existing settings, or run interactively.
    Follow `ai/bin/ask` into `ai/src/agent/ask.clj` for work that happens after installation (see below).
12. **Local AI.** Read `local-ai/module.clj` for installation, then `local-ai/src/ops/local_ai_pull.clj` for model acquisition.
    At runtime `local-ai/llamacpp/llama-router.sh` supervises the processes and `local-ai/llamacpp/llama-proxy.ts` sits between clients and the inference server.

## Installer flow

```mermaid
flowchart LR
    CLI[CLI and host input] --> Plan[Manifest loading and ordering]
    Plan --> Steps[Run module steps]
    Steps --> State[Record successful modules]
    Plan --> Preview[Print plan and stop]
```

1. `dot` changes to the checkout directory and hands off to `src/dot/main.clj`.
2. `src/dot/main.clj` chooses explicit names or a host list; `src/dot/resolve.clj` loads the manifests and orders the selection against installed state.
3. `src/dot/module.clj` turns the declarations into step builders. A plan stops before calling those builders.
4. On the execution path, `src/dot/main.clj` enters the session in `src/dot/exec.clj`, runs setup, then sends each module's requirements and install steps to `src/dot/step.clj`.
5. `src/dot/state.clj` records successful modules on real runs. Status reads this record; it does not inspect each package or link to prove it still exists.

## AI after installation

```mermaid
flowchart LR
    Ask[Ask and routing] --> HC[Herdr Core child terminal]
    HC --> Hooks[Harness hooks and report]
    Hooks --> Journal[Run files and journal]
    Journal --> Readers[Board and analytics]
    Hooks --> Parent[Parent terminal]
```

1. `ai/src/agent/ask.clj` dispatches a launch to `ai/src/agent/spawn.clj`. Routing combines the task or spec with roles, model availability, quota, and kits; start with `ai/agents/roles.json`, `ai/agents/task.schema.json`, and `ai/agents/kits.json` for inputs.
2. `ai/src/agent/spawn.clj` records the launch and starts the selected harness in a Herdr Core terminal with run context. `ai/src/agent/watch.clj` watches delegated runs.
3. Harness adapters bridge events to the shared gate. Start with `ai/omp/extensions/agent-gate.ts` or `ai/opencode/plugins/agent-gate.ts`; Claude and Antigravity wire hooks through `ai/claude/settings.json` and `ai/agy/hooks.json`. They all call `ai/src/agent/gate.clj`, which allows or denies each tool call; rules for shell commands are in `ai/src/agent/gate/shell.clj`.
4. Reports enter `ai/src/agent/ask.clj`; `ai/src/agent/verify.clj` and `ai/src/agent/kit.clj` handle acceptance and run the kit checks, which are defined in `ai/src/agent/kit/checks.clj`. A child with an outbox stages its report as a JSON file for delivery.
5. `ai/src/agent/state.clj` defines the stored paths and journal. `ai/src/agent/board.clj` and `ai/src/agent/analytics.clj` are readers for run and reporting views; the Herdr app integration starts at `ai/herdr-app/mods/agent-panels/main.js`. Resumable handoffs are a separate CLI path in `ai/src/agent/context.clj`.

## Boundaries and glossary

- **Manifest:** a module's declaration and step builders. `src/dot/README.md` describes the normalized contract; use `src/dot/module.clj` and a current manifest for the declaration syntax used here.
- **Step:** one conditional install action. Package, link, and service conventions belong in `src/dot/pkg.clj`, `src/dot/link.clj`, and `src/dot/systemd.clj` rather than being reinvented in each manifest.
- **Harness / role / kit:** the harness runs the agent; the role helps pick a harness and model; the kit adds task instructions and report checks. Kit instructions live in `ai/skills/`.
- **Host state vs. run state:** the installer records completed modules; agent tooling records launches, reports, and measurements. Neither record is the source config checked into this repository.

## Danger zones

- Installer session environment and login-shell environment come from different selections of snippets: compare `src/dot/exec.clj`, `src/dot/link.clj`, and `zsh/.zshenv` before moving an export.
- A linked config can change on the next app start without another install. A merged settings file, such as those handled by `ai/module.clj`, is written at install time and can contain local values.
- Server and macOS manifests can change system settings or restart services. Use the plan to inspect selection before trying the install path.

## First tasks

- Trace one module from a host list into its manifest, then follow one step into `src/dot/step.clj`.
- For a planner change, start with `test/dot/dot_test.clj`; for routing changes, start in `ai/test/`. `test/dot/runner.clj` maps source paths to Babashka suites, `bb.edn` defines check commands, and `.github/workflows/ci.yml` wires CI.
