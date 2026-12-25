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
