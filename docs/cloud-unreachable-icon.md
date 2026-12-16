# Cloud status: a separate icon for "server unreachable" (3.0.21)

## Plain
The little cloud in the status bar used to show the same slashed cloud whether your server was switched off or the server was on but said no (wrong password, a broken file). Now they differ.

- **Cloud with a slash through it (the "cloud off" picture):** slot. could not reach the server at all. You are away from home, the server is off, or the tailnet is down.
- **Cloud with a small cross inside:** the server answered, but something is wrong: the login was refused, the server had an internal error, or some files failed.

Both stay until a later sync works, so you can still tell at a glance that your saves are not safely in the cloud, and now also roughly why. A waiting save choice (the exclamation mark) never hides either of them. Both turn black on a light status bar, like the other icons.

One thing to know: when a game starts and the cloud check fails on its own (AUTOMATIC mode), the icon may still show the cross instead of the slashed cloud until the next sync or eject push. That is a small follow-up change in another file (see "Known gaps" below).

## Engineer
`CloudStatusMachine` keeps the last result as an enum. It had NONE, DONE, ERROR; it now has UNREACHABLE too, and `CloudIndicator` gained `UNREACHABLE`. The rule is the same split an HTTP client makes between "no response" and "a non-2xx response":

| Source | Result |
|---|---|
| `SyncOutcome.Unreachable(DavFailure.Network)` (DNS, connect, timeout, reset) or `Tls` | UNREACHABLE |
| `SyncOutcome.Unreachable(Unauthorized / Forbidden / ServerError / Protocol / Refused / any other status)` | ERROR |
| `SyncOutcome.Done` with `report.errors` | ERROR |
| `checkFailed(NotCheckedWhy.UNREACHABLE)` | UNREACHABLE |
| `checkFailed(NotCheckedWhy.BUSY / ERROR / ...)`, argument-less `checkFailed()`, a thrown exception | ERROR |
| `checkFailed(failure)` | same Network/Tls rule as a sync outcome |

Behaviour is otherwise as before: a failure persists until a success, a later failure of the other kind replaces it, an aborted sync or a successful follow-up part does not clear it, pending conflicts never hide it, `indicator(false)` hides it but keeps it, and the priority is SYNCING > UNREACHABLE/ERROR > ATTENTION > DONE. A failed save-state part (`trackedPart`) keeps UNREACHABLE instead of turning it into ERROR: it runs right after a save sync that could not connect, so it failed for the same reason, and the state report carries only strings, not the `DavFailure`.

Trade-off: no background probe, so the icon says "the last attempt could not connect", not "the server is down now". The glyph is Feather's `cloud-off` on the 24 grid (stroke only, so it uses the same shadow and dark-ink layers as the others). The ERROR glyph moved from the slash to a cross inside the cloud so the two cannot be mixed up at 20 px.

Known gaps: `CloudUi.beforeLaunch` (not in this change) calls the argument-less `checkFailed()` for `CloudMissingSave.Result.Unreachable` and for `LaunchCheck.NotChecked`. Two one-line edits finish the feature: `checkFailed(missing.failure)` and `checkFailed(check.why)`. Until then a failed launch check shows the cross. `docs/cloud-states.md` and a comment in `CloudStatesUi.kt` still say "a slash if one failed".

## Deep
- `CloudStatus.kt`: `CloudIndicator.UNREACHABLE` (between ERROR and ATTENTION in the enum; nothing depends on ordinals). `Last { NONE, DONE, ERROR, UNREACHABLE }`. `lastFor(DavFailure)` = Network/Tls -> UNREACHABLE else ERROR; `finish(Unreachable)` uses it. Overloads `checkFailed()`, `checkFailed(NotCheckedWhy)`, `checkFailed(DavFailure)`. `indicator()` order: `!enabled` HIDDEN; `running > 0` or inside the hold window SYNCING; ERROR; UNREACHABLE; NONE (ATTENTION if pending else HIDDEN); pending ATTENTION; DONE. `end()`, `abort()`, `failed()` and the hold window (`MIN_SYNCING_MS`) are unchanged. `trackedPart`'s `bad` branch ends with `if (last == UNREACHABLE) UNREACHABLE else ERROR`, under the machine lock (`end` re-enters it; JVM monitors are reentrant). A throwing part or sync (`tracked`, `trackedPart`, `failed()`) still ends ERROR: an exception is a bug, not a connectivity result. `SyncOutcome.Done` with network-caused file errors stays ERROR (errors are strings; the plan is not to parse them).
- `NotCheckedWhy.UNREACHABLE` is produced by `CloudSync.whyOf` (Network/Tls) and by the launch budget running out, so the mapping in `checkFailed(why)` is consistent with `lastFor`. `CloudMissingSave.Result.Unreachable` carries a raw `DavFailure` (any kind), so `checkFailed(failure)` applies the rule itself; the launch toast for it says "server did not answer" regardless.
- `SlotStatusIndicators.kt`: `StatusGlyph.CLOUD_UNREACHABLE` = `M22.61 16.95A5 5 0 0 0 18 10h-1.26a8 8 0 0 0-7.05-6M5 5a8 8 0 0 0 4 15h9a5 5 0 0 0 1.7-.3` plus `M1 1L23 23` (Feather's cloud-off, same 24 grid, parsed by `PathParser` like the others, drawn in the white+shadow or black layer by `darkInk`). `CLOUD_ERROR` = the cloud plus `M9.4 12.2L14.6 17.4M14.6 12.2L9.4 17.4`, a 5.2 unit cross in the bowl, the same footprint as the check. `updateCloud()` maps the state; its `when` has an `else` (DONE), so it is exhaustive; no other code switches over `CloudIndicator` or the glyphs (checked by grep over `android/` and the Rust crates).
- Tests: `CloudStatusTest` (network/TLS -> UNREACHABLE; 401/403/5xx/protocol/refused -> ERROR; persists; a failing retry keeps it; abort keeps it; pending never hides it; the two replace each other; OFF hides and keeps; the `checkFailed` variants; a failed state part after an unreachable save sync stays UNREACHABLE and after a good or ERROR one stays ERROR; SYNCING shows first while a follow-up part runs). The old tests' `fail()` helper now builds an `Unauthorized` outcome so they keep covering ERROR; `down()` is the network failure. `CloudSyncTest.theRealOutcomesGiveTheRightIcon` runs the real `syncAll` and `launchCheck` against `FakeWebDav` (`networkDown`, then a 401 injected with `fail`) into a machine. All JVM, no Android classes.
- Not verified: Kotlin was reasoned through but not compiled or run locally (CI compiles it); the glyphs have not been looked at on a device. `CloudUiText` names no icon, so no text changed.
