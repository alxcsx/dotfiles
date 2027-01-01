---
name: architect
description: Map a repository, draft ARCHITECTURE.md for newcomers and rank readability problems.
---

# Architect

1. Run `agent-kit map` (it writes only `.agents/map/`, always allowed). Its lists are clues: open the code before you believe one. Read what they point at, not everything.
2. Floorplan: 3-9 boxes by responsibility, not by folder. One small Mermaid diagram per area, then 1-3 main flows of 3-7 steps. An area you cannot draw simply is a finding, with a before and after sketch.
3. `ARCHITECTURE.md`, short: purpose, modules numbered in reading order (two plain sentences each), flows, boundaries, glossary, danger zones, first tasks. Name files in backticks, no links. A module that needs more than two sentences is a finding.
4. Same-purpose functions: group `.agents/map/functions.txt` by purpose, open only the likely groups.
5. Deletion test: if removing a module just moves its code into one caller, propose merging it; if it would spread to many, keep it.

Write `.agents/map/findings.md`: at most 10, best gain for the effort first.

```
## 1. merge: Two readers for one journal
- where: src/a.clj:10, src/b.clj:42
- callers: src/c.clj:7, src/d.clj:9
- symptom: what a reader trips over
- cause: why it is so
- consequence: what it costs
- fix: the smallest change
- gain: high
- effort: low
```

Kinds: simplify, split, merge, extract (needs 2 callers), standalone (its own app), boundary, explain. End with `Not assessed:` and what you did not check. No health scores. Nothing wrong: `No findings.`
