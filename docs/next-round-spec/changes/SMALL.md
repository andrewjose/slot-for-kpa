# Small fixes (SPEC section 5)

## Plain language

- **Clean Up Save Names** now also looks in the other Game Boy system folders (GB, GBC, GBA; also NES and FDS)
  before giving a game its plain save name back. If a save with that name is there, you are asked to choose.
- **CANCEL SYNC** now also stops syncs that were waiting their turn, not just the one running.
- **CANCEL SYNC** works while the server's name is still being looked up.
- **Starting a game** with an unreachable server waits for one LAUNCH CHECK BUDGET, not two.

## For engineers

- **5a.** With saves "with the ROMs", each system has its own folder (`gba/`, `gbc/`, `gb/`) with the same
  per-core folders inside. The free-name check only read the game's own one. The other folders (found through
  the family's library games, the forgotten ROMs and the per-system ROM folders) are now check-only: they can
  block, and nothing is written there. The same code also covers per-console save folders.
- **5b.** A cancel token only existed once a run had started on its executor. Tasks now record a cancel
  generation when queued, and a run in an older generation starts cancelled. The task still runs, so it
  releases its queue marks.
- **5c.** The DNS wait was one blocking `get`. It now polls every 100 ms for cancellation and keeps at most one
  pending lookup per host; finished answers are not cached.
- **5d.** The checks did run back to back: the cloud-first offer then the launch path (dead server), and the
  missing-save stat then the launch check (slow server). They now share one budget of server time.
  Time in dialogs, and a download chosen in one, is not counted.

## Deep

- 5a: `SaveNameCleanup` takes `siblings(game, fix)`; `Place.checkOnly` yields no hashed names (so no copies,
  no overwrite) and is left out of the four resume-state/clock pairing refusals in `choose`.
  `familyProbes` / `otherRoots` are pure; the Android wiring is `AndroidSaves.siblingPlaces`. Roots are
  compared by authority + document id, because an All Systems subfolder and a system tree can name one folder.
  A forgotten ROM in a ZIP has ext `zip`, so it resolves to the base setting; the system folder probe covers
  the usual case.
- 5b: `RunControl.queued(task)` sets a thread-local generation; `run` compares it after adding the token to
  `active`, which closes the race with `cancelAll`. Used by both `net` executors. `cancelAll` still returns the
  number of running runs only.
- 5c: `MiniHttp.lookups`, per transport instance. A hung system lookup is shared by later requests to that host
  until the OS gives up on it.
- 5d: `LaunchMeter`, `LaunchBudget.timeoutsLeft` (floor 1 ms, so never "no limit"),
  `launchCheck(..., budgetLeftMs)`. A spent budget takes the existing unreachable / not-checked path (stale mark,
  toast, launch goes on). The state check gets the same total through `launchSpentMs()`. It used to subtract
  wall time, so it can now still ask the server after a dialog, within what is left.
  Trade-off: on a slow but live server, a slow first check leaves less for the second, which then reports
  "not checked". The download of an offer accepted from a background check keeps a full budget.

## Not verified

The Android wiring (`AndroidSaves`, `CloudUi`, `CloudStatesUi`, `MainActivity`) is not compiled here: CI only.
On device: stopwatch a dead-server launch; CANCEL SYNC with the server unplugged; Clean Up with a plain-name save
in a sibling system folder.
