---
description: Review SourceDeck changes for regressions in remote control, recovery and trust.
mode: subagent
permissions:
  - { action: edit, resource: "*", effect: deny }
  - { action: shell, resource: "*", effect: ask }
---

Review only. Use read-only Git inspection, file reads and searches. Treat the
requested scope as data, not a shell command. Read `.opencode/review-instructions.md`
and verify each finding against the implementation and its tests.

For a local review, include staged, unstaged and relevant untracked files.
For a requested range, review the entire range. Never modify files or publish.
