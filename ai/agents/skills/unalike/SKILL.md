---
name: unalike
description: Design a distinctive interface from scratch or remove the generic AI look from an existing one.
---

## NEW — design from a brief

Read `agent-kit design refs --catalog` once (one line per card), choose by meaning, and open your picks with
`agent-kit design ref show <id>`. Any card can serve any use. For one part ("menu"), `design refs "<words>"` searches.

**Mix, never copy one.** References are parts, not templates: take one or two parts from each of 3-5 cards of
different types and looks (layout, how data is drawn, motion, tone). Record each with `agent-kit design use
<id> [--axes ...] <part and why it fits>` (never text, images, or branding). Then make them one system: one
type scale, one colour code, one line and corner style.

Then run `agent-kit design draw` once; axes already taken by your `use` entries are skipped, and the
rest are drawn for you. Treat its output as the starting point, not a menu to reroll.

Sketch three directions that differ in structure: what owns the first screen, where the eye goes next,
and how the user finds the main action. Name each structure before discussing colour or type. Three
palettes on the same layout are one direction. Give each direction a different mix. If the
user is there to choose, show all three with their parts; otherwise build the best and report the other two.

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
- **Data:** prefer a visual cue to plain text (partial fill, a bar in the row, a sparkline, state colour). Keep
  one colour per thing across diagram, table and chart, so different views explain each other.
- **Motion:** a very minimal page needs motion to fill it; give it a meaning tied to the subject, keep the
  navigation still, and respect `prefers-reduced-motion`. A slow site is a motion reference, not a build model.
- **Slides:** one idea per slide, type size legible at a distance, and visual rhythm between slides.

## Both modes

Run `agent-kit design shot <url|file.html>` and inspect the desktop and phone PNGs in greyscale.
For a state behind a click (popup, open row, filled form), add `--setup <script.js>` instead of
writing your own screenshot script; it runs in the loaded page and may `await`. Ask:
**If I swapped in a competitor’s logo, would the page still make just as much sense?** If yes, give the
interface a structural decision that follows from this particular product, audience, or task.

Run `agent-kit check` on the finished page. If it looks too similar to a logged design or a used
reference, revise the layout and take another shot rather than changing only the palette.
