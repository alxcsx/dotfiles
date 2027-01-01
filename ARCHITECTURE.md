# Architecture

The installer sets up a workstation or server using this checkout. The installed
scripts and config control what happens afterward. Start with `README.md` for
commands, `hosts/README.md` for machine profiles, and `arch/server/README.md` for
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
   For an example of a module's settings for one machine, open `ai/local/hosts/janga/preset.ini`.
3. **Dev.** Read `dev/base/module.clj` to see how it installs package managers and language tools; `dev/backend/`, `dev/gamedev/` and `dev/devops/` add the rest.
   Each module's `shell/env.zsh`, such as `dev/base/shell/env.zsh`, holds the environment variables it sets.
4. **Unix base.** Start in `core/unix/module.clj` for shared machine setup, including Linux DNS configuration.
   Open `core/unix/bin/mntssh` for an example of a helper installed by the module and run on demand.
5. **Zsh.** Read `core/zsh/module.clj` to find the startup files and where the installer puts them.
   Compare `core/zsh/.zshenv` and `core/zsh/.zshrc` to see when Zsh loads environment and interactive snippets. Shared aliases live in `core/zsh/modules/aliases.zsh`. Modules can define their own aliases in a shell snippet such as `ai/agents/shell/rc.zsh`.
6. **Kitty.** Read `extra/kitty/module.clj` to see which files it links.
   Start with `extra/kitty/kitty.conf` for terminal settings and `extra/kitty/theme.conf` for colors.
7. **Emacs.** Read `dev/emacs/module.clj` for editor installation and launchers.
   Start with `dev/emacs/config/init.el` for the editor's startup configuration.
8. **Arch desktop.** Read `arch/desktop/module.clj` to see how the installer sets up the desktop.
   Start with `arch/desktop/hypr/hyprland.fnl` for the Hyprland config. Keybindings are in `arch/desktop/hypr/input.fnl`.
9. **Arch server.** Read `arch/server/module.clj` for the default setup. The installer asks before setting up `arch/server/network/` or `arch/server/healthguard/` if their links aren't already in place. Backups are their own module, `extra/backup/module.clj`.
   The module links the maintenance launcher under `arch/server/maint_console/`. Manage `arch/server/services/` separately using `arch/server/SERVICES.md`.
10. **macOS.** Read `macos/desktop/module.clj` for system preferences and desktop tools, then `macos/desktop/aerospace/aerospace.toml` for workspace settings.
    `macos/desktop` needs the `macos/emacs-client` module (`macos/emacs-client/module.clj`). Those steps build the app and register its LaunchAgent.
11. **AI.** Start in `ai/agents/module.clj` to see what the installer adds, links, merges into existing settings, or runs interactively. `extra/herdr/module.clj` adds the Herdr TUI, app and integrations on top.
    Follow `ai/agents/bin/ask` into `ai/agents/src/ai/agents/ask.clj` to see how the command works after installation.
12. **Local AI.** Read `ai/local/module.clj` for installation, then `ai/local/src/ai/local/local_ai_pull.clj` for model downloads.
    The launcher `ai/local/llamacpp/llama-router.sh` starts `ai/local/llamacpp/llama-proxy.ts`. The proxy runs the inference server and forwards client requests to it.

`lib/` is not a module. `lib/src/lib/` holds code the installer and the modules' tools share, and `lib/launch.clj` starts every Babashka script in a module's `bin/`.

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
5. Before a module installs, `src/dot/migrate.clj` runs the files in its `migrations/` folder that this host has not run.
6. `src/dot/state.clj` records modules that finish successfully outside dry-run mode. The status command reads this record without checking the packages or links.

## AI after installation

```mermaid
flowchart LR
    Ask[Ask and routing] --> HC[Herdr Core child terminal]
    HC --> Hooks[Harness hooks and report]
    Hooks --> Journal[Run files and journal]
    Journal --> Readers[Board and analytics]
    Hooks --> Parent[Parent terminal]
```

1. `ai/agents/src/ai/agents/ask.clj` dispatches a launch to `ai/agents/src/ai/agents/spawn.clj`. Routing combines the task or spec with roles, model availability, quota, and kits; start with `ai/agents/config/roles.json`, `ai/agents/config/task.schema.json`, and `ai/agents/config/kits.json` for inputs.
2. `ai/agents/src/ai/agents/spawn.clj` records the launch and starts the selected harness in a Herdr Core terminal with run context. `ai/agents/src/ai/agents/watch.clj` watches delegated runs.
3. Harness adapters bridge events to the shared gate. Start with `ai/agents/omp/extensions/agent-gate.ts` or `ai/agents/opencode/plugins/agent-gate.ts`; Claude and Antigravity wire hooks through `ai/agents/claude/settings.json` and `ai/agents/agy/hooks.json`. They all call `ai/agents/src/ai/agents/gate.clj`, which allows or denies each tool call; rules for shell commands are in `ai/agents/src/ai/agents/gate/shell.clj`.
4. Reports enter `ai/agents/src/ai/agents/ask.clj`; `ai/agents/src/ai/agents/verify.clj` and `ai/agents/src/ai/agents/kit.clj` handle acceptance and run the kit checks, which are defined in `ai/agents/src/ai/agents/kit/checks.clj`. A child with an outbox stages its report as a JSON file for delivery.
5. `ai/agents/src/ai/agents/state.clj` defines the stored paths and journal. `ai/agents/src/ai/agents/board.clj` and `ai/agents/src/ai/agents/analytics.clj` are readers for run and reporting views; the Herdr app integration starts at `extra/herdr/herdr-app/mods/agent-panels/main.js`. Resumable handoffs are a separate CLI path in `ai/agents/src/ai/agents/context.clj`.

## Boundaries and glossary

- **Manifest:** a module's declaration and the functions that build its steps. `src/dot/README.md` shows how to write one. `src/dot/module.clj` defines the forms.
- **Step:** one install action that can have a condition. Package, link, and service conventions belong in `src/dot/pkg.clj`, `src/dot/link.clj`, and `src/dot/systemd.clj` rather than being reinvented in each manifest.
- **Harness / role / kit:** the harness runs the agent; the role helps pick a harness and model; the kit adds task instructions and report checks. Kit instructions live in `ai/agents/skills/`.
- **Host state vs. run state:** the installer records completed modules; agent tooling records launches, reports, and measurements. Neither record is the source config checked into this repository.

## Danger zones

- The installer and Zsh load different sets of snippets. Read "Shell snippets" in `src/dot/README.md` before moving an export.
- A linked config can change on the next app start without another install. A merged settings file, such as those handled by `ai/agents/module.clj` and `extra/herdr/module.clj`, is written at install time and can contain local values.
- Server and macOS manifests can change system settings or restart services. Use the plan to inspect selection before trying the install path.

## First tasks

- Trace one module from a host list into its manifest, then follow one step into `src/dot/step.clj`.
- For a planner change, start with `test/dot/dot_test.clj`; for routing changes, start in `ai/agents/test/`. `test/dot/runner.clj` maps source paths to Babashka suites, `bb.edn` defines check commands, and `.github/workflows/ci.yml` wires CI.
