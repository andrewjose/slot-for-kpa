# slot AJ 3.3.0-test25: a faster sync after wake (implementation spec)

Base: `int/round-b` at `1b6c9974`. Spec only; nothing here is built, run or timed.
Kotlin paths are under `android/app/src/main/java/fyi/slot/konkr/` (tests: `android/app/src/test/java/fyi/slot/konkr/`).
Line numbers are those of `1b6c9974`.
Evidence: the KPA's Debug Log and the server log of 2026-12-27, as summarised for this spec. The logs themselves were not read here.
No host name, URL or user is in this file.

## 0. Summary

| | What | Risk | Expected gain on the 87-game library (not measured) |
|---|---|---|---|
| WP1 | Timing lines in the Debug Log | very low | none; it proves or refutes the rest |
| WP2 | The save files are not read for a game whose states need no decision | low | about a third of the silent time: 5 to 8 s of 20 s |
| WP3 | One look at each local states folder per pass instead of about 12 lookups per game | medium | most of what is left: 10 to 14 s of 20 s |
| WP4 | Games whose manual states are unchanged since a look that had nothing to do are not looked at again | medium to high, optional | 1 to 4 s (4 games here) |
| WP5 | Server folders listed four at a time; folders the server does not have are not asked for | medium, optional | 0.5 to 1.5 s |
| WP6 | The wait after Tailscale was asked to connect ends as soon as the name resolves | medium, optional | up to 2.5 s once per wake |
| later | Save pass: saves unchanged by size and time are not read again | high, not in this build | 2 to 4 s per full run, if the next log agrees |

After WP1 to WP3 a full state pass with nothing to send should take 1 to 3 s instead of 16 to 25 s.
Every number in the last column rests on the hypothesis in section 1. WP1 ships in the same build so the next log settles it.

No server change. No change to when a sync starts (`AutoSyncPolicy`, `CloudAuto`). No change to any decision table.

## 1. What the code says about the log

### 1.1 The hypothesis holds up in the code, and is still not proven

A full state pass (`CloudStates.runLocked`, `CloudStates.kt:1763`) does this for every syncable game, one after another, on the game loader thread:

| Step | Where | Provider calls per game (ExternalStorageProvider) |
|---|---|---|
| Eject state: `local.stat` | `lookAt` 2706, `AndroidLocalStates.stat` (`CloudStatesUi.kt:309`) | 1 query |
| Eject state: `localSha` | `CloudStates.kt:3095` | 0 when size and time match `index.hash`; else a full read |
| Eject state: `local.saveSha` | `lookAt` 2711, `AndroidLocalStates.saveSha` (`CloudStatesUi.kt:336`) | per save file of the core: 1 query (`stat`), then `read` = 1 more query (`SafSaveStore.resolve`) + open + **the whole file** |
| Manual states: `local.saveSha` again | `syncManual` 2593 | the same again |
| Manual states: `local.slots` | `hashLocals` (`CloudStateSlotSync.kt:873`), `AndroidLocalManualStates.slots` (`CloudManualStatesUi.kt:225`) | `requireFolder` 1 query, then 10 `statOf`, 1 query each, 9 or 10 of them for a file that is not there |

That is about 14 to 17 provider calls and two full reads of the save per game: **about 1,300 to 1,500 calls for 87 games, none of which sends anything**.
At 13 ms a call that is the 20 s without a request seen in the second pass. The order fits too: the eject loop comes first (silence), then the manual loop, where the four `.slots` GETs sit among games that only cost local lookups (silence after them).
Not proven: no line in the log times a local step, and a provider call may cost 3 ms or 30 ms on this device. WP1 measures it.

Refuted parts of the hypothesis:
- **`SafSaveStore.resolve` does not list whole folders for a missing file here.** On ExternalStorageProvider `SafIds.directId` gives the id, and a missing child is recognised by `RetroArchStorage.isMissingDirectDocument` (`RetroArchStorage.kt:1997`), so `resolve` (`SafSaveStore.kt:122`) returns after one query. The walk through `children()` only runs on other providers, or if this Android words the error differently. WP1's counts show which.
- **The state hashes are not the cost.** `localSha` and the slot hashes are cached by size and time already.

### 1.2 Requests are probably cheap; local reads are probably the rest of the save pass too

`MiniHttp` opens a new connection for every request (`Connection: close`, `MiniHttp.kt:429`). Still, the first state pass took about 16 s of which 15 s were the three silent or near-silent stretches, so its 15 listings, one upload and eight small requests fit in about 1 s. Requests cost well under 100 ms each on this link.
So the save pass's 4 to 5 s for 9 listings is probably local as well: a full run reads every save file through SAF (`CloudSync.readLocal`, `CloudSync.kt:2340`: one lookup, one open, the whole file, per save). The folder listing is already one per core and run (`Run.localEntries`, 2245). Nothing else in the save pass repeats per game. See section 9 for why this is not changed now.

### 1.3 The second full pass

`AutoSyncPolicy.now()` (146) hands out a full run while no full run **ended OK** in this process in the last 6 hours (`lastFullMs`, set in `ended`, 89, only for `Result.OK`).
A run that a launch cuts short ends as `BUSY` (`StateReport.result`, `CloudStates.kt:1208`), so the run after the eject is full again.
The log fits that: the first pass's last silent stretch was 4 s, the second pass's 13 s, as if the first was cut off in the manual loop. Not proven: the log does not say how the first pass ended.

