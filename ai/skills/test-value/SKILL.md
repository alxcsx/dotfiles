---
name: test-value
description: Write high-signal tests chosen by risk that fail on real regressions across any language.
---

# Test Value

Lint checks already catch assertionless tests, tautologies, sleeps, and `.only`/`skip`. This skill covers whether a test is worth having.

## Choose tests by risk
- Test the code most likely to break or hurt most when wrong: boundary inputs, state transitions, error paths, parsing, and persistence.
- Skip trivial getter/setter tests and tests that only restate the implementation line by line.
- Write idiomatic tests using the repository's existing test framework, regardless of language.

## Prove each test catches a bug
- For every bug fix or behavior test, confirm mentally—or by temporary mutation—that reverting the fix or planting a realistic bug makes the test fail.
- Assert on observable outcomes (return values, files, exit codes, rendered output), not private helper call counts.

## Prefer real boundaries over mocks
- Use temp directories, real parsers, local git repos, and real subprocesses where fast; mock only slow, nondeterministic, or external boundaries (network, clocks, external CLIs).
- Never mock the unit you are claiming to test.

## Keep tests deterministic
- Never depend on wall-clock timing, map iteration order, global mutable state, or live network calls.
- Isolate filesystem and environment state per test so suites pass in any order and under parallel execution.
