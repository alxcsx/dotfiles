# Architecture

The installer sets up a workstation or server using this checkout. The installed
scripts and config control what happens afterward. Start with `README.md` for
commands, `hosts/README.md` for machine profiles, and `arch_server/README.md` for
server setup.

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

1. **Installer.** Read `dot`, then `src/dot/main.clj` and `src/dot/resolve.clj` to see how a command becomes an ordered list of modules.
   Read `src/dot/module.clj`, `src/dot/step.clj`, `src/dot/exec.clj`, and `src/dot/state.clj` to see how the installer builds and runs steps and records results.
2. **Host inputs.** Read `hosts/janga/modules`, `hosts/varzea/modules`, or `hosts/derby/modules` to see which modules each machine requests.
   For an example of a module's settings for one machine, open `local-ai/hosts/janga/preset.ini`.
3. **Dev.** Read `dev/module.clj` to see how it installs package managers and language tools.
   Read `dev/shell/env.zsh` for the environment variables it sets.
4. **Unix base.** Start in `unix_base/module.clj` for shared machine setup, including Linux DNS configuration.
   Open `unix_base/bin/mntssh` for an example of a helper installed by the module and run on demand.
5. **Zsh.** Read `zsh/module.clj` to find the startup files and where the installer puts them.
   Compare `zsh/.zshenv` and `zsh/.zshrc` to see when Zsh loads environment and interactive snippets. Shared aliases live in `zsh/modules/aliases.zsh`. Modules can define their own aliases in a shell snippet such as `ai/shell/rc.zsh`.
6. **Kitty.** Read `kitty/module.clj` to see which files it links.
   Start with `kitty/kitty.conf` for terminal settings and `kitty/theme.conf` for colors.
7. **Emacs.** Read `emacs/module.clj` for editor installation and launchers.
   Start with `emacs/config/init.el` for the editor's startup configuration.
8. **Arch desktop.** Read `arch_desktop/module.clj` to see how the installer sets up the desktop.
   Start with `arch_desktop/hypr/hyprland.fnl` for the Hyprland config. Keybindings are in `arch_desktop/hypr/input.fnl`.
9. **Arch server.** Read `arch_server/module.clj` for the default setup. The installer asks before setting up `arch_server/network/`, `arch_server/healthguard/`, or `arch_server/backup/` if their links aren't already in place.
   The module links the maintenance launcher under `arch_server/maint_console/`. Manage `arch_server/services/` separately using `arch_server/SERVICES.md`.
10. **macOS.** Read `macos/module.clj` for system preferences and desktop tools, then `macos/aerospace/aerospace.toml` for workspace settings.
    The parent module runs the install steps in `macos/emacs-client/module.clj`. Those steps build the app and register its LaunchAgent.
11. **AI.** Start in `ai/module.clj` to see what the installer adds, links, merges into existing settings, or runs interactively.
    Follow `ai/bin/ask` into `ai/src/agent/ask.clj` to see how the command works after installation.
12. **Local AI.** Read `local-ai/module.clj` for installation, then `local-ai/src/ops/local_ai_pull.clj` for model downloads.
    The launcher `local-ai/llamacpp/llama-router.sh` starts `local-ai/llamacpp/llama-proxy.ts`. The proxy runs the inference server and forwards client requests to it.

## Installer flow

```mermaid
flowchart LR
    CLI[CLI and host input] --> Plan[Manifest loading and ordering]
    Plan --> Steps[Run module steps]
    Steps --> State[Record successful modules]
    Plan --> Preview[Print plan and stop]
```

1. `dot` changes to the checkout directory and hands off to `src/dot/main.clj`.
2. `src/dot/main.clj` chooses explicit names or a host list. `src/dot/resolve.clj` loads the manifests, checks installed dependencies, and orders the modules.
3. `src/dot/module.clj` turns the declarations into functions that build steps. A plan prints the module order without calling these functions.
4. For an install, `src/dot/main.clj` opens a session in `src/dot/exec.clj` and runs setup. It sends each module's requirements and install steps to `src/dot/step.clj`.
5. `src/dot/state.clj` records modules that finish successfully outside dry-run mode. The status command reads this record without checking the packages or links.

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

- **Manifest:** a module's declaration and the functions that build its steps. `src/dot/README.md` shows how to write one. `src/dot/module.clj` defines the forms.
- **Step:** one install action that can have a condition. Package, link, and service conventions belong in `src/dot/pkg.clj`, `src/dot/link.clj`, and `src/dot/systemd.clj` rather than being reinvented in each manifest.
- **Harness / role / kit:** the harness runs the agent; the role helps pick a harness and model; the kit adds task instructions and report checks. Kit instructions live in `ai/skills/`.
- **Host state vs. run state:** the installer records completed modules; agent tooling records launches, reports, and measurements. Neither record is the source config checked into this repository.

## Danger zones

- The installer and Zsh load different sets of snippets. Read "Shell snippets" in `src/dot/README.md` before moving an export.
- A linked config can change on the next app start without another install. A merged settings file, such as those handled by `ai/module.clj`, is written at install time and can contain local values.
- Server and macOS manifests can change system settings or restart services. Use the plan to inspect selection before trying the install path.

## First tasks

- Trace one module from a host list into its manifest, then follow one step into `src/dot/step.clj`.
- For a planner change, start with `test/dot/dot_test.clj`; for routing changes, start in `ai/test/`. `test/dot/runner.clj` maps source paths to Babashka suites, `bb.edn` defines check commands, and `.github/workflows/ci.yml` wires CI.
