---
name: unalike
description: Design a distinctive interface from scratch or remove the generic AI look from an existing one.
---

## NEW — design from a brief

Run `agent-kit design draw` once. Treat its constraints as the starting point, not a menu to reroll.

Sketch three directions that differ in structure: what owns the first screen, where the eye goes next,
and how the user finds the main action. Name each structure before discussing colour or type. Three
palettes on the same layout are one direction. Pick the direction that best serves the brief and build it.

## DE-AI — redesign an existing interface

Run `agent-kit design shot --before <url|file.html>` before editing. List what makes the current page
look generic and point to the section or control where each tell appears. Fix structure first: reorder
content, change its grouping, or give the main action a clearer place. Preserve the brand and behavior.
Change colour or type only after the hierarchy works.

## Both modes

Run `agent-kit design shot <url|file.html>` and inspect the desktop and phone PNGs in greyscale. Ask:
**If I swapped in a competitor’s logo, would the page still make just as much sense?** If yes, give the
interface a structural decision that follows from this particular product, audience, or task.

For tools and dashboards, vary identity without making people relearn familiar controls. Keep labels,
focus order, navigation conventions, and high-frequency actions predictable.

Run `agent-kit check` on the finished page. If it looks too similar to the logged comparison, revise the
layout and take another shot rather than changing only the palette.
