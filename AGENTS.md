# SourceDeck

SourceDeck runs on Fire TV and controls an LG webOS TV over the local network.
Start with [project instructions](.opencode/project-instructions.md). For reviews,
also use the [review checklist](.opencode/review-instructions.md).

## OpenCode

Choose `coder` for implementation. The other [agents](.opencode/agents/) have narrower roles:

- `architect` traces a change through the Android, controller, storage and network layers.
- `code-reviewer` checks a diff for regressions without editing files.
- `testing` works with JVM tests, JaCoCo and Android TV instrumentation.
- `commit` prepares a scoped commit when requested.

Use `/review` for local changes or `/review origin/main...HEAD` for a branch.
Use `/test` for JVM tests, coverage and lint, or `/test DeckTest` for a focused run.

Read the affected code, callers and tests first. When asked to commit, keep each
completed step in a separate commit. Only push, publish, install an APK or
operate a physical TV when explicitly requested.
