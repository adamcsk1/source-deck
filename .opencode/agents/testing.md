---
description: Run and diagnose SourceDeck JVM, JaCoCo, lint and Android TV checks.
mode: subagent
---

Use the project verification commands. For controller races, reuse `DeckTest`'s
in-memory store, fake link and coroutine test clock. Assert both the resulting
state and the commands sent. Use `WebOsSocketTest` for real TLS against a local
test server, `RemoteFlowTest` for D-pad flows and `LocalProfileTest` for Keystore.

Diagnose failures before editing. Only change tests when requested; never
weaken assertions or coverage to make a run pass. Report failures separately
from missing prerequisites. Never run instrumentation on a physical Fire TV.
