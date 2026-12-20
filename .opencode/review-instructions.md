# SourceDeck review checklist

Read the diff and the surrounding callers and tests. Follow each affected flow
through success, failure and retry. Use the relevant checks below.

- **Remote:** Does the new window require its own OK down/up pair? Check held keys, focus after recomposition, Back on Return and the single Screen On action. Keep wake repair separate from the wake dialog.
- **Ordering:** Use socket receipt time, not processing time. Test reports before selection, a rejection followed by departure within two seconds, delayed discovery, overlays and a manual input change after OK. Older mappings can block replay but cannot prove a return.
- **Recovery:** Registration can restore control before the input list arrives. Reconnects and legacy fallback share the original deadline. A real `PROMPT` clears queued commands. Changing the port on the same TV invalidates Return but preserves wake; a replacement identity inherits neither.
- **Panel:** Use matching legacy wake after legacy screen-off. Keep `standbyMode: active` and restrict the `POWER_ERROR_0005` success exception to legacy panel replies. Two failed wakes or exhausted reconnects must offer repair.
- **Trust and storage:** Check that a changed certificate cannot receive a key. Save rotated credentials for the pinned TV promptly; require discovery before replacing a profile. Check stale writes and queued Forget against other sessions that may need to wake the panel.
- **Evidence:** Check regression tests, manifest permissions, signing boundaries and the actual coverage inputs. Distinguish emulator results from physical device checks.

Report reproducible findings in severity order with file and line, trigger,
user impact and a concrete fix. If none are found, say so and identify any
material verification gap. Do not post comments or edit the change.
