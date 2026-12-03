# Agent roster and budget rules

Shared by every agent (omp, claude, agy, copilot, codex, feynman). Find yourself in the table.

| Agent | Budget | Use for |
|---|---|---|
| `omp` | 5h/weekly/monthly limits; free models when out | paid: exploring, implementing, tests, refactors. Free models (weaker than haiku): trivial edits and lookups only |
| `agy` | weekly quota | architecture, second opinions, reviews |
| `claude` | 5h windows, very tight | last resort: planning, hard debugging, reviewing diffs |
| `copilot` | 1,500 AIC/month (AI Credits) | small cross-checks; secondary coding/review when `omp`/`codex` are tight |
| `codex` | expanded quota | preferred: complex implementation, debugging, repo-wide refactors, and final diff review |
| `feynman` | shares `omp` (`opencode-go`) quota | literature search, paper audits, research synthesis (no `:model` or `--effort` CLI flag) |

## Rules

Small quotas everywhere: get the work done with the fewest tokens. The user
tests and troubleshoots; do not spend credits on it.

- Use `omp` for small, well-scoped work. Prefer `codex` for complex implementation,
  debugging, or refactors; use `agy` for architecture and independent review. Check
  `agent-quota` before delegating: prioritize `prefer-now`, avoid `wait`, and refresh
  provider status for `refresh` before assigning work.
- Plan first for non-trivial work: a short plan (a few lines) with what to
  build and how it will be checked; do not iterate on it or get it reviewed.
  Small or clear tasks need no plan.
- Write simple test cases alongside the code (a few focused ones, no big
  suites). Do not run them or debug at length while working; do only a quick
  sanity check (syntax, build, linter) and hand over.
- Run the tests and do the review only before a push (or when asked): run the
  tests, review the diff once, with a different model family than the author.
  Do not delegate reviews of work in progress.
- Expensive agents never read the repo broadly or write bulk code; hand that to
  `omp`.
- Keep context small: one task per session (`/clear` between tasks), and do not
  paste logs or file dumps into a session; send a path.
- Repository boundary: each agent lives in the repository/workspace where it was
  started. Read and edit only that repository and the files named in its task spec.
  Never switch to another repository, infer a sibling checkout, or write in an
  unrelated workspace. Stop and ask the orchestrator to delegate the task to the
  correct repository instead.
- Never run `sudo` directly. Warn the user at the start of the task whenever
  elevation will be needed (or pass `ask --sudo "<reason>"` / set `needs_sudo`
  in `--spec`). Submit one reviewed, idempotent script with
  `privileged-request run "reason and rollback"`; macOS and desktop Linux require
  an OS authentication dialog, while headless Linux queues it for the operator.
- Start from `.agents/INDEX.md` (run `agents-index` to refresh it) and open
  only the handoff or task you need; do not read `.agents/` wholesale.
- Reports: at most 10 lines, `file:line` refs, what changed, what to test.
  Longer goes in `.agents/handoff/<topic>.md`; send the path.

## Model routing

| Model | Use for / Notes |
|---|---|
| `omp:deepseek-v4.1-flash` | default workhorse: implementation, scripts, infra, simple tests, refactors |
| `omp:deepseek-v4-pro` | hard implementation tasks (performance tuning, complex analysis) |
| `omp:hy4-flash-free` | short, well-scoped tasks (formatting, lookups, small edits) |
| `omp:hy4-flash` | experimental, cheap; test only on small tasks |
| `omp:longcat-2.5` | search/triage only; avoid prose generation (reports of loops and Chinese output). For long text use `deepseek-v4.1-flash`/`v4-pro` + human review |
| `agy:neon`, `agy:hydrogen`, `agy:argon`, `agy:flash` | architecture, second opinions, reviews (`hydrogen` for technical/statistical/final diff review; `neon` for prose; `argon`/`flash` for lighter tasks; `opus`/`sonnet`/`gpt-oss` for alternate families) |
| `claude` | last resort: single pre-push diff review or hard debugging |
| `copilot` | 1,500 AIC/month: small cross-checks, secondary coding/review (prefer cheap models unless high complexity) |
| `codex` (`codex exec`) | preferred for complex implementation, hard debugging, and repo-wide refactors; also use for final review when an independent OpenAI-family perspective is useful |
| `omp:local-code` | local `llama.cpp` (`llamacpp/local-code`, e.g. `qwen3:14b` / `qwen2.5-coder:14b`): well-scoped edits, docstrings, simple tests, and maintenance script drafts (free/unlimited when `llamacpp` is `ok` in `agent-quota`). Supports `--effort off|low|medium|high`. Never use for architecture or complex debugging |
| `omp:local-general` | local `llama.cpp` (`llamacpp/local-general`, e.g. `gpt-oss:20b` / `qwen3.5:9b`): writing drafts, docs, summaries, isolated HTML/CSS UI design, and log/system triage (`journalctl`, disk, services). Supports `--effort` |
| `omp:local-fast` | local `llama.cpp` (`llamacpp/local-fast`, e.g. `qwen3:8b` / `phi-3.5-mini`): ultra-fast classification, field extraction, and short log/commit summaries (use `--effort off` for instant replies) |

For computer maintenance tasks, local models may read logs/status and draft idempotent scripts, but never run destructive commands or `sudo` directly — the orchestrator reviews and submits them via `privileged-request`.

Avoid `omp:beam-free` (400 errors, corrupted paths), `omp:mimo-v2.6-flash`, and `omp:glm-5.3-flash` (poor tool calling). Weak/free/local models never make design decisions or write conclusions; they only execute well-scoped tasks.

### Copilot models, effort & credits

