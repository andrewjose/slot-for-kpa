# Late labels and per-game rescrape (3.0.21)

## 1. Plain language

Cart and disc labels are fetched from the internet after the shelf is already on screen. A label that arrived while you were browsing used to show up only after you stopped for a few seconds, and sometimes (when the cart was being drawn at that very moment) not until the app was restarted. Now new labels are handed to the carousel as soon as they are saved, a few at a time, and a cart drawn from the old state is redrawn in the background.

Also new: one game's label can be fetched again without touching the rest of the library (a button on the select screen). A label you picked yourself is never replaced by this. If the new search finds nothing, your old label comes back.

If the internet was down for a long time, games that had used up their tries now get a fresh set of tries when a later label pass starts (at most three times per app run, five minutes apart).

## 2. Engineer level

**Path of a label.** `MainActivity.startAutoCartLabels()` runs one pass on a single worker (`autoLabelsWorker`): `AutoCartLabels.fill` (GB/GBC/GBA, own art set then slot.'s older set), `HomeCartLabels.fill` (NES/SNES/MD/NGP/WS: own set, ScreenScraper, guesses) and `DiscLabels.fill` (everything else: LaunchBox / libretro thumbnails). Each writes `filesDir/Labels/<fnv1a(uri)>.png` (`CartLabelPaths.file`, same key as Rust `core_selection::key`) with an `AtomicFile`, plus `.title` (borrowed label: draw the file name), `.kind` (cart/disc/box) and `.picked` (his own pick). The Rust shelf sets `cart.label = Labels/<key>.png` for every cart at build time whether the file exists or not; the face is drawn by `CartRender` workers (`cart_render.rs`), uploaded on the GL thread, and cached on disk under a key that includes the label's size and mtime.

**Where the stale window was.**
1. `onSaved(uri)` only queued the uri in `autoLabelUpdates`. `publishAutoLabelsWhenIdle()` (100 ms pulse) published ONE uri per pulse and only while `nativeCarouselQuiet()`, which needs 3.2 s without navigation, no overlay and an idle render queue (`CAROUSEL_QUIET`, runtime.rs). While browsing, the queue just grew; a burst of 24 labels needed 24 quiet pulses.
2. `nativeReloadCartLabel` -> `Engine::reload_cart_label` redraws a face only if `shelf.face(index)` already holds a texture. A cart whose face job was queued or in flight when the label landed had no texture yet, so the reload did nothing, and the in-flight job (which had read the folder before the file existed) delivered a label-less face that then stayed until the 96-face LRU evicted it. The reload also decodes the PNG on the GL thread, which is why it was gated on "quiet".
3. A cart that ran out of transient attempts (4 per process, 12/40/120 s) was never tried again that run, even after the network came back.

**Fix.** Kotlin (this branch): `LabelPublishQueue` (dedupes, `PER_PULSE = 8`) replaces the one-per-pulse queue, and `AutoLabelRetryPolicy.rearmExhausted` re-arms exhausted (never confirmed-missing) carts at most `MAX_REARMS = 3` times, `MIN_REARM_GAP_MS = 5 min` apart; `AutoCartLabels.rearmExhausted()` is called at the start of a pass, which only runs on a validated network. Native (queue task "prompt", `runtime.rs`/`cart_render.rs`): `nativeLabelChanged(uri)` -> `Engine::refresh_cart_label` marks the cart's face stale instead of drawing it: queued/in-flight results for it are dropped and the face is re-rendered on the workers, then uploaded into the same texture (the old face stays visible until then). The MainActivity pulse calls it for up to 8 carts per pulse whenever no game is running (no quiet gate: no decode on the GL thread any more). `nativeReloadCartLabel` stays for his own picks and Redo All Labels (immediate feedback).

**Per-game rescrape.** `AutoCartLabels.rescrapeOne(context, uri, platform, force): Boolean` queues a `LabelRescrape.Request` (once per uri) and returns true; false = refused (a `.picked` marker without `force`, or a platform no pass knows: `LabelRescrape.refusal` says which). `AutoCartLabels.runRescrapes` (label worker, called at the start of `startAutoCartLabels`) does, per request: `LabelRescrape.stash` (label + `.title/.kind/.picked` moved to `filesDir/label-rescrape/<key>/`), `forgetOne` in the three passes (retry state, `home-labels-v1.json` miss, `home-real-labels/done.json` mark, `disc-labels-v3.json` miss, cached disc cover), then the one pass the platform belongs to with `only = uri`, then `LabelRescrape.settle`: new label present -> the stash is dropped (old sidecars never leak onto the new label); none -> the stash is put back. An interrupted run (a game started) restores the old label and requeues. Labels picked before the `.picked` marker existed (fork.36) cannot be told from automatic ones and are not protected.

## 3. Deep technical

- `fill(..., only: String? = null)` on all three passes: `AutoCartLabels` filters `games`; `HomeCartLabels.missingOf` filters `all` (so the "LABELS n/total" counter reads 0/1); `DiscLabels` filters only `missing`, NOT `all`, because `state(context, all)` seeds the v3 miss list from v2 for the discs in `all` and a filtered list would drop everyone else's misses.
- Retry state is single-threaded by design ("only the serial artwork worker mutates"): `forgetOne`, `rearmExhausted` and `runRescrapes` must run on `autoLabelsWorker`; `rescrapeOne` itself only touches a `ConcurrentLinkedQueue` and the file system's marker check, so any thread may call it.
- `AutoLabelRetryPolicy.exhausted` is a separate set from `complete`: `finished()` (saved / NOT_FOUND / INVALID_ARTWORK) removes from it, only `transient()` hitting `MAX_ATTEMPTS` adds. `forgetAll()` also resets the re-arm counters.
- Disk face cache: `DiskCache::key` hashes `{cart:?}` plus size+mtime of rom and label (+ `:name-band` for a borrowed label), so a re-saved label can never be served an old cached face; a label that appears later changes the key from "no file" to "file".
- The stash directory is outside `Labels/` so `CartLabelReset.reset` (which deletes everything in `Labels/`) and `pickedCount` never see it.
- Tests: `LabelRescrapeTest` (refusal, pick protection incl. a pick made after queueing, restore on nothing found, no sidecar leak, force takes the marker, interrupted stash, queue dedupe), `LabelPublishQueueTest`, `AutoLabelRetryPolicyTest` (re-arm spacing/cap/confirmed-missing excluded). Not verified: Kotlin compile (CI), device behaviour.

## Review fixes (queue review)
- `CartRender::invalidate_cart` now stamps the cart (`stamps`, high 32 bits of the work epoch): a render that was running when the label landed can no longer be taken for the render requested afterwards (test: the old result arrives after the new request).
- `rekey_rack_visuals` removes all old stale keys before inserting the new ones (a 2->3, 3->4 shift lost entries).
- The face cache key gets `:whole-box-v1` for Saturn carts (the letterboxed picture), so an already cached cropped Saturn face does not come back.
- A disc rescrape keeps `disc-covers/<key>.png` (Cart Studio's Real Label) until a new cover replaces it.
- A queued rescrape starts a pass after 1 s instead of waiting for a retry backoff (up to 180 s).
- Known, accepted: `refresh_cart_label` scans every shelf for each uri on the GL thread; Redo All Labels (hundreds of uris) may cost a few ms per frame while it drains.

## Notes added after the 3.0.21 review
- A rescrape sets the old label aside in `filesDir/label-rescrape/` while it scrapes. If the app is killed in that window, `LabelRescrape.recoverAll` puts the label back the next time the label worker starts (never over a newer label).
- A successful rescrape drops that cart's "Names: On/Off" (file name band) choice, because the new label's passes decide it again.
- The passes are deterministic: a rescrape usually fetches the same source and may report "Label updated." with the same picture. It helps after a source update or a wrong first guess.

## Bundled pocket lists, offline labels and retries (test23)

**For players.** The personal APK carries the four WonderSwan and Neo Geo Pocket name lists, so those labels need no download. When a label server is busy or the connection drops, slot tries again by itself (after 1, 5 and 15 minutes, then every 30), and again when the network returns. It no longer sits on "Saving labels" while it is only waiting.

**Engineer level.** `tools/fork-dev/personal-apk/add_dats.py` puts the No-Intro DATs in `assets/personal/dats/` (never committed, public APK unchanged); `ArtCatalogs` reads them before the network. A server or network failure (408, 425, 429, 5xx, timeouts, offline) is an outage, not a miss: it is retried with backoff and `Retry-After` is honoured. A 404 or no match stays a miss. The three label passes share the earliest next attempt.

**Technical.** `LabelNet.kt` notes the failure per thread; `AutoLabelRetryPolicy.outage` never exhausts; each catalog has its own growing cooldown; `AutoCartLabels.networkBack()` clears them. Offline, only the pocket pass runs (`HomeCartLabels.fill(pocketOnly = true)`). Limits: a build with ScreenScraper credentials asks it for a pocket cart without a CRC match before the bundled title guess; the other label passes still need a validated network.

## Less repeated work, and timing lines (3.3.0-test24)

Not tried on a device. **No speed-up has been measured.**

**For players.** slot fetches labels as before, from the same places, with less wasted effort: one name list it used to
download twice is downloaded once, a flickering connection no longer restarts the label search when there is nothing to
do, and a game it has already examined is not examined again until you close slot (or ask with Redo All Labels). A long
first run can still be slow when the label site is busy.

**Engineer level.** The test22 logs showed time going mostly into waiting: the file host answered "503, busy" for the
name lists. Three kinds of waste around that were removed.
- *One cache, one back-off.* Two readers kept separate copies of the same file and only one remembered failures. Now
  there is one download and one retry timer for both.
- *Event filtering.* Android reports "network available" and "network changed" in bursts, and each started a full pass.
  A small gate now asks for a reason: something is due, the last pass had no usable network, or the network came back.
- *In-memory memoisation.* Reading a game file to identify it is expensive. The result is kept per file, keyed by
  address, size and modification date, until slot closes. It is not saved to disk.

Parallel downloads were **not** raised: nothing shows it would help, and the host was already refusing requests. To
decide later steps, the Debug Log now records how long each part takes (counts and times only, never addresses).

**Technical.**
- `OfficialDatSource.load` (GB, GBC, GBA) takes its bytes from `ArtCatalogs.datBytes`: bundled DAT, else
  `slot-art-catalogs` with its shared cooldown. It no longer downloads or writes `slot-studio-dat`; an old file there is
  only a fallback.
- `LabelPassGate.shouldStart(reason, now)`: reasons `LIBRARY`, `GAME_ENDED`, `TIMER`, `RESCRAPE`, `REDO`,
  `FOREGROUND`, `NETWORK_BACK` (after `onLost`), `NETWORK_SEEN`. Only `NETWORK_SEEN` is filtered (last pass put off for
  no validated network, or the next due time has passed). `NETWORK_SEEN` and `FOREGROUND` are spaced `GAP_MS = 3 000`;
  a refused start is remembered and asked once more (`takeRefused`). A `NETWORK_SEEN` during a running pass is asked
  again after it.
- `LabelMemo` (URI; size and date must match): `HomeCartLabels` keeps `(whole, bare)` checksums; `DiscLabels` keeps the
  PSX / PS2 product code and the chosen box name. A choice made without the Redump list, or in an interrupted pass, is
  not kept. `forgetOne` and `forgetTries` clear them.
- Log tag `SlotLabelTiming` (`LabelTiming.kt`):
  - `LABEL_PASS reason= ms= adopt_ms= next_ms=` (`next_ms=-1`: nothing waits)
  - `LABEL_STEP engine=cart|home|disc due= saved= not_found= retry= ms= hash=n/ms own=n/ms catalog=n/ms source=n/ms guess=n/ms fail=n`, only for a pass with carts due
  - `CATALOG <key> code= ms= bytes= retry_after=` (`code=0`: no answer; `retry_after` in seconds)
- `hash` includes disc identification. Cart and home prefetch run on helper threads, so a step's sums can exceed its
  `ms`. Names that could be a URL are written as `?`.
- **Known limits:** memos are lost when the app process ends; whether the earlier one-second retry loop is gone is not
  proven by any log.
- **Tests:** `LabelPassGateTest`, `LabelTimingTest`, `ArtCatalogsDatTest`, `DiscLabelsStateTest`, `HomeCartLabelsTest`.

## Interrupted, offline and busy downloads (3.3.0-test25)

Not tried on a device.

**For players.** Leaving slot while a label downloads no longer marks that game as having no label. Waking the device
before the network is ready no longer pushes the next try minutes away. A busy label server is asked again within
seconds. A PlayStation-style game whose cover site is failing gets the box from the second source instead.

A game already marked "no label" by the old interrupted-download fault is still marked. Rescrape label (or Redo All
Labels) asks again.

**Engineer level.** Four faults seen in device logs:
- *Cancellation read as absence.* A cut-off download returned "nothing", which the code after it recorded as a permanent
  miss. Each item now carries a latching cancellation flag, checked before anything is recorded.
- *Connectivity counted as server failure.* DNS and routing errors are now their own class: a short, capped wait that
  leaves the server's backoff alone, ended early by foreground or a network callback.
- *Backoff too slow for "busy".* 429 and 5xx now wait 10 s, 30 s, then 1, 5, 15 and 30 minutes (longer if
  `Retry-After` says so). Timeouts keep the old ladder.
- *Fallback only on 404.* The second source was asked only when the first said "I don't have it", not when it failed.

**Technical.**
- `StopLatch` wraps `shouldContinue` per item (and per rescrape request): once false, it stays false.
  `LabelOutcome.settle(outcome, trouble, stopped)` turns `NOT_FOUND` / `INVALID_ARTWORK` into `INTERRUPTED` (or
  `NETWORK_ERROR` when a server or network failure was noted), and a retryable outcome without such a failure into
  `INTERRUPTED`, so no retry is spent.
- `LabelNet.Trouble(retryAfterMs, offline, busy)`. Offline: `UnknownHostException`, `NoRouteToHostException`,
  `ENETUNREACH`, `ENETDOWN`, "Software caused connection abort". Offline waits 10, 30, then 60 s
  (`AutoLabelRetryPolicy.outage`; the list cooldowns in `ArtCatalogs` / `LaunchBoxArt` wait 10 s).
  `offlineBack()` runs on a pass started by `FOREGROUND`, `NETWORK_SEEN` or `NETWORK_BACK`.
- `LabelPassGate.ended(..., offline)`: after a pass that met no network one `NETWORK_SEEN` may start a pass before the
  due time (once per offline streak, so callback bursts can't loop).
- Timers (`next_ms=-1` with work left): a pass deferred for an unvalidated network now rechecks after 60 s; a closed
  ScreenScraper window (refused request, one hour) now reports waiting carts with a timer for its end. `next_ms=-1`
  after leaving the screen is expected: `onResume` starts the next pass.
- `DiscLabels`: a libretro failure (box list or cover) asks `LaunchBoxArt.box`. A box saved that way is final, like any
  saved label (Rescrape label asks libretro first again). If LaunchBox has none, the disc stays retryable, never
  `NOT_FOUND`. The other engines were left as they are: ScreenScraper's only alternative is a guess by name (another
  game's label), and the cartridge passes already try their second source when the first fails.
- **Tests:** `LabelOutcomeTest`, `LabelPassGateTest`, `LabelNetTest`.