Is it needed? A full pass is owed (no game was looked at for 6 hours, and the cut one did not reach all of them). The policy cannot tell how far the cut one got, so it starts over. That is wasteful only because a full pass is slow. With WP2 and WP3 it costs a second or two, so **the policy is left alone**: no new state, no new way to skip a game.
WP1's `done=` and `left=` show whether the first pass was cut.

## 2. Rules for every package

1. No path may lose, overwrite or roll back a save or state. Nothing here changes what is uploaded, downloaded, installed, asked or recorded; it changes only how a game with **nothing to do** is recognised.
2. **A survey, a remembered hash or a remembered look may only ever end in "nothing to do for this game in this pass".** Every other outcome (push, pull, install, move, replace, ask, record a new base, note a deletion, a skip that is told to the player, any failure) is reached through today's code with today's fresh reads. Section 5.5 lists the places.
3. Uploads stay conditional (`If-Match`, `If-None-Match: *`). The client sends no `DELETE` and no `MOVE`.
4. Never log a host, URL, user or password. The new lines hold numbers, `0/1` flags and fixed words only (section 3).
5. Local reads stay on the game loader (`localIo.call`). Nothing is queued for it once a launch waits (`io()`, `CloudStates.kt:1566`): every new shortcut checks `isPlaying()` first and behaves as `io()` does.
6. Not in this build (approved, on hold): logging why a sync starts or fails, log cleanup, a ROM-questions row on Sync Now, shortening "KEEP THEM ON THIS DEVICE ONLY", a remove-when-gone toggle. WP1 logs durations and counts only.
7. Android classes cannot be run here (no SDK); CI compiles them. Logic goes into pure classes with JVM tests; Android glue stays thin and is reviewed by reading.

## 3. WP1: timing lines

### 3.1 New file `saves/cloud/SyncTiming.kt` (pure)

```kotlin
internal class PassTimer(private val nano: () -> Long = System::nanoTime) {
    enum class Kind { LIST, SURVEY, STAT, SAVE, SLOTS, HASH, ROM, DAV, READ }
    fun <T> time(kind: Kind, block: () -> T): T      // count + 1, ms summed, also when block throws
    fun add(kind: Kind, ms: Long, n: Int = 1)
    fun count(kind: Kind): Int
    fun ms(kind: Kind): Long
    fun mark(): Long                                  // nano(), for phases
    fun since(mark: Long): Long                       // whole ms
}

internal object SyncTiming {
    const val TAG = "SlotSyncTiming"
    fun states(full: Boolean, games: Int, ms: Long, listMs: Long, ejectMs: Long, manualMs: Long,
               quickEject: Int, quickManual: Int, done: Boolean, left: Int, t: PassTimer): String
    fun saves(full: Boolean, games: Int, cores: Int, ms: Long, done: Boolean, left: Int, t: PassTimer): String
    fun run(full: Boolean, ms: Long, libraryMs: Long, beforeMs: Long, savesMs: Long, savesTries: Int,
            waitMs: Long, statesMs: Long): String
}
```

`PassTimer` is thread-safe (`@Synchronized`): WP5's helper threads add to it.
The formatters take numbers and booleans only. There is no `String` parameter, so no name, path or address can reach a line.

Lines (one each per pass; `kind=n/ms` as in `LabelTiming`):

```
STATES_PASS full=1 games=87 ms=1840 list_ms=910 eject_ms=420 manual_ms=380 list=15/880 survey=12/310 stat=3/41 save=2/65 slots=4/190 hash=0/0 rom=4/22 dav=9/610 quick_eject=84 quick_manual=83 done=1 left=0
SAVES_PASS full=1 games=87 cores=9 ms=4300 list=10/700 read=61/3300 dav=2/140 done=1 left=0
SYNC_RUN full=1 ms=9100 library_ms=120 before_ms=90 saves_ms=4300 saves_tries=2 wait_ms=3010 states_ms=1840
```

- `list`: server folder listings. `survey`: local folder listings (WP3). `stat`, `save`, `slots`: fresh `local.stat`, `local.saveSha`, `local.slots` calls. `hash`: state or slot files read to hash them. `rom`: `romIdentity`. `dav`: every other server request of the pass. `read`: `CloudSync.readLocal` calls that opened a file.
- `quick_eject`, `quick_manual`: games settled without a fresh local read (0 before WP3).
- `done=0`: the pass ended early (a launch, a stop, the server gone); `left`: games not looked at. This is what the time covers, not why.
- No trigger, no result name, no failure text.

### 3.2 Wiring

- `CloudStates` gets a constructor parameter `timing: (String) -> Unit = {}`. `runLocked` makes one `PassTimer`, keeps it in a private field for the pass, and `run()` (1741) writes `STATES_PASS` after `runLocked` returns, also when it ended early. Phases: listings (step 1), eject loop (step 2), manual loop (step 3).
  - `listing()` (1850): `time(LIST)`.
  - `lookAt`: `time(STAT)` around `local.stat`, `time(SAVE)` around `local.saveSha`, `time(HASH)` inside `localSha` around `copyTo` + `sha256Of`.
  - A private `TimedDav(base: WebDavApi, t: PassTimer) : WebDavApi by base` counts `stat`, `get`, `getToFile`, `put`, `putFile`, `copy`, `mkdirs` as `DAV`; `withTimeouts` returns a `TimedDav` again. The pass uses it for the eject and manual loops only (listings are counted as `LIST`). It is not used outside a pass.