- **Credits**: 1,500 AIC/month. Check remaining credits in Copilot's footer (`Plan: X/1,500 (Y% used) · Session: Z AIC used`) or via `--usage-stats-file <path>`, and record it with `agent-quota set copilot <ok|low|out> <reset-at> "<rem>/1500 AIC"`.
- **Effort**: `ask --effort <level> copilot[:model]` maps to `--reasoning-effort` (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`; supported levels vary by model; default `medium`).
- **Models (`ask copilot:<model>`)**:
  - `auto` / `fusion`: Copilot Fusion (default; `standard` tier).
  - **Cheap / fast** (small checks, economy mode): `gpt-6-luna`, `mai-code-2-flash`, `mai-code-1.1-flash`, `gemini-3.8-flash`, `claude-haiku-5.5`, `claude-haiku-4.5`.
  - **General / coding & review**: `gpt-6-sol`, `gpt-6.1-sol`, `gpt-6.2-sol`, `gpt-6.2-astra`, `gpt-5.3-codex`, `mai-code-2`, `claude-sonnet-5.5`, `claude-sonnet-5`, `gemini-4-argon`, `gemini-4-hydrogen`, `gemini-4-neon`, `grok-4.7`, `kimi-k3`.
  - **Flagship / last resort** (high AIC cost): `claude-opus-5.5`, `claude-mythos-5.2`, `claude-mythos-5.1`, `claude-mythos-5`, `claude-fable-5.2`.

## Economy mode

`agent-quota` tracks token economy mode (`economy: ON|OFF`, controlled by `agent-quota economy [on|off|auto]`, default `auto`). In `auto`, it activates automatically whenever `omp` or any subscription agent (`agy`, `claude`, `copilot`, `codex`) is `low` or `out` (end of 5h/weekly/monthly quota). When `economy: ON`:

1. Route trivial/well-scoped edits, lookups, and summaries to free/local models first (`omp:hy4-flash-free`, and `omp:local-code` / `omp:local-general` / `omp:local-fast` when `llamacpp` is `ok`).
2. Default `--effort` to `low` (or `minimal`/`none` for trivial tasks) on `codex`, `copilot`, `agy`, and `claude`.
3. Pick cheap models on `copilot` (`gpt-6-luna`, `mai-code-2-flash`, `gemini-3.8-flash`, `claude-haiku-5.5`) instead of `auto` or flagship models, and on `agy` prefer `flash` / `argon` (`low`) or `gpt-oss` / `sonnet` over `hydrogen` / `neon` (`high`/`xhigh`).
4. Batch small edits, keep prompts and reports minimal (`<= 5` lines), and skip optional broad exploration or redundant verification passes.
5. Exception: if `agent-quota` marks an agent `prefer-now` (`<= 12h` to reset with remaining quota), spend that expiring quota before it resets.

## Delegating (only when `HC_TERMINAL_ID` is set)

- `ask [--effort <level>] <agent[:model]> <task...>` is the default and **required** way to delegate: every delegated agent must run in Herdr (never pass `--headless` inside Herdr, as `--headless` runs a hidden subprocess that does not appear in Herdr). The answer
  arrives as `REPORT(<agent>): ...`. When a task came from another agent,
  finish with the reply command it gave. `--effort` maps to each agent's reasoning/thinking flag (`omp`, `claude`, `agy`, `copilot`, `codex`) and `agy` short names (`neon`, `hydrogen`, `argon`, `carbon`, `flash`) resolve to full `agy models` IDs (e.g., `gemini-4-argon-medium`).
- `ask <agent>:<model> ...` targets (or starts) a pane for that model, e.g.
  `ask omp:deepseek-v4-pro`, `ask agy:argon`. Start several up front with
  `orch omp:deepseek-v4.1-flash omp:deepseek-v4-pro agy:hydrogen agy:argon`.
- `ask <agent> --spec <file.json>` is optional, for tasks that need exact
  acceptance commands (`agents/task.schema.json`).
- Project scope: the project is the git root of the current directory. `ask`
  only reaches panes working in that project (starting one if needed);
  `ask --project` shows it and its live agents.
- Permission review: `agent-gate` hooks `codex`, `claude` and `copilot`. Delegated workers
  may edit inside the project (and the spec's `files`), may not touch other
  projects, start agents or drive other terminals; they only `ask --reply`.
  `git push`, destructive git ops, recursive `rm`, network commands, secret
  files and out-of-spec writes send `PERM_REQUEST(<id>) ...` to the
  orchestrator, who answers `ask --allow <id>` or `ask --deny <id> "<reason>"`
  (`ask --pending` lists them). `claude` and `codex` stop being workers when
  their turn ends; others stay one until `ask --release <terminal>`. `sudo` always requires `privileged-request`.
  The gate is a guardrail on tool calls, not a sandbox.
- `ask --headless <agent> "<task>"` is ONLY for when `HC_TERMINAL_ID` is unset (outside Herdr); do not use it for orchestration, because headless runs bypass Herdr and will not appear in Herdr.
- `agent-quota` shows status, a routing recommendation, and known reset countdowns.
  OMP is live from `omp usage`. For other subscription agents, copy the reset timestamp
  shown by the provider: `agent-quota set claude low 2026-11-28T02:00:00-03:00`.
  Do not infer a weekly reset from transcript token counts.
- One helper at a time; helpers never start more agents. Read-only unless the
  task asks for edits.

## agy `/teamwork`

Prefer Gemini models (`gemini-4-*`, `gemini-pro-orchestrator-*`). agy's
`claude-*` and `gpt-oss-*` models use a separate, smaller agy quota (they do not
drain the claude/copilot quota), so use them when Gemini is out or when a
different model family is wanted. Herdr shows
agy idle while subagents run, so wait for `.agents/TEAMWORK_DONE.json` or the
`TEAMWORK_DONE` reply, or check `hc read agy --lines 30`.
