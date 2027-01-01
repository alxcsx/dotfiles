---
name: debunk
description: Verify APIs, flags, claims, and scope against real sources before shipping.
---

# Debunk

Static checks already catch missing `file:line` refs, unused top-level symbols, new dependencies, and compiler errors. This skill covers what they cannot see.

## Check every external API and flag
- Before using a library function, option, schema key, or CLI flag you did not just read, verify it in the installed source, type definitions, or `<tool> --help`.
- Do not guess version-specific behavior from memory; inspect the actual binary or package installed in this environment.
- When a tool or API behaves unexpectedly, read its error output and source instead of guessing workarounds.

## Back every claim with evidence
- Never claim something "works", "is fixed", "is unused", or "is safe" without command output or a concrete `file:line` read during this run.
- Distinguish verified facts from hypotheses; if you could not run a check, say so plainly.
- Re-read your diff before reporting to ensure your summary matches what is actually on disk.

## Trace every change to a real caller
- Every new function, flag, config key, or branch must serve the stated task and have a real caller.
- Delete speculative fallbacks, compatibility shims for nonexistent callers, and dead error branches.
- Prefer modifying the existing path over adding parallel abstractions.
