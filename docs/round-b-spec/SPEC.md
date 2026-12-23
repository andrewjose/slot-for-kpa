# slot AJ round B and guided setup: build spec

Written 2026-12-23 on `spec/round-b`, base `1ef512f2` (release 3.2.0). Spec only: no product code is changed by this document. Proposed version: **3.3.0** (owner decides).

Scope, in the owner's words "have Fable spec items 1 and 2":

1. Round B, decided earlier: **(A)** a moved ROM keeps its save name (this replaces the same-named-ROM design, dropped by the owner); **(B)** unified manual save states; **(C)** audio time-stretching for fast-forward, default Off; **(D)** a koko shader parameter page.
2. **(G)** Guided setup from the server on a fresh device.

Conventions
- `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `KT/` = `android/app/src/test/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`, `G/` = `crates/slot-gfx/src/koko/`.
- "Verified" = read in the code at `1ef512f2`; line numbers are at that commit. "Not verified" = said so. Nothing here was run on a device.
- Tests without a device: Rust `cargo +stable test -p slot-android --lib --offline` (with `--features runtime-tests` and `RUSTFLAGS="-L /tmp/egllib"` for the runtime tests); Python `python3 -m unittest` in `tools/save-server`; Kotlin pure-JVM tests are compiled and run only by the CI Checks workflow (`.github/workflows/checks.yml`).
- Built on, not repeated: `docs/next-round-spec/SPEC.md` (items 2c, 6, 7, 8; referred to as "NR"), `docs/onboarding/SPEC.md` (turnkey rules, P1, P2, P7, P8, P16), `docs/turnkey-sync.md`, `docs/rom-sync.md`, `docs/menus.md`.
- Owner decisions already taken (PC handoff file, "Decisions 2026-12-21 14:10 PT"): **D7** unified states show both with KEEP BOTH, deletes do not propagate. D8 and D9 of NR were never answered; they are questions Q5 and Q6 below.

## 0. Guarantees this round must keep

| # | Guarantee | Where it binds |
|---|---|---|
| I1 | A save or state is never lost and never silently rolled back. Anything replaced by slot is first on the server or in Save Backups. | A, B, G |
| I2 | The player can always force a new game: every launch question keeps a row that starts the game (`START WITHOUT`, `START NEW ANYWAY`). | G |
| I3 | The client never sends DELETE or MOVE. The server keeps answering 405 (`docs/rom-sync.md` D2). New server files are created with `If-None-Match: *` and changed only with `If-Match` (a bare PUT under `slot-saves/` answers 428: `tools/save-server/save_server.py:1186-1192`). | A, B |
| I4 | Cleartext http stays refused except to the device itself (`CloudPreset.urlAllowed`, `K/saves/cloud/CloudPreset.kt:43`, `WebDavClient.checkUrl`). | G |
| I5 | No real host name, user name or password in the repo, in tests, fixtures or docs. Examples use `https://name.example.ts.net`. | all |
| I6 | koko-derived files are never committed and never in the public CI APK. Tests use the existing fixture manifest or the `KOKO_BUNDLE` environment variable. | D |
| I7 | Credentials stay in the private preferences file (`CloudPrefs.FILE`, opened `MODE_PRIVATE` at `K/saves/cloud/android/CloudUi.kt:164`). They are never written to an export, a settings backup, a log or a server file. `SettingsBackup` copies two settings files only (`K/SettingsBackup.kt:25`). | G |
| I8 | Turnkey: no new step is added to an install that already works. New questions appear only where slot cannot know the answer. | all |

---

## A. A moved ROM keeps its save name

The larger design for same-named ROMs (server owner records, SAME GAME / DIFFERENT GAME, rebinding, folder-based names) was dropped by the owner. It is parked at commit `e782059f` (code of its first two packages on `wp/rb-a1`, `wp/rb-a2`). Same-named ROMs behave as in 3.2.0: the second one launched gets ` [8 hex]`.