- `ManualStateSync` gets `var timer: PassTimer? = null`, set by `CloudStates` for the length of a pass: `time(SLOTS)` around `local.slots`, `time(HASH)` around the slot read in `hashLocals`, `time(ROM)` around `local.romIdentity`.
- `CloudSync`: `Run` (2230) gets a `PassTimer`. `lookAtAll` (3282): `time(LIST)` around the root listing and each `listCore`; `readLocal` adds `READ` when it called `location.store.read`. `CloudSync` gets `timing: (String) -> Unit = {}`; `runAll` (3276) writes `SAVES_PASS` in its `finally`. Launch checks, `syncGame` and `pushSnapshot` write nothing.
- `CloudStatesUi.engine()` (632) and `CloudUi.engine()` (472): `timing = { Log.i(SyncTiming.TAG, it) }`.
- `CloudUi.oneRun` (2556): measure `libraryNow()`, the part before the saves (`noteDeviceName`, `getWanted`, `checkStorageOnce`), each `saves()` call, `tunnelUp`, and the states part (from `states.follow` to its callback); write `SYNC_RUN` in `over`. A run that ends before the saves start writes nothing.
- `SyncTiming.TAG` is **not** added to `LogRing.TAGS` (`sync/SyncDetails.kt:45`): the lines are not shown on Sync Now > DETAILS.

### 3.3 Tests
- `saves/cloud/SyncTimingTest`: each formatter's exact text; counts and sums per kind; a block that throws is still counted; two threads adding give the right sums.
- `CloudStatesRunTest`: a full run over three idle games writes exactly one `STATES_PASS` with `games=3 done=1 left=0`; a run cut by `playing = true` writes `done=0` and `left` > 0; the line contains no game title, no `/` and no `:`.
- `CloudSyncTest`: a full run writes one `SAVES_PASS`; `read=` equals the number of save files in the folder.

## 4. WP2: no save read where the save cannot matter

### 4.1 Why it is safe
`StateDecide.decide` (`CloudStates.kt:438`) does not look at the save in two cases: no state on either side (`NOTHING`), and the same content on both sides (`RECORD_BASE`). The tiny-state guard only applies to `PULL` and `PUSH`. So the save is simply not read there. Nothing is remembered and nothing can be stale.
For manual states the save hash is only written into the sidecar of an upload (`CloudStateSlotSync.kt:1077`).

### 4.2 Eject state
`CloudStates.kt`:
1. New pure function in `StateDecide`:
   ```kotlin
   /** The action when it is the same whatever the save is, else null. */
   fun withoutSave(local: StateSide?, remotePresent: Boolean, remote: StateSide?): StateAction? = when {
       local == null && !remotePresent -> StateAction.NOTHING
       local != null && remote != null && local.size <= StateLimits.MAX_STATE_BYTES &&
           remote.size <= StateLimits.MAX_STATE_BYTES && local.sha == remote.sha -> StateAction.RECORD_BASE
       else -> null
   }
   ```
2. `lookAt` (2701): the `io(look)` block returns `stat` and `sha` only. `save` becomes `val save: String? by lazy { io(look) { timer.time(SAVE) { local.saveSha(game) } } }`. Every later use reads the lazy value; no other line changes.
3. `judge()` (2719): `var action = StateDecide.withoutSave(localSide, from != null, there) ?: StateDecide.decide(localSide, from != null, there, base, save, skewed())`.
4. A `LaunchWaits` thrown by the lazy read leaves `lookAt` as it does today (caught in `syncOne`, 2665).
5. Check each use of `save` below `judge()` once: `leftKind`, `replacesAbandoned`, `Look.PULL_FOR`, `stale()`, the S2 re-read before a push (2841). For `NOTHING` and `RECORD_BASE` none of them reads it, except `Look.PULL_FOR` with `RECORD_BASE`, which then reads it exactly as today.

### 4.3 Manual states
1. `ManualStateSync.sync` (446) gets `saveLater: (() -> String?)? = null`. `Run` keeps `private val save: () -> String?` = a memo of `saveLater` when given, else `{ saveSha }`.
2. `push()` (996) asks for it **first**, before the slot file is copied or anything is sent. When the caller's function reports a waiting launch (it sets `report.gameStarted`), `push` returns `null`: nothing uploaded, `complete = false`. A sidecar is never written with `NO_SAVE` because a launch was in the way.
3. `CloudStates.syncManual` (2586) no longer reads the save up front. It passes
   `saveLater = { try { io(Look.RUN) { local.saveSha(game) } } catch (e: LaunchWaits) { report.gameStarted = true; null } catch (e: Exception) { null } }`.
   The early `return false` for `LaunchWaits` goes; `hashLocals` already returns false when a game is running.
4. `pullFor` and `syncManualFor` call the same `syncManual`.

### 4.4 Tests (fail before the change)
- `StateDecideTest`: for every combination of local (none, small, big), remote (none, undescribed, same sha, other sha, big), base (none, local, remote) and save (null, "a", "b"): whenever `withoutSave` is not null it equals `decide`.
- `FakeLocal` gets `var saveShaCalls = 0`. `CloudStatesRunTest`:
  - a full run over ten games with no state anywhere: `saveShaCalls == 0`;
  - a game with the same state on both sides, base recorded: 0;
  - a game that pushes: the save is read, and read again before the upload (two calls, as today);
  - a game with a cloud state only: read once, `PULL` or `SKIP_PAIRING` as before.
- `CloudManualStatesTest`: a game with no slot files and none on the server: 0 reads; an upload: its sidecar carries the save hash; `playing = true` at the moment the save is asked for: no PUT, the run reports a game started, and the next run uploads with the right hash.
- All existing tests pass unchanged.

## 5. WP3: one look at each states folder per pass

