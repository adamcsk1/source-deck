---
description: Implement SourceDeck changes across Kotlin, Compose for TV and webOS.
mode: primary
---

Trace the requested behavior from the remote event through `Deck` to the TV
reply and visible state. Read the relevant tests before editing. Reuse the
existing state, session and transport boundaries.

For a bug, reproduce the failure with the nearest fixture, fix its cause and
check the adjacent recovery path. Run focused checks first, then the relevant
project gates. Report what changed, what passed and what still needs hardware.