**Problem.** `Saves/SaveNames.tsv` is keyed by the ROM's document URI. A ROM moved to another folder, or found through another chosen ROM folder, has a new URI while the old row holds the plain name, so it got `Name [hash]`.

**Fix.** After a complete scan of every ROM folder, before the library is shown or synced: a library game with no row takes over the row of the same save family and stem whose URI has left the library, keeping its assigned name. No save file is copied or deleted; the file stays 4 columns.

Nothing moves (today's behaviour) when any of these holds: the scan was cut short or failed, or a chosen ROM folder cannot be opened; the old ROM's SD card is not mounted; the old document still exists in a still-chosen folder (unless it is the new entry, seen through another folder); the file name differs; more than one library ROM of the family has the stem, or more than one gone row does; a third row of the family holds the assigned name; the old ROM's content identity is cached and the new one differs or cannot be read.

Code: `save_names::moves` / `retarget_all` (`R/save_names.rs`), `R/moved_files.rs` (the private files kept under the ROM's id go along), `K/saves/SaveNameMoves.kt` (pure gates), `K/saves/android/AndroidSaveNameMoves.kt` (facts), `MainActivity.scanLibrary` / `publishPendingLibraryIfIdle` (the hook). Details: `changes/MOVE.md`.

---

## B. Unified manual save states

Design: NR section 6, agreed as D7. It stands with the changes below, which come from the 3.2.0 code.

**Changes to NR 6.**
1. **Index letter.** NR 6 used `S` for the slot base; `S` is now "unsent eject state" (`CloudStates.kt:928`). Use **`X`**: `X <TAB> core <TAB> stem <TAB> slot <TAB> sha`. Letters in use: `B P H N U D Q S V R O W Z T A K C G M` (`:907-945`).
2. **Words.** The player sees Polaroids, a ring of 10 ordered by time (`crates/slot-store/src/ring.rs:7`); RetroArch's slot files are behind them (`K/ManualStateLinks.kt`). "Slot" is therefore shown only in Cloud Copies ("Slot 1" to "Slot 10" for `.state`, `.state1` to `.state9`). The conflict page keeps the title CHOOSE A SAVE STATE and its cards (`CloudPages.stateQuestion`, `K/saves/cloud/CloudPages.kt:358`), and opens on this device's card (`docs/menus.md`, starting rows).
3. **No extra local backup.** NR 6 asked for a device backup before a same-slot pull. The rule that already exists is stronger and stays the precondition: a slot is replaced only when it is unchanged since it was linked **and** its content is on the server now (`ManualSlotPick.pick`, `CloudStateSlots.kt:399-409`; 3.1.0-test14 "A Polaroid is only replaced when its state is on the server now"). A slot that fails it is not pulled into; it is reported as waiting.
4. **Taking the 11th Polaroid** replaces the slot of the oldest one on the device (`ManualStateLinks.slotFor`, `:52-56`). In table terms that is "local changed, head = base": push, then compare-and-swap the head. The replaced content becomes that slot's history.
5. **ROM guard.** A head whose sidecar names another ROM is never taken (`StateMeta.otherRom`, `CloudStates.kt:154`). Games with no ROM id push but do not pull, as today (ST12).
6. **Marks kept.** `V` (unsent manual states), the ring guard (`ManualDecide.pullEvictsUnsent`, `CloudStateSlots.kt:191`), the 64 MiB per-game cap, "never during play", the clock rule and MANUAL mode are unchanged and each keeps its test.
7. **Old clients and pruning.** 3.2.0 recognises manual objects by exact shape (`ManualLayout.shaPrefixOf`, `belongsTo`, `:89-110`), so `<stem>.slots` is ignored by it. `prune_versions.py --states` prunes only `.a-` eject states and `.p-` pictures (`:6-12`), never `.m-` objects, so table-named objects are safe; add the test NR 6 asked for and change nothing else. A 3.2.0 device keeps doing the set union: its uploads are objects no table names, shown as "Other states" and placed by the first updated device that has or pulls them.

**Table file** (NR 6.1): `slot-saves/_states/<Core>/<stem>.slots`, header `slot-state-slots 1`, lines `slot, sha24, made, device, set-at`, newest first per slot, at most 10 per slot, create-only then `If-Match`.

**Decision** (NR 6.2, pure `SlotDecide.decide(local, base, head)`), unchanged: equal: record; local = base and head differs: same-slot pull (subject to change 3); local differs and head = base: push object, swap head; both differ: ASK with the cards, `KEEP CLOUD` / `KEEP THIS DEVICE` / `KEEP BOTH` (only when a slot is free on both sides) / `LATER`; deleted here: nothing, never propagated; new here: push and swap; new there: pull into the same slot.

**First unified sync of a game** (NR 6.5): no table: this device creates it from its slots. Table and no bases here: match by content first (same sha in the same slot is the base; same sha in another slot moves this device's slot file to the cloud's number when that number is free here). Nothing is asked while a free slot exists.

**Cloud Copies** (NR 6.3, 6.4): manual states grouped by slot from the table (head, then history, with the pictures that are already uploaded); objects in no table under "Other states". Restoring a copy asks for the destination (default: its own slot; rows show each slot's picture time or "empty"; a slot that fails change 3 is marked "not sent yet" and cannot be chosen). The restored slot is a local change and becomes the head by the normal rule.

**Files.** `K/saves/cloud/CloudStateSlots.kt` (table, `SlotDecide`, plan), `CloudStateSlotSync.kt` (engine), `CloudStates.kt` (`X` records, report, question queue), `CloudCopies.kt`, `K/saves/cloud/android/CloudManualStatesUi.kt` (slot move), `CloudStatesUi.kt`, `CloudUi.kt` + `CloudUiLogic.kt` + `CloudPages.kt` (Cloud Copies page, picker), `K/ManualStateLinks.kt` (a link follows a moved slot), `tools/save-server/test_prune_versions.py`, fixtures, `docs/cloud-states.md` (new section, three levels). No Rust change.

**Tests** (JVM, fake WebDAV): NR 6 list, plus: `X` round trip and an index with `X` lines read by a copy of the 3.2.0 parser; the 11th Polaroid; a slot that is not on the server is never pulled into; a head from another ROM; a held game; a 3.2.0 fake client uploading objects beside the table; `.slots` torn or oversized (ignored, never overwritten); the compare-and-swap race; restore into a chosen slot.

**On-device checks.** NR 6 list.

**Risk: high.** For the first time a Polaroid's slot can be replaced by itself. Opus builds the engine; a second Opus reviews it before any UI work.

---

## C. Fast-forward audio time-stretching, default Off

Design: NR section 7. Line numbers at this commit:

- While fast-forwarding, PCM is queued only when Fast Forward Sound is on and Kotlin reported support (`R/runtime.rs:9305-9308`), into the bounded FIFO (`:9330`, limit 96 000 shorts when fast).
- Kotlin plays it faster: Android's stretch with pitch 1.0 (`K/MainActivity.kt:2633-2640`); when the device refuses, a raised sample rate, which raises the pitch (`:2649-2656`); when that is refused too, silence (`:2657-2661`). A low-latency track takes no playback parameters (`:2625`).
- Fast Forward Sound is **off on a fresh install** (`R/settings.rs:1128-1130`) and on for settings files from before that field (`:1037`); the personal defaults also write it off (`K/PersonalDefaults.kt:38-39`).

**Build.**
1. New `R/audio_stretch.rs`: streaming WSOLA for interleaved stereo `i16`, as NR 7.1 (window about 20 ms, 50 % overlap, search of 5 ms either way on a mono, 4x decimated copy, speed 1.25 to 6.0, fixed buffers, `process`, `reset`).
2. `nativeFastAudioMode(mode)` replaces the boolean (`R/runtime/jni_exports.rs:1118-1123`; keep the old export as a wrapper): 0 muted, 1 Android stretch, 2 raised pitch, 3 slot stretch.
3. Kotlin: when Android refuses the stretch (`stretchUnsupported`), choose mode 3 and leave the track at 1x. Mode 2 only if mode 3 reports an overrun twice in a second. Mode 1 is unchanged where Android's stretch works.
4. Runtime: in mode 3 the committed PCM goes through the stretcher before `enqueue_pcm_bounded` at `:9330`, with the speed from `AUDIO_SPEED_PERMILLE`; `reset()` when fast-forward ends. Speculative Run-Ahead audio stays excluded, as the comment at `:9310-9312` requires.
5. **Default Off means:** no new row, and Fast Forward Sound keeps its defaults. The stretcher is what "On" does on a device that cannot stretch. Nobody who has it off hears a change.

**Files.** `R/audio_stretch.rs` (new), `R/lib.rs`, `R/runtime.rs` (the block at `:9300-9340` only), `R/runtime/jni_exports.rs` (the audio export only), `K/MainActivity.kt` (the block at `:2620-2662` and one `external fun`), `docs/ff-audio-stretch.md` (new, three levels), changelog fragment.

**Tests** (Rust): NR 7 list (length, pitch of a 440 Hz sine within 1 %, no clicks, stereo alignment, chunking invariance, silence, speed change, reset), plus: no allocation after the first call (capacity asserted), and mode 3 never queues more than the FIFO limit.

**On-device.** Odin 3 at 2x, 3x, 4x, 6x in a GBA and a SNES game: normal pitch, no crackle, no growing delay after 60 s; Debug Log `FF audio: speed=..., slot stretch`. A device where Android stretches: unchanged.

**Risk: medium** (real-time audio; nothing persistent). Sonnet builds, Opus reviews.

---

## D. koko parameter page

Design: NR section 8 and `docs/koko-parked.md` ("Parameter page"). Items 9 and 10 of NR are already in 3.2.0 (`Settings.koko_default`, `R/settings.rs:1021`; `setting_value_text`, `R/runtime.rs:5884`), so this page is the last koko item of that list.

**Verified.**
- Values resolve as pragma default, preset, user, forced (`G/manifest.rs:699-712`). The user list is `KokoSpec.params` (`G/mod.rs:43-48`); its only source today is the Curvature row (`Settings::koko_curve_params`, `R/settings.rs:256`; handed over at `R/runtime.rs:5923`).
- The manifest has each parameter's `id`, `label`, `default`, `min`, `max`, `step` (`G/manifest.rs:157-169`), but `Param` is `pub(crate)`: the UI cannot read it yet.
- The pause menu is drawn by the Rust renderer (`docs/menus.md`, Level 2). The SlotPage pattern is for the Android pages and does not apply here; the page follows the existing Rust menu rows (value on the right, left and right change it and change it back, the line under the title explains the row).

**Build.**
1. `slot-gfx`: `pub fn koko_params(root) -> Result<Vec<KokoParamInfo>, KokoError>` (id, label, default, min, max, step) and `pub fn koko_preset_params(root, preset) -> Vec<(String, f32)>`, both reading the manifest only, like `koko_presets` (`G/mod.rs:58`).
2. Pause > Screen, shader Custom: a row **Shader Settings** under Curvature opens the page. Rows, each shown only if the installed bundle has the id: `DO_VIGNETTE`, `V_SIZE`, `DO_SPOT`, `S_POWER`, the PIXELGRID mask strength, HALO power, BLOOM power, `GAMMA_OUT`, `TEMPERATURE`, `SATURATION`, `NTSC_MIX` (the exact ids of the three described ones are read from the bundle manifest by WP-RT and written into the docs, not guessed here). Row labels are slot's own short names, not koko's label text.
3. A row shows `Preset` (no override) or a number. Left and right step by the manifest step inside min..max, starting from the preset's own value; stepping back onto the preset's value shows `Preset` again and removes the entry. Last row **Reset to Preset** clears the page (asks once, opens on CANCEL).
4. Storage: `Settings.koko_params: BTreeMap<koko key, BTreeMap<param id, f32>>` (`#[serde(default)]`, left out of the file when empty), and a per-game override beside `screen_custom` (`R/emulation.rs:24`). In a game the page edits the game's values, as the other Screen rows do; Settings > Systems edits the system's.
5. Order handed to the runner in `apply_koko` (`R/runtime.rs:5912-5924`): Curvature row values, then the page's. Curvature ids are not on the page, so they never overlap.
6. Changes apply live through `apply_koko`. Unknown ids are skipped by `resolve_values` already, so a newer bundle that drops an id needs no migration.
7. No bundle (the public APK): the row does not exist.

**Files.** `G/mod.rs`, `G/manifest.rs` (accessors only), `R/settings.rs`, `R/emulation.rs`, `R/runtime.rs`, new `R/runtime/koko_page.rs`, `R/runtime/ui_feedback_tests.rs`, `docs/koko-mode-s.md`, changelog fragment.

**Tests** (Rust, fixture manifest): NR 8 list, plus the two accessors, "stepping back to the preset value removes the entry", and "no bundle: no row".

**On-device.** NR 8 list. **Risk: low** (personal builds only). Sonnet.

---

## G. Guided setup from the server on a fresh device

### G1. Today (verified)
- A fresh install shows the hint "PRESS START, THEN SELECT LIBRARY TO ADD GAMES" (`R/runtime.rs:2157-2161`, drawn at `:9688-9699` while every shelf is empty and the status is `shelfNone`, `K/MainActivity.kt:1710-1711`).
- The pieces of a setup exist on three pages: SERVER AND LOGIN with its test (`CloudPages.account`, `K/saves/cloud/CloudPages.kt:197`; `CloudUi.saveAccount` `:786`, `testConnection` `:911`), the ROM folder picker (`MainActivity.chooseRomFolder`, `:3428`), and ROM Sync's system rows and Server Library (`K/roms/RomPages.kt:42`).
- A personal build fills address, user and optional password once from `assets/personal/cloud.json` (`CloudUi.applyPersonalPreset`, `:279-294`; `CloudPrefs.applyPreset`, `K/saves/cloud/CloudPrefs.kt:333`). The public APK has no such file.
- A new setup is Automatic (`prefs.startAutomatic()`, `CloudUi.kt:803`), its first sync shows no plan (`docs/onboarding/SPEC.md` T2), a downloaded game brings its save (G1 there) and a launch with no local save asks the cloud (G2 there).
- ROM Sync creates a system's folder inside the chosen tree when none exists (`RomFolderBinding.bindAll`, `K/roms/RomFolderBinding.kt:116-150`; `K/roms/android/LocalSink.kt:76`). Every system starts On demand (`RomUiText.defaultMode`, `K/roms/RomUiText.kt:54`).
- The shelf shows downloaded games only when the whole queue has ended (`docs/onboarding/SPEC.md` P8).

So a fresh device needs, by hand: START, Library, Saves, Cloud Saves, the form, back, ROM Folder, the picker, ROM Sync, a mode or a pick per system, and a wait. Guided setup is that path as one page that does the next step by itself.

### G2. Behaviour

**When it shows.** Once, on the idle shelf (the hook `CloudUi.onShelfIdle`, `:736`, is the model), when no ROM folder is chosen, no setup was finished or declined, and a server address is known (a preset) or the build is asked to offer it (Q3). Always reachable as **Library > Set Up From Server**, also on a device that is already set up: it shows what is done and does only what is missing.

> **SET UP THIS DEVICE**
> Get your games and saves from your server.
> `SET UP FROM MY SERVER`
> `CHOOSE A ROM FOLDER ONLY`
> `NOT NOW`

`NOT NOW` and B are remembered (`setup_declined`); the Library row stays.

**Steps.** One window (`SlotPageHost`), one page per step, B goes back one step, a finished step shows a check and is skipped. Each step looks at the real state, not at a counter, so a closed app or a second run carries on where things stand.

| # | Step | Done when | What it uses |
|---|---|---|---|
| 1 | **SERVER** address, user, password, device name. Prefilled from the preset; a stored password is never shown or put into the form (`docs/menus.md`, Privacy). | address and user are stored | `CloudPages.account`, `saveAccount` |
| 2 | **CHECK** connects and signs in. A failure names its cause with its own rows: no network (`RETRY`), Tailscale (`OPEN TAILSCALE`, `RETRY`), server silent (`RETRY`), wrong login (`EDIT`), certificate (`EDIT`), plain http (`EDIT`; refused, I4). | a probe passed in this run of the page | `CloudProbe.run`, `Reach`, `TailscaleWake` |
| 2b | **DEVICE NAME** only when `slot-saves/_devices/<name>.json` already exists and this install has never synced: "A device called `odin3` already syncs here." `THIS IS THAT DEVICE` / `USE odin3-2`. (P7: two devices under one name share a request queue and a status file.) | answered | one stat |
| 3 | **ROM FOLDER** opens Android's picker with one line of help ("Choose or make a folder for your games, for example ROMs"). | an All Systems folder is readable | `openRomFolderPicker` |
| 4 | **WHAT TO GET** reads the server's list and this device's free space. Rows: `GAMES I HAVE SAVES FOR  37 games, 1.2 GB` / `EVERYTHING  1,204 games, 96 GB (41 GB free)` / `LET ME CHOOSE` (one row per system: Off, On demand, Auto-sync, with its size) / `NOTHING NOW`. A row that does not fit is shown with "not enough room" and cannot be chosen. Wi-Fi Only stays on; on a metered network the page says downloads wait for Wi-Fi. | a choice is stored | `RomUi.fetchListing`, `RomSyncPrefs.setMode`, the queue |
| 5 | **GO** shows the work: `Server` check, `ROM folder` check, `Games 3 of 37` with the ROM NOW line, `Saves 12 restored`, `Waiting for you 1`. "You can leave this page. slot carries on." B closes; the status icons and the silent notification carry on as in 3.2.0. | queue empty and a sync ended | `RomNow`, `CloudNow`, `CloudOwed` |

When all is done: notice `Set up from your server` / `37 games, 31 saves`.

**"Games I have saves for"** (pure `SetupPick.withSaves`): list `slot-saves/` once and each core folder once; for every `<Core>/<stem>.srm` (and the cores' other save extensions) find the units of the server's ROM index whose file stem equals the save stem without its ` [8 hex]` suffix, compared without case, in a system that this core can run. A save with several matching ROMs takes all of them (A then gives each its own save). Saves with no ROM on the server are counted and named on the page ("4 saves have no game on the server"). The systems themselves stay On demand, so later games still wait to be asked for; games already here keep updating (C4 of the onboarding spec).

**What saves do during setup.** Nothing new: the account is Automatic, the first sync runs without a plan, every finished download is put in `PullWanted` and its save and eject state are pulled once it is on the shelf, and with part A each downloaded ROM is identified and given its name before its save is pulled. A game started before its save arrived gets the existing NO SAVE FOUND question, whose `START WITHOUT` row is the forced new game (I2). No save is written for a game that is not on the device.

**Games appear while the queue runs (P8).** While a queue is running and the shelf is idle, the library is rescanned after every 10 finished games or 10 minutes, whichever comes first, and once at the end as today. Not while a game is loaded.

**Not part of this.** Settings, per-game options, labels and Cart Studio picks do not come from the server (nothing uploads them). BIOS files come with the personal build or the BIOS Folder row. Standalone emulators and their saves are outside slot.

### G3. Design

- `K/setup/SetupFlow.kt` (new, pure): `SetupFacts` (address set, probe result and age, device-name clash, folder readable, listing, free bytes, choice, queue counts, sync result) in, `SetupStep` and the page's rows out. `SetupPick` (pure): the save-to-ROM match and the sizes.
- `K/setup/SetupPages.kt` (new): the pages as data, following the ten page rules (`docs/menu-unify/SPEC.md` K2): no cursor on a danger row, labels at most 28 characters, notes at most 2 x 48, `faults()` empty.
- `K/setup/android/SetupUi.kt` (new): the host, the picker result, calls into `CloudUi` and `RomUi`. It owns no engine and stores nothing but `setup_declined`, `setup_done` and the step-4 choice, in the app's own preferences. Credentials go only through `saveAccount` into `CloudPrefs` (I7).
- `CloudUi` gains two small entry points instead of the page reaching into it: `setupProbe(callback)` (the body of `testConnection` without its page) and `accountForm()`; `RomUi` gains `setupListing(callback)` and `setupQueue(choice)`. No engine rule changes.
- Rust: one Library row "Set Up From Server" (`MENU_TEXT`, `LIBRARY_ROWS` at `R/runtime.rs:1175`, the next free UI action after 64, `K/MainActivity.kt:1028`), and the row test in `R/runtime/ui_feedback_tests.rs:1316`.
- P8: `RomQueueRunner` counts finished items and asks `MainActivity` for a quiet rescan through the existing refresh path.

### G4. Tests
- `KT/setup/SetupFlowTest`: every step from every state; kill and reopen at each step; a preset with and without a password; probe failure of each cause; name clash; folder lost after step 3; listing fails; not enough room; metered network; all done.
- `KT/setup/SetupPickTest`: stems with and without suffix, case, two ROMs for one save, a save with no ROM, a core that runs two systems (mGBA: GB, GBC, GBA), disc sets by title.
- `KT/setup/SetupPagesTest`: words, order, starting rows, `faults()` empty; **no page or log line contains the password**; the example address in tests is `https://name.example.ts.net`.
- `ui/MenuPathsTest` picks up "Library > Set Up From Server". `toast_inventory.py --check` gets the two new notices.
- Rust: the Library rows test.
- P8: `RomQueueRunner` rescan rule (10 games, 10 minutes, not while playing, once at the end).

### G5. On-device checks
Factory-fresh or freshly installed device with the personal build: start slot, press A three times and choose one folder; the first game with a save is playable with that save while others download. Same with Tailscale off (the page says so and recovers). Same in the public APK by typing the address. Leave the page at step 5 and come back through Library. A second device of the same model. Start a game before its save arrived: the question appears; START WITHOUT starts fresh and the cloud save is still there afterwards.

**Risk: medium.** New pages over existing engines; the save rules are not touched. Sonnet.

---

## Work packages

Rules for every package: its own branch off `spec/round-b` (or the integration branch `int/round-b` once it exists); only the files it owns; the tests of its section; a changelog fragment `docs/round-b-spec/changes/<WP>.md` (the lead merges fragments into `CHANGELOG.md`, so no package edits it); commit author `andrewjose`, the GitHub no-reply address; no release, no `versionName` change. `K/MainActivity.kt`, `K/saves/cloud/android/CloudUi.kt` and `R/runtime.rs` are touched by several packages: each may edit only the block named, and the lead merges in the order given.

| WP | Section | Owns | Depends on | Model | Risk |
|---|---|---|---|---|---|
| **B1** | B (table, decision, plan) | `K/saves/cloud/CloudStateSlots.kt`, its tests | none | **opus** | medium |
| **B2** | B (engine) | `K/saves/cloud/CloudStateSlotSync.kt`, `CloudStates.kt`, `K/saves/cloud/android/CloudManualStatesUi.kt`, `K/ManualStateLinks.kt`, `tools/save-server/test_prune_versions.py` | B1 | **opus** | **high** |
| **B3** | B (pages) | `CloudCopies.kt`, `CloudStatesUi.kt`, `CloudUi.kt` + `CloudUiLogic.kt` + `CloudPages.kt` (Cloud Copies and picker blocks) | B2 reviewed | sonnet | medium |
| **RT** | C, then D, then the Library row of G | `R/audio_stretch.rs`, `R/lib.rs`, `R/runtime.rs`, `R/runtime/koko_page.rs`, `R/runtime/ui_feedback_tests.rs`, the audio export in `jni_exports.rs`, `R/settings.rs`, `R/emulation.rs`, `G/mod.rs`, `G/manifest.rs`, `MainActivity.kt` (the FF audio block only) | none | sonnet, **Opus review of C** | medium |
| **G1** | G3 pure | new `K/setup/SetupFlow.kt`, `SetupPages.kt`, `KT/setup/*` | none | sonnet | low |
| **G2** | G3 glue | new `K/setup/android/SetupUi.kt`, the four entry points in `CloudUi.kt` and `K/roms/android/RomUi.kt`, `MainActivity.kt` (idle hook and UI action), `K/roms/android/RomQueueRunner.kt` (P8) | G1, RT's Library row | sonnet | medium |
| **DOC** | all | `docs/` (three levels per part: `cloud-states.md`, `ff-audio-stretch.md` new, `koko-mode-s.md`, `guided-setup.md` new, `turnkey-notices.md`), `docs/round-b-spec/PLAYTEST.txt`, the merged `CHANGELOG.md`, `RESUME.md` | each part as it lands | sonnet | low |

**Order and what runs in parallel.**

| Round | Packages (parallel inside a round) | Gate before the next round |
|---|---|---|
| 1 | B1, RT (starts with C), G1 | host tests green; Opus review of B1 (pure code, cheap to review now) |
| 2 | RT (D) | Checks green on the merge |
| 3 | B2, RT (Library row) | Opus review of B2; Checks green |
| 4 | B3, G2 | Checks green |
| 5 | DOC, then one review of the merged result (Fable or Opus: diff against this spec, the guarantees of section 0, mixed-version and rollback tests present and green) | personal test APK only after this, on the owner's go |

**Flagged as risky** (an implementer must not improvise here; stop and report instead):
- **B2**: automatic replacement of a Polaroid's slot. The precondition of change 3 is not negotiable.

**Cannot be checked without a device:** everything Android-side beyond pure JVM tests; audio quality (C); the look of the koko page (D); Android's folder picker and Tailscale in the setup (G); two-device behaviour of A and B.

---

## Questions for the owner

Only the ones that change what is built. Each has the default this spec builds on if there is no answer.

| # | Question | Recommended default |
|---|---|---|
| Q3 | **Guided setup in the public APK:** show the "Set up this device" page on a fresh install there too, or only in builds that come with a server address (yours), with the Library row for everyone? | Only with a preset; Library row for everyone. |
| Q4 | **What setup downloads first:** open on "Games I have saves for" (small, fast, you can play in minutes; other games stay On demand), or on "Everything"? | Games I have saves for. |
| Q5 | **Fast-forward sound (NR D8):** slot's own stretch is used only where Android's is refused (your Odin 3), and Fast Forward Sound stays Off by default. Or use slot's stretch on every device so all sound the same? | Only where Android's is refused; default stays Off. |
| Q6 | **Shader Settings rows (NR D9):** the eleven listed, Curvature stays its own row, values per system with a per-game override. | As listed. |

## Sources not available to this spec
- Project docs `claude/slot-aj-next-release-decisions.md`, its addendum and `claude/slot-aj-save-sync.md` could not be read in this session (no Projects tool). A local copy of the addendum (items 6 and 7 of the 3.0.16 list) says nothing about this scope. The decisions used here come from the repo docs and the PC handoff file (D3 and D7, 2026-12-21). If those Project docs say more about same-named ROMs or unified states, they win over this spec.
- Not verified, and named where they matter: how 3.2.0 treats unknown settings keys on save; the exact koko ids of the mask, halo and bloom strength (D).

## State and how to resume
- 2026-12-23: this spec is complete on `spec/round-b` (worktree `/home/claude/wt-specb` in the cloud session; the branch is on GitHub). No code written, no package started.
- Next: owner answers Q3 to Q6 (defaults stand otherwise); then round 1 of the work packages. Progress is to be recorded in `docs/round-b-spec/RESUME.md` (STATE, HOW TO RESUME, PROGRESS LOG per the project's resume standard), created by the first package that lands.
- Not done here: PC handoff file, project tracker and online sheet (the coordinating session owns those).