### 5.1 Idea
Instead of asking the provider about each file, list each `<states root>/<Core>/` once and answer "is there an eject state" and "are there slot files" from that list. The list is used **only to prove that a game has nothing to do**; rule 2.

### 5.2 New pure code

`saves/FolderSurvey.kt`:
```kotlin
/** What one listing of some folders of one store showed. */
internal class FolderSurvey(private val dirs: Map<String, List<SaveStore.Entry>>) {
    sealed class Seen {
        object Unknown : Seen()
        object Absent : Seen()
        data class File(val size: Long, val mtime: Long) : Seen()
    }
    fun file(dir: String, name: String): Seen

    companion object {
        /** Null: the root was not there before or after, or a folder could not be listed. */
        fun take(store: SaveStore, dirs: Set<String>, rootThere: () -> Boolean): FolderSurvey?
    }
}
```
`file` rules, in this order:
- `dir` was not listed: `Unknown`.
- Exactly one entry has this exact name and no other entry equals it ignoring case: a folder, or `size <= 0`: `Unknown`; else `File(size, mtime)`.
- More than one exact match, or no exact match but one ignoring case: `Unknown`.
- No match at all: `Absent`.

`take`: `if (!rootThere()) return null`; `store.list(dir)` for each dir (any `IOException`: return null); `if (!rootThere()) return null`.
The check before and after is what `SlotMover.recover` does: an SD card that is out answers "no such file" for everything, and that must never read as "no states".

`saves/cloud/StatesSurvey.kt`:
```kotlin
internal sealed class Surveyed {
    object Absent : Surveyed()
    data class File(val stat: LocalStateStat) : Surveyed()
}

/** One look at the state folders, for games with nothing to do. */
internal interface StatesSurvey {
    /** The eject state file of [game]; null: not known from this look. */
    fun eject(game: LibraryGame): Surveyed?
    /** The game's slot folder ([SlotsHere.place]) when this look saw it and none of its ten slot files; else null. */
    fun noSlotsAt(game: LibraryGame): String?
}

internal class ListedStates(
    private val folder: (LibraryGame) -> FolderSurvey?,   // null: private storage, another provider, not listed
    private val place: (LibraryGame) -> String,
    private val replaceOpen: (LibraryGame) -> Boolean,     // a state replacement that was cut off
    private val changeOpen: (LibraryGame) -> Boolean,      // a slot change that was cut off
) : StatesSurvey
```
- `eject`: `replaceOpen(game)`: null. Else `folder(game)?.file(game.core, StateLayout.fileName(game.saveStem))`: `Unknown` or no folder: null; `Absent`: `Surveyed.Absent`; `File`: `Surveyed.File(LocalStateStat(size, mtime))`.
- `noSlotsAt`: `changeOpen(game)`: null. All ten `game.saveStem + suffix` (`ManualSlotPick.SUFFIXES`) must be `Absent`; then `place(game)`. One `File` or `Unknown`: null.

### 5.3 Android glue (thin; compiled by CI only)

- `SafSaveStore`: `val listsWhole: Boolean get() = SafIds.directId(authority, rootId, "") != null`. True only for ExternalStorageProvider on the internal volume or an SD card, the one provider whose child listing is known to be complete. Other providers get no survey and behave as today.
- `AndroidLocalManualStates` (`CloudManualStatesUi.kt`): make `place(game)` internal; add `fun changeOpen(game)`: the mover's folder (`SaveCloud/states/slot-changes/<id>-<place>`) exists; add `fun rootThere(store: SafSaveStore): Boolean` with the query that is in `requireFolder` now (213), and let `requireFolder` call it; add `fun surveyStore(game): SafSaveStore?` = `safStore(game)` with every exception turned into null.
- `AndroidLocalStates` (`CloudStatesUi.kt`): `fun replaceOpen(game) = replacing.isOpen(id(game))`.
- New `saves/cloud/android/AndroidStatesSurvey.kt`:
  ```kotlin
  internal class AndroidStatesSurvey(private val states: AndroidLocalStates, private val manual: AndroidLocalManualStates) {
      /** On the game loader. Null: nothing could be listed. */
      fun take(games: List<LibraryGame>): StatesSurvey?
  }
  ```
  Group the games by `manual.surveyStore(game)` (skip null and `!listsWhole`), by store identity. For each store: `FolderSurvey.take(store, cores of its games, { manual.rootThere(store) })`. No store gave a survey: null. Else a `ListedStates` over the map; a game whose store has none gets `folder = null`.
- `CloudStatesUi.engine()`: pass `survey = { games -> AndroidStatesSurvey(local, localManual).take(games) }`.

### 5.4 Engine

`CloudStates` constructor: `survey: (List<LibraryGame>) -> StatesSurvey? = { null }` (existing tests are untouched by the default).

