---
name: unalike
description: Design a distinctive interface from scratch or remove the generic AI look from an existing one.
---

## NEW — design from a brief

Search real references first with `agent-kit design refs "<brief>"` (filter by `--type` when known) and
open the contact sheet. Pick 2-3 references and run `agent-kit design use <id> [--axes ...] <notes>` to
record what you learn from each (structure, hierarchy, density — never text, images, or branding).

Then run `agent-kit design draw` once; axes already taken by your `use` entries are skipped, and the
rest are drawn for you. Treat its output as the starting point, not a menu to reroll.

Sketch three directions that differ in structure: what owns the first screen, where the eye goes next,
and how the user finds the main action. Name each structure before discussing colour or type. Three
palettes on the same layout are one direction. Pick the direction that best serves the brief and build it.

## DE-AI — redesign an existing interface

Run `agent-kit design shot --before <url|file.html>` before editing. List what makes the current page
look generic and point to the section or control where each tell appears. Fix structure first: reorder
content, change its grouping, or give the main action a clearer place. Preserve the brand and behavior.
Change colour or type only after the hierarchy works.

## Choosing references (provenance)

Never use AI-built pages as references. Pick work with a known human designer, studio, or product team,
or that predates 2023; skip AI site-builder output, template/UI-kit demos, and galleries of generated
pages. When the origin is unclear, leave it out. Always record `--by "<designer, studio or team, year>"`.
For image or PDF captures, pass `--source <url>` when it came from the web and set `density` in
`ref describe`; remove bad or duplicate cards with `agent-kit design ref rm <id>`.

- **Dashboards and tools:** what owns the first screen, how status and exceptions stand out, and table
  and control density. Vary identity without making people relearn familiar controls; keep labels, focus
  order, navigation conventions, and high-frequency actions predictable.
- **Usage flow:** social networks are good models for how a tool is used, not only how it looks: open on
  the content, act in one step with instant feedback and undo, open details without losing the place in
  the list, keep "create" always at hand, show what is new since the last visit. Leave out what only
  serves engagement: endless feeds, streaks, nagging notifications.
- **Slides:** one idea per slide, type size legible at a distance, and visual rhythm between slides.

## Both modes

Run `agent-kit design shot <url|file.html>` and inspect the desktop and phone PNGs in greyscale. Ask:
**If I swapped in a competitor’s logo, would the page still make just as much sense?** If yes, give the
interface a structural decision that follows from this particular product, audience, or task.

Run `agent-kit check` on the finished page. If it looks too similar to a logged design or a used
reference, revise the layout and take another shot rather than changing only the palette.