New private state:
```kotlin
private val localEpoch = AtomicLong()          // counts everything that may change a state file here
private class Look3(val states: StatesSurvey, val takenNanos: Long, val epoch: Long)
```
(name the class as the file's style suggests; `Look3` is a placeholder.)

`localEpoch.incrementAndGet()` as the **first line** of: `noteEject`, `noteLaunch`, `forget`, `pushAfterExit`, `pushSnapshot`, `pullFor`, `takeNewer`, `acceptOffer`, `noteRestored`, `noteUndone`, `resolveQuestion`, `takeCloud`, `answerSlot`, `pullStateCopy`, `retire`, and inside the private `install` (3767). In `ManualStateSync`: a callback `changed: () -> Unit` (constructor, default `{}`) called before every `local.install`, `local.replace` and `local.move`; `CloudStates` passes `{ localEpoch.incrementAndGet() }`. Counting once too often only costs a fresh read.

A pass-scoped accessor in `runLocked`:
```kotlin
var taken: Look3? = null
var takes = 0
fun look(): StatesSurvey? {
    if (isPlaying()) return null
    val have = taken
    val fresh = have != null && have.epoch == localEpoch.get() &&
        nanoClock() - have.takenNanos in 0..StateLimits.SURVEY_FRESH_MS * 1_000_000L
    if (fresh) return have!!.states
    if (takes >= StateLimits.SURVEY_TAKES || work.size < StateLimits.SURVEY_MIN_GAMES) return null
    takes++
    val epoch = localEpoch.get()
    val asked = nanoClock()
    val s = try { localIo.call { timer.time(SURVEY) { survey(games) } } } catch (e: Exception) { null }
    taken = s?.let { Look3(it, asked, epoch) }
    return taken?.states
}
```
`StateLimits`: `SURVEY_FRESH_MS = 30_000L`, `SURVEY_TAKES = 4`, `SURVEY_MIN_GAMES = 8`.
The epoch is read **before** the listing, so a change during the listing makes it stale.
The survey is taken at first use, after the server listings. A pull or a slot change by the pass itself bumps the epoch; the next game takes a new survey, at most three more times, then the pass goes on as today.
`look` is passed down as a function: `syncOne(w.game, report, Look.RUN, w.listed, ::look)` and `syncManual(w.game, w.listed!!.listing, report, look = ::look)`. Every other caller passes none.

**Eject state.** New private function, called first in `lookAt`:
```kotlin
/** The local side, when the survey and the listing prove that there is nothing to do; else null. */
private fun idleLocal(game: LibraryGame, look: Look, listed: Listed?, survey: (() -> StatesSurvey?)?): Pair<LocalStateStat?, String?>? {
    if (look != Look.RUN || listed == null || survey == null) return null
    if (isPlaying()) throw LaunchWaits()
    val core = game.core; val stem = game.saveStem
    if (index.isUnsent(core, stem) || index.pending(core, stem) != null) return null
    val seen = survey()?.eject(game) ?: return null
    val remote = remoteFromListing(game, listed) ?: return null
    return when (seen) {
        // Pair(null, null) = "no state here": not the same as returning null ("not proven, read it").
        Surveyed.Absent -> if (remote === Remote.Absent) Pair(null, null) else null
        is Surveyed.File -> {
            val found = remote as? Remote.Found ?: return null
            val meta = found.meta ?: return null
            val hash = index.hash(core, stem) ?: return null
            val base = index.base(core, stem) ?: return null
            val same = seen.stat.mtime > 0L && hash.size == seen.stat.size && hash.mtime == seen.stat.mtime &&
                hash.sha == meta.sha256 && base.sha == hash.sha && base.etag != null && base.etag == found.entry.etag
            if (same) seen.stat to hash.sha else null
        }
    }
}
```
In `lookAt`: `val (stat, sha) = idleLocal(...) ?: io(look) { ...today's stat and sha lines... }`. Everything below runs unchanged: with an idle answer `remoteFromListing` gives the same remote again, `judge` gives `NOTHING` or `RECORD_BASE`, and `settledByListing` (3224) accepts both (for `RECORD_BASE` its own condition is the one checked above).
Only these two states of a game are ever taken from the survey: **nothing on either side**, and **the same state on both sides, already recorded**. Count each in `quick_eject`.

**Manual states.** In `syncManual`, before `m.sync`:
```kotlin
val emptyHere: SlotsHere? = look?.invoke()?.noSlotsAt(game)?.takeIf { place ->
    !isPlaying() && canPush && outcome.answers.isEmpty() &&
        !index.isManualUnsent(game.core, game.saveStem) &&
        listing.manualOf(game.saveStem).isEmpty() &&
        index.slotBases(game.core, game.saveStem).isEmpty() &&
        index.slotsSeen(game.core, game.saveStem)?.place == place
}?.let { SlotsHere(it, emptyList()) }
```
`m.sync(..., here = emptyHere)`; `Run.sync` hands it to `hashLocals(game, report, needs, locals, here)`, which uses it in place of `localIo.call { local.slots(game) }` when it is not null. The rest of `Run.sync` runs unchanged and takes its existing early exit (`locals.isEmpty() && listing.manualOf(stem).isEmpty()`, 520).
Why each condition:
- no slot bases: `index.noteDeleted` (843) then records nothing. A deletion is never noted from a survey.
- same place: `index.slotsAt` (856) then changes nothing.
- nothing of this game on the server, nothing marked unsent, no answer being carried out: the early exit is what today's code would take.
Count each in `quick_manual`. A game with slot files, bases, or manual states on the server takes today's path, `requireFolder` and `mover.recover` included.

### 5.5 Where fresh reads stay mandatory (all of these are today's code paths, untouched)

| Situation | Guard |
|---|---|
| Before any upload, download, install, replace, move, question or new base | only `NOTHING` and an already recorded `RECORD_BASE` come from a survey; every other action starts from `io(look) { local.stat ... }` and the lazy save read; the S2 save re-read before a push (2841) stays; `SlotMover` re-checks every slot it touches |
| After a game ran | `noteEject` bumps the epoch; a game marked unsent (`index.isUnsent`, `isManualUnsent`) never uses a survey |
| While a game is running or a launch waits | `isPlaying()` is checked first; the pass ends at the next game as today; `pushAfterExit`, `pushSnapshot`, `prefetch`, `pullFor`, `checkLaunch`, `launchCheck` get no survey at all |
| A state replacement or a slot change that was cut off | `replaceOpen` / `changeOpen`: no answer from the survey, so `settle()` and `mover.recover()` run on the fresh path |
| `mover.recover`, `requireFolder` | run for every game that has slot files, bases or anything on the server |
| Time 0 or missing | an eject state with `mtime <= 0` is never "the same" (as in `localSha`); `size <= 0` is `Unknown` |
| Providers other than ExternalStorageProvider (unreliable or partial listings) | `listsWhole` false: no survey |
| SD card out, folder gone | root check before and after the listing; else no survey |
| Names that differ only by case, doubles | `Unknown` |
| An upload of this device not settled (`index.pending`) | no survey (and `remoteFromListing` refuses too) |
| A survey older than 30 s, or anything changed here since it was taken | not used; a new one is taken or the fresh path runs |
| Player-visible skips (`SKIP_PAIRING`, `SKIP_SMALLER`, ...) and everything in Didn't Sync | always decided on fresh reads |

What a stale survey can still do: a state file that appears, changes or goes **outside slot** (a file manager, another app) between the survey and the game's turn is seen by the next pass instead of this one. Today the same file changed one second after the game's turn is also seen by the next pass. Nothing is sent, fetched or overwritten on the stale view.

### 5.6 Tests
Pure:
- `saves/FolderSurveyTest` (over `FileSaveStore` and a fake store): exact match; folder; size 0; two names that differ by case; a dir that was not listed; `rootThere` false before; false after; `list` throws: null.
- `saves/cloud/StatesSurveyTest`: `ListedStates.eject` and `noSlotsAt` for each `Seen`; `replaceOpen` and `changeOpen` give null; nine slots absent and one unknown: null.

Engine (`CloudStatesRunTest`, with a fake survey built from `FakeLocal` and `FakeManual`, and `statCalls`, `saveShaCalls`, `slotsCalls` counters on the fakes):
1. Full run, 20 idle games, survey on: `statCalls == 0`, `slotsCalls == 0`, `saveShaCalls == 0`, one survey taken; the report equals the report of the same run with the survey off (`pushed`, `pulled`, `recorded`, `skipped`, `needs`, `errors`, `seenGames`), and so does `index.tsv`.
2. The same library with one game of each kind (push new, push, pull, ask, pairing skip, tiny, too big, undescribed cloud state): the requests in `StateFakeDav.requests` and the files on both sides are identical with the survey on and off. This is the main safety test: **survey on and off must be indistinguishable except for the counters**.
3. The survey lies "absent" for a game that has a state here and one on the server: the fresh `stat` is made (`statCalls == 1`), the decision is the fresh one, nothing is installed over the local state.
4. The survey lies "absent" for a game with slot bases: `slots()` is called; with `FakeManual.unmounted = true` the run reports the folder and notes no deletion (`index.deletedManual` empty).
5. The survey shows an old size and time for a state that changed: no upload in this run from the stale view; the next run (new survey) uploads it. Then the same with `noteEject` in between: the fresh path runs in the same pass.
6. `noteEject` between the survey and a game's turn: a new survey is taken; after `SURVEY_TAKES` the fresh path is used.
7. `lateNanos` past 30 s: not used.
8. `playing = true` after the survey: no job is queued for the game loader (`jobsBehindALaunch == 0`), the run ends as today.
9. A pull early in the pass (it bumps the epoch): the remaining idle games are still settled from a second survey.
10. Fewer than 8 games of work: no survey is taken.

`RealServerTest`: two full runs against the real `save_server.py` with a survey built over a temp folder; same files on disk and same server log shape as with the survey off; no `DELETE`, no `MOVE`.

## 6. WP4 (optional): games with manual states that are unchanged

Drop this package if the review is not fully convinced. It is the only one that lets a game **with** slot files skip its look.

Today a game with Polaroids costs, in every full pass, about 12 lookups, one `romIdentity` query and one GET of its `.slots` table, even when nothing changed anywhere (4 games here, about 1 s each in the log).

Rule: the same inputs give the same plan. After a look that ended with nothing to do, remember the inputs; when the next pass sees exactly the same inputs, do not look.

`ManualStateSync`, in memory only (never stored), dropped in `forget()` and whenever a look of that game does not end settled:
```kotlin
private class Idle(
    val place: String,
    val files: List<Triple<String, Long, Long>>,   // suffix, size, mtime of every slot file, in suffix order
    val server: Set<String>,                       // "name etag size" of every listing entry with ManualLayout.belongsTo(stem), the table included
    val rom: String?, val skewed: Boolean,
)
```
- Remembered at the end of `sync()` when all hold: `settled`; `canPush` and `canPull`; no answers; the last plan had no uploads, table, moves, pulls, asks, waiting, unplaced or overCap; the look added nothing to `report.skipped`, `report.waiting`, `report.errors` or `needs`; `outcome.held` and `outcome.blocked` are empty; every slot file has `mtime > 0`; no relist was made (the remembered `server` is the listing the plan was made from).
- `StatesSurvey` gets `fun slotFiles(game): List<Triple<String, Long, Long>>?` (null when any of the ten names is `Unknown` or a change is open).
- Skipped when all hold: the pass has a usable survey; `slotFiles(game) == idle.files`; `place` equal; `!index.isManualUnsent`; the listing's entries of this game equal `idle.server`; `local.knownRomIdentity(game) == idle.rom` (one query, no hashing; new default method on `LocalSlotStates` that returns `romIdentity(game)`, overridden on Android by the existing `knownRomIdentity`); `skewed()` equal; `!isPlaying()`; `canPush`.
- A skipped game does what a settled look does for the books and nothing else: `refused[id]` and `index.setTableSeen` as at the end of `sync()`, `manualNeeds[id] = emptyList()`, `slotAsks[id]` unchanged, `index.addKnownManual` for the hashes it added last time (keep them in `Idle`), `index.clearManualUnsent` is not needed (nothing is marked). The implementer lists every side effect of a settled idle look in the PR text; the reviewer checks the list against `Run.sync`, `sync()` and `CloudStates.syncManual` line by line.
- Tests: the differential test of 5.6 (2) with games that have Polaroids in sync, over three runs: run 2 and 3 send no request for them and call neither `slots()` nor `romIdentity`; a slot file touched (new mtime), a new object on the server, a new table ETag, another ROM, a marked game, an answer, a restart: each one alone makes the full look run again. Index and reports equal with the package on and off.

## 7. WP5 (optional): server listings

Do this only if WP1's lines show `list` over about 1.5 s in a pass. Section 1.2 says they probably will not.

- New pure `saves/cloud/DavAhead.kt`: `class DavAhead<K, V>(keys: List<K>, parallel: Int, ahead: Int, fetch: (K) -> V)` with `get(key): V`. It starts fetches in key order on at most `parallel` daemon threads and never has more than `ahead` results waiting; `get` blocks for its key; `close()` stops starting new ones. Each worker runs inside `CancelScope.with(token)` of the calling thread's token when there is one, so CANCEL SYNC and the time cap close its socket as today. `WebDavClient` and `MiniHttp` keep no state per request and `TrackedDav` does not track `propfind`, so this is safe to call from several threads; the test fakes must synchronise their request logs.
- State pass (`runLocked` step 1): all core listings through `DavAhead(parallel = 4, ahead = all)`; `Listed.takenNanos` is set inside the worker, so the 60 s rule (`LISTING_FRESH_MS`) still counts from the real request. After the first `DavFailure.Network` no further listing is started (`close()`), as today.
- Save pass (`lookAtAll`): `DavAhead(parallel = 3, ahead = 3)`: a core's listing is at most three cores old when its games are planned. Uploads stay conditional and downloads are checked against their ETag, as today.
- Cores the server has no folder for: one `PROPFIND` of `slot-saves/_states/` (depth 1) before the core listings; a core that is not in it is "empty" without a request (the 4 answers with 404 per pass). If that listing fails for any reason but a network failure, list every core as today.
- Tests: `DavAheadTest` (order, bound, cancel, a fetch that throws); `CloudStatesRunTest` and `CloudSyncTest`: same reports and files with it on; a network failure stops further listings; a state folder that appears after the root listing: the create-only upload still succeeds or fails with 412, nothing is overwritten.

## 8. WP6 (optional): the wait after Tailscale was asked

`CloudUi.tunnelUp` (2329) sleeps in whole seconds, and when a VPN was already up it always waits 3 s (`if (wasUp) i >= 3`). In the log the first request came about 4 s after the wake.
- Change: steps of 250 ms. With `wasUp`, return as soon as a new pure helper says the server's name resolves, and after 3 s at the latest. Without it, as today (a VPN appears), in 250 ms steps.
- The lookup must not block: reuse the pattern of `MiniHttp.lookup` (a daemon thread and a `FutureTask`, waited on for 250 ms). An address literal resolves at once. The host is never logged; the helper returns a Boolean.
- Tests: pure `TunnelWaitTest` with a fake clock and a fake resolver: resolves on the third try; never resolves: 3 s; cancelled: false at once.
- Do it only if `SYNC_RUN` shows `wait_ms` near 3000 on wakes.

## 9. Not in this build: the save pass

A full save run reads every save file (`CloudSync.readLocal`). Skipping files whose size and time are unchanged would save most of the pass, but:
- battery saves keep their size, so the time alone would have to prove "unchanged", and a missed change here means a save that is not uploaded;
- `planGame` (2423) does book-keeping per key even when nothing moves (`seenThere`, `noteRoot`, `clearFresh`, `guardStates`), so a skip has to replay it exactly;
- the gain is not known: section 1.2 infers it, WP1's `SAVES_PASS read=n/ms` measures it.

If the next log shows `read` over about 2 s, the design to review then: an in-memory (never stored) map `SaveKey -> (store identity, size, mtime, sha, hashedAtWallMs)` filled by `readLocal`; a key is skipped in a full run only when the run's own local listing shows the same size and time, the time is over 0 and at least 5 s older than `hashedAtWallMs`, the remembered hash equals `cloudBaseSha`, the server listing matches the base (`remoteMatchesBase`), and the game is not unsent, stale, fresh, held or asked about; only for `FileSaveStore` and ExternalStorageProvider. A smaller step with no staleness at all: let `SafSaveStore.read` open the direct document id without the lookup before it (one provider call less per save).

## 10. Work packages and order

All of WP1 to WP4 touch `saves/cloud/CloudStates.kt` and `CloudStateSlotSync.kt`: one after another, in this order. Each later package can be dropped without touching the earlier ones.

| WP | Files | Model | Review |
|---|---|---|---|
| 1 Timing | new `saves/cloud/SyncTiming.kt`; `CloudStates.kt`, `CloudStateSlotSync.kt`, `CloudSync.kt`, `android/CloudStatesUi.kt`, `android/CloudUi.kt`; tests `SyncTimingTest`, `CloudStatesRunTest`, `CloudSyncTest` | Sonnet | Fable: no text can reach a line; nothing but timing changed |
| 2 Lazy save | `CloudStates.kt`, `CloudStateSlotSync.kt`; tests `StateDecideTest`, `CloudStatesRunTest`, `CloudManualStatesTest`, `CloudStatesTest` (fake counter) | Sonnet | Fable: every use of `save` in `lookAt`; `push` asks before it sends |
| 3 Survey | new `saves/FolderSurvey.kt`, `saves/cloud/StatesSurvey.kt`, `saves/cloud/android/AndroidStatesSurvey.kt`; `saves/android/SafSaveStore.kt`, `android/CloudManualStatesUi.kt`, `android/CloudStatesUi.kt`, `CloudStates.kt`, `CloudStateSlotSync.kt`; tests of 5.6 | Sonnet | Fable, before the build: 5.5 row by row, the epoch list, the Android glue by reading |
| 4 Unchanged Polaroids | `CloudStateSlotSync.kt`, `CloudStates.kt`, `StatesSurvey.kt`, `android/CloudManualStatesUi.kt`; tests of section 6 | Sonnet, only with the side-effect list | Fable, line by line; drop on doubt |
| 5 Listings | new `saves/cloud/DavAhead.kt`; `CloudStates.kt`, `CloudSync.kt`; test fakes | Sonnet | Fable; only after a log |
| 6 Tunnel wait | `android/CloudUi.kt`, new pure helper | Sonnet | Fable; only after a log |
| 7 Docs | `docs/cloud-states.md` (new section 10, three levels), `docs/cloud-saves.md` (timing lines of the save pass), `docs/debug-log.md` (the three lines and how to read them), `CHANGELOG.md`, `RESUME.md` | Sonnet | |

Recommended for test25: WP1, WP2, WP3, WP7. WP4 if its review passes. WP5 and WP6 wait for the log.

Checks before a build: `gradle --no-daemon -p android :app:testDebugUnitTest :app:testReleaseUnitTest` (CI Checks on `int/round-b`; there is no Android SDK in the work container), `python3 -I docs/menu-unify/tools/toast_inventory.py . --check` (line numbers of files it keys on may move; no notice is added or changed).

## 11. Docs (three levels, WP7)

- **Plain:** after waking the device, slot used to check every game's save and state files one by one before it could say "up to date", which took 20 to 30 seconds. It now looks at each folder once. Nothing about what is sent or fetched changed. The Debug Log says how long each part took.
- **Engineer:** Android's Storage Access Framework makes every file lookup a call into another process. The state sync made about 1,400 of them per pass for 87 games, and read every save file twice, to conclude "nothing to do". Now it asks for one directory listing per folder and uses it only to prove that a game is idle; any game that might need an upload, a download or a question is read file by file exactly as before. Explain: why a listing may be stale and why that cannot cause a wrong transfer (rule 2), the epoch counter, the SD card check, why the save file is not read when the decision does not depend on it.
- **Deep:** the tables of 1.1 and 5.5, `StateDecide.withoutSave`, `idleLocal`, the manual idle conditions and what each protects (`noteDeleted`, `slotsAt`), `SURVEY_FRESH_MS`, `SURVEY_TAKES`, `SURVEY_MIN_GAMES`, the three log lines with every field, what was measured and what was only inferred, and section 9 as the open item.

## 12. Device check (test25)

1. Wake the KPA after a night, leave slot in front until the cloud icon settles, then Save Log. Expect one `SYNC_RUN full=1`, one `SAVES_PASS`, one `STATES_PASS` with `quick_eject` and `quick_manual` near the number of games and `stat`, `save`, `slots` in single or low double digits.
2. Wake, start a game within five seconds, play a minute, eject. Expect `STATES_PASS ... done=0` for the first pass and a full one after the eject that takes a few seconds.
3. Play a game on the Thor, eject; wake the KPA: the state arrives as before (offer at launch or pulled).
4. Make a Polaroid on one device; it appears on the other after its sync, in the same slot.
5. Pull the SD card (if states are on it), wake: no state is reported deleted, nothing is uploaded; put it back: everything is as before.
6. Server log for the two passes: no `DELETE`, no `MOVE`; only listings when nothing changed.

## 13. Risks

- **The hypothesis is wrong** (provider calls are cheap and the time is elsewhere): WP2 and WP3 then gain little. WP1 shows where the time is; nothing is lost but the work.
- **A wrong "nothing to do" from a survey**: a change made outside slot is noticed one pass later. No transfer is ever decided on a survey (rule 2, tests 5.6 (2) to (5)).
- **A listing that lies** (provider bug, card out): limited to ExternalStorageProvider, root checked before and after, case and double names refused, deletions never noted from it.
- **The Android glue cannot be run here**: it is kept to listing, grouping and four small accessors; all rules live in pure classes with tests.
- **Epoch list incomplete**: a missed entry point is covered by the unsent marks, the 30 s limit and `isPlaying()`, but the list in 5.4 must be checked against every public function of `CloudStates` in review.
- **WP4** replays book-keeping by hand; a missed side effect would show as a stale entry in Waiting For You or Didn't Sync, not as a lost state. Optional for that reason.
- **Log size**: three lines per automatic run; the Debug Log is 512 KiB with one rotation.

## 14. Resume

- State: spec written and committed on `int/round-b` (local, not pushed). No code.
- Next: owner's go on the package list; then WP1, WP2, WP3 in order (Sonnet), review after each (Fable), WP7, Checks, test build.
- Open question for the next log, not for the owner: are WP5, WP6 and section 9 worth doing.
