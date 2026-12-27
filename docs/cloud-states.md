# Cloud save states: the eject state goes to the cloud too (slot AJ 3.0.18)

Three levels, as the project rule asks: (1) plain language, (2) for software engineers who do not know emulation, (3) deep technical. The saves side this builds on is `docs/cloud-saves.md` (its section 5 summarises states for the device checklist); Andrew's decisions are in `docs/saves-decisions.md`.

Andrew's request (2026-12-13): "if I end the game with slot on one device, it ejects the cartridge and a state is saved automatically. I want it to push at that point if possible, so that when I pick up on a new device, that device should pick up the save state as well." This supersedes the earlier "saves only, states off" decision **for this one state** (the eject/resume state). Manual Polaroid slots are synced from 3.0.19 (section 5).

Follow-up decisions (2026-12-13, from the coordinator): core-version mismatch between devices is low risk (slot ships its own cores and only one changed), so record the app version but do not gate on it; keep the same-ROM and same-core checks and the failed-load fallback (normal boot plus a toast, the save never touched); **always keep the previous local resume state as an undo** (one tap), and when a cloud state fails to load, offer to put the previous one back.

Status: **not verified on device.** The pure engine and the streaming HTTP are unit-tested locally; the Android glue (`CloudStatesUi.kt`, the `RetroArchStorage` and `MainActivity` hooks) only compiles in CI (it was type-checked here against hand-written Android stubs, which is not the same thing).

**Changed in 3.1.0-test13 ([turnkey-sync.md](turnkey-sync.md), rules ST1 to ST12).** States now follow every automatic run, not only a library scan; the eject state is also sent when the handheld sleeps; a newer state that goes with the save is taken at launch without a question; and the launch page NEWER SAVE STATE (USE CLOUD STATE / KEEP THIS DEVICE'S) is gone. Where this page describes the older launch behaviour, the new page wins.

---

## 1. Plain language

**What slot. already did.** When you Save and Eject, slot. writes two things: the game's own save (what the game saves at a save point), and a *save state*, a snapshot of the exact moment you stopped. Next time you put the cartridge in, slot. resumes from that snapshot.

**What is new.** If Cloud Saves is set up, slot. sends that snapshot to your save server after the save and in the background. Your other device gets it when slot starts or comes back, or when you launch the game, so the game resumes where you left off. See [turnkey-sync.md](turnkey-sync.md) for the cases where it can't.

**Safety rules.**
- A snapshot is only used **with the save it was made with**: all of the game's save files, not just the main one (Neo Geo games also keep NVRAM and a memory card, Neo Geo Pocket games a flash save; these count too). If your other device has a different save for that game (for example you picked "Keep this device" in a save conflict), the cloud snapshot is left alone and the game starts from its save as usual. This stops a snapshot from quietly rolling your save back.
- A snapshot is only used **by the same emulator** (mGBA snapshots go to mGBA, never to gpSP) and **for the same game** (same save name).
- A snapshot on this device is **never replaced by the cloud's when both changed**: since 3.0.20 slot. asks which one to keep (section 7); the time a snapshot was made never decides.
- Whenever a cloud snapshot replaces this device's, the old one is **kept on this device** (the last two). **Library > Saves > Cloud Saves > OPTIONS > UNDO CLOUD STATE (game)** puts it back with one tap.
- If a cloud snapshot does not load on this device, the game simply starts from its save (nothing is changed) and you get a message; when you eject, slot. offers to put this device's previous snapshot back.
- Nothing is ever deleted on the server.

**At launch.** A newer snapshot that goes with this device's save is taken without asking (`Resuming from <Device>`), and the old one is kept. If a newer one is known but not here, if both devices moved on, or if it was made with another version of the ROM, slot asks first. Since 3.1.0-test13 the check has its own time (at least 2 s, up to 15 s to download), and Wait for Cloud Check is on by default.

**The option.** **SYNC SAVE STATES** (on by default once Cloud Saves is set up) in Cloud Saves > OPTIONS. It follows SYNC MODE: in **AUTOMATIC** snapshots go up when you eject or sleep and come down on their own; in **MANUAL** they move when you press SYNC NOW (and with the save of a game just downloaded, or when you take a cloud save for a game with none here) (together with the saves, and the SYNC NOW message counts both); with **OFF** nothing moves. The status bar's cloud icon covers snapshot transfers too: dots while one runs, a cross if one failed (a slashed cloud if the server could not be reached).

**Sizes.** Most snapshots are small (tens to hundreds of KB). PlayStation snapshots are the big ones (about 1-2.5 MB compressed). Anything over 64 MB is skipped. N64, Saturn, PS2, PSP and Dreamcast games run in other apps, so slot. has no snapshot of them to send.

---

## 2. Engineer level

**What a save state is.** An emulator core can serialise its whole machine (CPU registers, RAM, video memory, sound chip, the cartridge's battery RAM) into one opaque blob through libretro's `retro_serialize`, and load it back with `retro_unserialize`. Think of it as a VM snapshot: precise, but only meaningful to the same emulator (and usually the same emulator *version*), and it **includes the battery save**. Loading a state therefore overwrites the in-game save in memory; the next eject writes that memory back to the `.srm` file. That is why a state from another device must only be loaded when the save on this device is the one the state was taken with: otherwise loading it rolls the save back.

**Where slot. keeps the eject state (findings).**
- Native side (`crates/slot-android/src/game.rs`, `Game::save_for_eject`): on Save and Eject with the per-game option **eject_save** on (default true) and not in Link/Multiplayer, it writes the battery save, then `core.serialize()` to a private file `filesDir/Saves/<rom id>.<core key>.state` (raw libretro bytes; `<rom id>` = SHA-256 of the ROM's document URI, so it differs per device) and a RetroArch container (RASTATE v1: `MEM ` block + `END `) to `...retroarch-export.state.auto`.
- Kotlin (`RetroArchStorage.exportAfterSave`) then compresses that container to RetroArch's `#RZIPv1#` format (zlib, 128 KiB chunks) and writes it to the player's RetroArch states folder as `<states folder>/<Core>/<stem>.state.auto` (or slot.'s private `filesDir/States/<Core>/<stem>.state.auto` when no states folder is chosen). **This file is the portable one**: it is named after the game (not the device-specific URI hash), its folder is the core name, and RetroArch itself can load it.
- On the next launch `RetroArchStorage.importBeforeLaunch` reads that file, decodes it, stages it as `...retroarch-import.state.auto`, and the native side prefers it over its private copy (`game.rs`, "Prefer a successfully decoded RetroArch auto state, then the Slot private state"). A state that fails to decode is skipped (the private state is used); a state the core refuses (`retro_unserialize` fails) is logged and the game boots normally from its save.
- Guards that already existed: `state-stale.once` ("the auto-state is older than the battery": set when you eject without a state after saving in-game, or when a restored/imported save is adopted), `skip-resume.once` and generations for mGBA/gpSP core switches. Cloud states respect all of them.
- RetroArch states carry **no core name or version**. slot. ships its own cores inside the APK, so the app version identifies the core build; slot. records it but does not gate on it (Andrew: low risk).

**Typical sizes** (estimates from each core's serialise size, not measured on a device; rzip shrinks them a lot):

| Core (folder) | Raw state | rzip on disk (typical) |
|---|---|---|
| mGBA (GBA) | ~390 KiB | ~60-200 KiB |
| gpSP | ~500 KiB | ~80-250 KiB |
| Gambatte / mGBA (GB, GBC) | ~40-130 KiB | ~10-60 KiB |
| FCEUmm, Nestopia | ~10-80 KiB | ~5-30 KiB |
| Snes9x, bsnes | ~0.4-0.6 MiB | ~100-300 KiB |
| Genesis Plus GX, PicoDrive | ~0.3-1 MiB | ~100-400 KiB |
| PCSX-ReARMed (PSX) | ~4.3-4.6 MiB | ~1-2.5 MiB |
| Beetle PCE Fast (PCE / CD) | ~0.2-0.4 MiB | ~50-150 KiB |
| Geolith (Neo Geo) | ~0.3-1 MiB | ~100-400 KiB |
| Beetle NeoPop, RACE, Beetle WonderSwan | ~0.1 MiB | ~20-60 KiB |
| N64, Saturn, PS2, PSP, Dreamcast | none (external apps) | none |

So in practice states are 1-3 MB at most; the 64 MiB cap and the streaming code are headroom.

**Design.**
- *A second, separate engine* (`CloudStates`) next to the saves engine (`CloudSync`): own lock, own executor thread, own index file, own size cap (64 MiB vs 2 MiB), own time limits (connect 5 s, 30 s per read, 10 min per transfer). The saves engine is untouched apart from a 1-line accessor in the glue; the save upload on eject runs first on its own thread, so a big state never delays it.
- *Server layout* (an extension of the saves layout): `slot-saves/_states/<Core>/<stem>.state.auto` (the exact bytes of the device file) plus `slot-saves/_states/<Core>/<stem>.state.auto.meta`, a small text sidecar: sha256, size, **the state file's ETag right after upload**, when it was made, device, app version, core, and the **pairing hash of the save files it was taken with** (the `.srm` sha256 for most cores; 3.5a) (or `none`). A reader trusts the sidecar only when its ETag and size match the file it describes (otherwise another device is mid-upload: skip this time). The saves engine ignores folders starting with `_`, so `_states` is invisible to it.
- *No `_versions/` for states*: a state is superseded by the next eject, can be MBs, and is a convenience; the save beside it is versioned and is the source of truth. Writes are still compare-and-swap (`If-Match` on the ETag last seen, `If-None-Match: *` for a new file), and the client still has no DELETE or MOVE.
- *Pairing* (the key safety rule): a cloud state is taken only when this device's save files (the pairing hash: `<stem>.srm`, plus `.nv`/`.mcr` for Geolith, `.flash` for Beetle NeoPop, `.ngf` for RACE, see 3.5a) equal the save named in the sidecar; a save file that cannot be read makes the pairing unknown, which never pairs; a local state is uploaded only when it is known to go with the current save (recorded at the eject from the `"state": true` flag the native side now adds to its exit event, or inferred for older states: no stale guard and not older than the save).
- *Decision* (`StateDecide`, a pure function): three-way with a base (the state both sides had at the last state sync). Only cloud changed: take it (pairing permitting). Only this device changed: upload it (pairing permitting). Both changed or no base (3.0.20, section 7): when both states go with this device's save the player chooses (`ASK`); when only one does, that one moves; when neither does, both stay. The "made" time (the eject time on the device that made it) is shown on the cards but decides nothing.
- *Taking a cloud state* (`AndroidLocalStates.install`): validate the container (`RetroArchCompression.requireSupportedContainer`), copy the current state to `filesDir/SaveCloud/states/replaced/<Core>/` (newest 2 kept: the undo; if there is a current state and that copy cannot be made, nothing is overwritten: `StateBackupRule.backUpOrAbort` throws, no undo is recorded, the engine reports an error; UNDO CLOUD STATE follows the same rule), stream the new one into place, read it back and compare the hash (put the old one back on mismatch), then leave a one-shot marker `Saves/<rom id>.<core>.cloud-state.once` (state hash + save hash) and lift `state-stale.once`.
- *Why the marker*: when the cloud save is restored, the existing launch code (correctly) sets the old local state aside (`state-stale.once`) because a restored save and an old state do not match. The marker tells `importBeforeLaunch` "this state came WITH this save" (PAIRED: resume it) or "a cloud state, but the save in use is another" (UNPAIRED: set it aside, boot from the save). If the import cannot read it, the state is set aside too (never fall back to an old private state that may not match the save).
- *Launch (3.0.18; replaced in 3.1.0-test13 by ST5 in turnkey-sync.md)*: no state transfer ever runs on the launch path unless the player chose USE CLOUD STATE. With "Wait for cloud check" on, the state check gets what is left of the same 2 s (one PROPFIND of the file and one small GET of the sidecar); a state that changed only in the cloud (a PULL by the decision table), pairing-matching and not declined, is offered. Off: a background look downloads it while you play into `SaveCloud/states/incoming/` (never put in place during play) and it is offered at the next launch.
- *Failed load*: the native side writes `Saves/<rom id>.<core>.resume-failed.once` when `retro_unserialize` refuses the state; the glue, which knows the launch used a cloud state, checks 4 s and 10 s in, toasts, and at the eject offers PUT IT BACK (doing it during play would be pointless: the eject writes a new state). The save is never touched by any of this.
- *Undo*: the row UNDO CLOUD STATE (game) on the options page puts the previous state back (the current one is backed up in turn), and the engine then marks that cloud state as declined and the restored state as "undone" so it is neither replaced again automatically nor uploaded as if it matched the current save.
- *Streaming*: `MiniHttp` buffered whole bodies (4 MiB cap). A new `StreamingTransport.executeStreaming` sends a request body from a file and writes a 200 response body to a stream, 64 KiB at a time, with a watchdog that closes the socket at the overall deadline (Java sockets have no write timeout). `WebDavApi` gained `getToFile` / `putFile` with buffered defaults (fakes) that `WebDavClient` overrides. Peak memory for a transfer is a few 64 KiB buffers; installing a state reads it once into memory to validate the container, as the existing import already does.
- *MANUAL mode*: every entry point takes `automatic: Boolean`; with `manualMode()` true, automatic calls (eject, launch, prefetch, after a library scan) do nothing and SYNC NOW still runs. `CloudUi` passes `manualMode = { !prefs.automatic }` (the same expression the saves engine uses, read on every call so a mode change applies at once); OFF needs no hook because `CloudStatesUi.enabled` requires `prefs.configured` (mode not OFF). `CloudStatesUi` also checks the mode before queueing an eject upload or an automatic sync, so nothing is even scheduled in MANUAL.
- *Status icon and SYNC NOW report*: state transfers run through `CloudStatusMachine.trackedPart` (SYNCING while running; errors in the `StateReport` give ERROR; a report with `notRun` changes nothing; a clean run never clears an ERROR left by the saves, so the icon cannot claim "in sync" while saves failed). On SYNC NOW the saves toast waits for the state sync and shows one message ("Cloud saves: ... Save states: uploaded N, downloaded M ..."), and the status line gets both summaries.

**Trade-offs.**
- The sidecar and the state are two files, not one atomic write. Readers detect a half-finished pair by the ETag in the sidecar and skip; the next upload repairs it.
- "Made" time is the device clock of the device that made the state; since 3.0.20 it is only shown (on the question's cards), never used to pick a winner.
- A state that the core refuses (different core build) is detected only after the launch, not before (RetroArch states carry no core version).
- Shared GBA saves (mGBA and gpSP sharing one save) are skipped, as for the saves launch check.

---

## 3. Deep technical

### 3.1 Files and entry points

| Where | What |
|---|---|
| `android/app/src/main/java/fyi/slot/konkr/saves/cloud/CloudStates.kt` | `StateLimits`, `StateLayout`, `StateMeta` (sidecar), `StateMarker` (launch marker), `StateDecide` (decision table), `LocalStates` (port), `StateIndex` (persisted TSV), `StateReport`, `StatePlan`, `StateOffer`, engine `CloudStates` |
| `.../saves/cloud/WebDavApi.kt` | `getToFile(path, dest, maxBytes)`, `putFile(path, src, condition)` (default methods, buffered) |
| `.../saves/cloud/MiniHttp.kt` | `StreamingTransport`, `MiniHttp.executeStreaming`, `readResponseStreaming` (shared `readHead`), watchdog |
| `.../saves/cloud/WebDavClient.kt` | streaming overrides of `getToFile` / `putFile`, `callStreaming` |
| `.../saves/cloud/android/CloudStatesUi.kt` | `CloudStatePrefs` (`syncStates`, default true, prefs file `slot-cloud`), `AndroidLocalStates` (SAF/private I/O, install, undo), `CloudStatesUi` (hooks, offer, failed-load check, undo, own executor `slot-cloud-states`) |
| `.../saves/cloud/android/CloudUi.kt` | `val states`, states after a Done save sync, first-sync plan line, options rows (toggle, undo) |
| `android/app/src/main/java/fyi/slot/konkr/RetroArchStorage.kt` | `importBeforeLaunch`: cloud-state marker verdicts |
| `android/app/src/main/java/fyi/slot/konkr/MainActivity.kt` | `drainPendingSaveFlush` exit hook (`payload.optBoolean("state")`), `loadGameFromSaf` launch hook (after `cloudUi.beforeLaunch`, shares its 2 s via `cloudCheckAt`) |
| `crates/slot-android/src/runtime.rs` | `save_sync_event_with_state`: `"state": true` in the exit event when `eject_save` and not in multiplayer |
| `crates/slot-android/src/game.rs` | `resume_failed_marker`, `note_resume_failed` on `retro_unserialize` failure at resume |
| `tools/save-server/save_server.py` | `DEFAULT_MAX_MB = 80` |

### 3.2 Server layout

```
slot-saves/_states/<Core>/<stem>.state.auto        RetroArch #RZIPv1# (or plain RASTATE) container, byte-identical to the device file
slot-saves/_states/<Core>/<stem>.state.auto.meta   sidecar (text, below), <= 4 KiB
```
Sidecar (`StateMeta.format`, strict parse; unknown keys are tolerated, missing or malformed required keys reject the whole sidecar):
```
slot-state-meta 1
sha256=<64 lowercase hex of the state file>
size=<bytes>
etag=<the state file's ETag as the server returned it after the PUT (or a stat)>
made=<epoch ms of the eject on the making device>
device=<safeDevice name>
app=<versionName>
core=<Core folder, e.g. mGBA>
save=<64 hex StatePairing hash of the save files at the eject (3.5a) | none>
```
Consistency rule (`CloudStates.remote`): trusted only if `meta.etag == stat.etag`, `meta.size == stat.size`, `meta.core == game.core`, and, when the ETag is the save server's `"sha256-<hex>"`, that hex equals `meta.sha256`. A download is accepted only if its streamed sha256 and size equal the sidecar's and its ETag (when sent) equals `meta.etag`.

Upload order: state `PUT` (`If-None-Match: *` new, `If-Match: <stat etag>` replace; 409 -> `MKCOL` the folder chain, retry once; 412 -> left for the next sync), then sidecar `PUT` (create-only or `If-Match` on the sidecar's ETag; one re-stat on 412). States use `withTimeouts(StateLimits.TRANSFER)` = connect 5 000 ms, read 30 000 ms, total 600 000 ms.

### 3.3 Decision table (`StateDecide.decide`)

Inputs: local `L` (sha, size, made, paired save or null), remote `R` (from a trusted sidecar; `remotePresent` with `R == null` means untrusted), base `B` (`StateIndex` `B` record), current save `S` (`StatePairing` hash of the save files, `none`, or null when any of them is unreadable). Top to bottom:

| Condition | Action |
|---|---|
| no L, no remote | NOTHING |
| remote present, sidecar untrusted | SKIP_REMOTE_UNKNOWN (3.3.0-test24: may become PUSH, section 9) |
| R.size or L.size > 64 MiB | SKIP_TOO_BIG |
| no L | PULL if R.save == S else SKIP_PAIRING |
| no remote | PUSH_NEW if L.save == S else SKIP_UNPAIRED_LOCAL |
| L.sha == R.sha | RECORD_BASE |
| L.sha == B | PULL / SKIP_PAIRING |
| R.sha == B | PUSH / SKIP_UNPAIRED_LOCAL |
| both differ from B (or no B), L.save == S and R.save == S | ASK (3.0.20: the player chooses; never by time) |
| both differ, only L.save == S | PUSH (the cloud's kept as `.a-<sha24>` first) |
| both differ, only R.save == S, L.save known | PULL |
| only R.save == S, L.save unknown | ASK (review H2: a state nothing is known about is not replaced unseen) |
| else | UNDECIDED (neither goes with this save; both kept) |

After the table: a PULL of a sha the player declined (offer declined, or undone) becomes NOTHING. `S == null` (save unreadable) never pulls or pushes.

Local pairing (`CloudStates.side`): only the `P` record (state sha -> save sha, made), written at an eject or sleep (`noteEject`) or by an install. Without a record, or with the record `undone` (UNDO CLOUD STATE, RESTORE AUTOSAVE), the pairing is unknown (null): the state is never uploaded, and never replaced without asking (3.4b in [turnkey-sync.md](turnkey-sync.md)). Until the turnkey review (H2) it was inferred from the file times (`LocalStates.stateMatchesSave`); that rule now only decides whether a newer cloud save asks first (ST4) and whether a picture is shown.

### 3.4 Index (`filesDir/SaveCloud/states/index.tsv`)

Header `#slot-cloud-states 1<TAB><url|user>`; another account's file loads empty (a server or user change starts over, like the saves' bases). Records: `B core stem baseSha remoteEtag`, `P core stem stateSha save madeMs`, `H core stem size mtime sha` (local hash cache: a state is re-hashed only when its size or mtime changes), `D core stem sha` (declined). Atomic temp-file rename.

Other private files: `SaveCloud/states/tmp/` (transfers, deleted after use), `SaveCloud/states/incoming/<Core>/<stem>.state.auto(.meta)` (downloaded during play, offered at the next launch), `SaveCloud/states/replaced/<Core>/<stem>.<ms>-<why>.state.auto` (undo; newest 2 per game), `SaveCloud/states/replacing/` (a replacement under way, 3.4b in turnkey-sync.md), `SaveCloud/states/undo.tsv` (the last install: game and backup path).

### 3.5 Launch marker and `importBeforeLaunch`

`Saves/<rom id>.<core key>.cloud-state.once`: `slot-cloud-state 1\n<state sha>\n<pairing hash | none>\n`. `StateMarker.verdict(marker, sha(folder state), pairing hash of the save files in use)`; the save files in use are the SRAM chosen below plus, for cores with extra files, the private copy of each extra (or the folder's when there is no private copy yet or Restore/Import adopted it, the same rule as the extras bring-in); any read failure gives `StatePairing.UNREADABLE`, which is always UNPAIRED:
- In the USE_FOLDER branch (a restored or adopted cloud save, or the player chose the folder save): PAIRED skips the `state-stale.once` that would otherwise set the state aside.
- Adopt with no save folder (`saveTree == null`): PAIRED skips `markStateStale`.
- After the action is known, with the save in use = slot.'s own copy when KEEP_SLOT_SAVE (or no folder save), else the folder save: UNPAIRED -> `markStateStale` (boot from the save).
- If staging the import fails and the marker matched the state (PAIRED or UNPAIRED) -> `markStateStale`.
- The marker is deleted at both ends of `importBeforeLaunch` (one launch only; it is also harmless if left, because it names exact hashes).
`install` also deletes `state-stale.once` (the guard described the replaced state) and any old `resume-failed.once`. The private folder print (`FolderSync/...seen`) is deliberately **not** updated for a cloud state, so the import treats it like a state written by RetroArch on another device (this also lifts a `state-export-protected` guard through the existing "folder state newer" path).

Native order on resume (unchanged): external decoded import first, then the private state; `retro_unserialize` failure -> `eprintln` + `note_resume_failed` (`Saves/<id>.<core key>.resume-failed.once`, first 200 chars of the error), the game runs from its battery save as before.

### 3.5a Pairing hash (`StatePairing`, review fix)

The state's `save=` value, the index's `P` pairs, the marker and every comparison use one hash over **all** save files the core keeps, because cores with extra save files keep progress outside the `.srm` (Geolith `.nv` NVRAM and `.mcr` memory card, Beetle NeoPop `.flash`, RACE `.ngf`; `SaveKinds.extraSaveExts`). Before this fix only `.srm` was hashed, so on those cores every state paired as `none` on every device and a resumed foreign state could roll the NVRAM/flash back at the next eject.

- Cores with only `.srm`: `sha256(<stem>.srm)`, byte for byte the earlier value (sidecars, `P` records and markers written before still match); no or empty `.srm`: `none`.
- Cores with extras: `sha256` of the UTF-8 text `slot-save-set 1\n` followed by one `<ext>=<sha256 of the file | none>\n` line for `srm` and each extra, sorted by extension (`flash,srm`; `mcr,nv,srm`; `ngf,srm`). All absent or empty: `none`. (Such a core's hash is therefore never the bare `.srm` sha.)
- Nestopia (3.3.0): with a Disk System `.sav` as above (`sav`, `srm`); without one the bare `.srm` value, so the states of its cartridges still match.
- `.rtc` never counts (wall-clock data rewritten on every run; it would stop any state from pairing on another device).
- Unreadable (a stat or read that fails, a file over 2 MiB): `StatePairing.saveSha` returns null (engine: no pull, no push, no offer, no learned pair), and the launch uses `UNREADABLE` (verdict UNPAIRED: the state is set aside, the game boots from its save).
- Where: `StatePairing` in `CloudStates.kt` (pure, tested), `AndroidLocalStates.saveSha` / `stateMatchesSave` (`CloudStatesUi.kt`, from the save location), `RetroArchStorage.importBeforeLaunch` `cloudState()` (from the save in use and the extras the launch will use).
- Tests: `pairingHashKeepsTheOldSrmValueAndCoversEveryExtraSaveFile` (formula, order, `.rtc`, unchanged `.srm`-only value, unreadable, marker verdicts), `aGeolithStateIsOnlyTakenWithTheSameNvramAndMemoryCard` (another NVRAM: skipped and not offered; an unreadable file: skipped; the same files: taken).
- Limit: the device side hashes the extras in the save location (the folder when one is set); the private copy is the live one at launch. They agree after an eject (export writes both) and after a cloud restore (adopted); if they ever differ, the launch check says UNPAIRED and the state is set aside, never resumed.

### 3.6 Entry points and threads

| Call | Thread | Automatic? | Network |
|---|---|---|---|
| `CloudStatesUi.onGameExited(uri, coreKey, state)` -> `pushAfterExit` | game loader -> `slot-cloud-states` | yes | stat + sidecar GET, state PUT (streamed), sidecar PUT |
| `CloudUi.syncAll` Done -> `afterSavesSync` -> `syncAll(library, automatic = !interactive)` | `slot-cloud-states` | after a scan: yes; SYNC NOW: no | per game: stat + sidecar, transfers as decided (3.3.0-test24: idle games are judged from the folder listing, section 9) |
| `beforeLaunch(..., cloudCheckAt)` -> `launchCheck` | game loader | yes | only with Wait on and time left of the 2 s: stat + sidecar |
| offer accepted -> `acceptOffer` | game loader | (player's choice) | GET (streamed) if not already downloaded |
| `prefetch` (Wait off) | `slot-cloud-states` | yes | stat + sidecar, GET into `incoming/` |
| first-sync plan -> `plan` | saves network thread | n/a | one PROPFIND depth 1 per core folder |

Nothing is put in place while a game runs (`isPlaying`, checked on the game loader right before writing), except the explicit launch offer.

### 3.7 Tests

- `android/app/src/test/java/fyi/slot/konkr/saves/cloud/CloudStatesTest.kt` (37 tests after the safeguards and review fixes): the decision table, size caps, naming and the saves engine ignoring `_states`, sidecar round trip and rejects, marker verdicts, exit upload (create-only, transfer timeouts, no DELETE/MOVE), no upload without a state, replace with `If-Match` and no `_versions`, device A -> device B hand-over with the local backup and marker, a state for another save never taken, a newer local state never replaced, inconsistent sidecar skipped, mismatching download dropped, MANUAL mode, nothing before the first save sync or when off, unknown pairing not uploaded, download during play offered at next launch, launch check never GETs the state and respects the deadline, declined not offered again, failed install keeps the local state, undo neither re-pulled nor uploaded, raced upload left alone, account-scoped index, first-sync plan counts, MiniHttp/WebDavClient streaming 6 MiB both ways and the cap, streaming reader (chunked, error bodies, cap), WebDavApi has no delete/move.
- The review fixes added: the pairing hash over all save files and the Geolith hand-over (3.5a), and no replace without a backup of the current state (`noBackupOfTheCurrentStateMeansNothingIsReplaced`).
- Local run (pure Kotlin, all saves tests, 3.0.18 with the review fixes): 441 tests, the only failures are the 2 pre-existing `ImportPlanTest` ones (the local `Systems.kt` stub). (At the first states commit it was 373.)
- Rust: `RUSTFLAGS="-L /tmp/egllib" cargo +stable test -p slot-android --offline --features runtime-tests --lib`: 604 passed, 0 failed (new: `runtime::cloud_state_event_tests` x2, `game::resume_failed_tests`).
- Server: `python3 -I tools/save-server/test_save_server.py`: 26 OK (new: default cap fits 64 MiB, 9 MiB state PUT/GET round trip with `If-None-Match` / `If-Match`).

### 3.8 Known limits and dead ends

- Not verified on device; the Android glue is CI-compiled only.
- RetroArch states carry no core version; a refused state is found only at resume (toast + PUT IT BACK at the eject).
- Since 3.0.20 device clocks decide nothing for states (both changed asks); 3.0.19 devices still decide by time, so update every device.
- Two files per state on the server (not atomic): handled by the sidecar's ETag.
- The `.state.auto.png` thumbnail is not synced. Manual slots (`.state`, `.state1`-`.state9`, Polaroids) are, from 3.0.19 (section 5).
- Shared GBA saves are skipped.
- Considered and dropped: putting the metadata in the file name (no atomic rename on WebDAV without MOVE, which the client never uses); `_versions/` for states (size, and the save is the source of truth); a launch-time download inside the 2 s (states can be MBs: offered instead); auto-restoring the previous state on a failed load during play (the eject would overwrite it, so it is offered at the eject).

---

## 4. Safeguards (3.0.18, G1-G5 for states)

The safeguards in `docs/cloud-saves.md` section 6 also cover states. **Plain:** a state under 1 KiB never replaces a bigger one; an uploaded state is checked on the server before other devices are told about it; a state changed on both sides is never decided by time (3.0.18: left alone with a bad clock; since 3.0.20 it is asked about when both go with this device's save, clock or not, section 7); a game whose cloud sync is PAUSED (Save Backups) moves no state at all. **Engineer:** the checks are cheap by design: states can be 64 MiB, so the upload is verified by one PROPFIND (size, ETag, sha in the ETag) and a read-back of the small sidecar, never by downloading the state. **Deep:** `StateDecide.decide(..., clockSkewed)` (3.0.18: both changed -> `UNDECIDED`; 3.0.20: the parameter is unused, both changed and both paired -> `ASK`), `StateAction.SKIP_SMALLER` via `ShrinkGuard.stateShrinks` (`STATE_TINY_BYTES` = 1024), `CloudStates(isPaused, clockSkewed)` (paused: `syncAll` lists in `StateReport.paused`, `pushAfterExit` notRun, `launchCheck` null, `prefetch` no-op), `push`: `stat` + `UploadCheck.stateProblem` before `putMeta`, then a GET of the sidecar compared with `StateMeta.parse`; no sidecar and no base on any failure. Tests in `CloudStatesTest` (`g1g4DecisionTableAdditions`, `g5APausedGameMovesNoStateAnywhere`, `g3AStateUploadIsCheckedByPropfind...`, `g4ASkewedClockLeavesBothChangedStatesAlone`).

## 5. Manual save states (Polaroids), slot AJ 3.0.19

**Changed in 3.3.0: a state now keeps its slot on every device. See section 8, which wins over this section.**

### 5.1 Plain language

The save states you take yourself now follow you between devices: every one is uploaded, and the newest 10 per game are copied to your other devices. Take one on the phone, press SYNC NOW (or just play and quit in AUTOMATIC mode), and it shows up on the handheld the next time you start that game, with its picture, as a new Polaroid. Nothing is ever deleted from the server, and a state you delete on a device does not come back to it. States only arrive between games (never while one is running), only for the same ROM (a hack or another region with the same file name is left alone), and never when taking one would push out a state this device has not uploaded yet. Loading a state from another device rolls the game back to that moment, and when you quit, that moment's save replaces the current one (the save server keeps the old save: RESTORE PREVIOUS). Same rules as before for the mode: MANUAL moves them only on SYNC NOW, OFF does nothing, and a game with cloud sync paused is skipped.

### 5.2 Engineer level

Slot numbers are a per-device accident (a new state takes the first free slot), so "slot 3" on one device means nothing on another. Instead each state is stored as an immutable, content-addressed object: the file name carries the first 24 hex digits of its SHA-256, like a git object or a Docker layer. Two devices that hold the same bytes agree on the name without talking, and writing it is create-only (If-None-Match), so there are no conflicts and no need for DELETE or MOVE, which the client never uses. The sync is a set union: look at what this device has and what the server has, keep the newest 10 of the union, upload the ones only here, download the ones only there. To make a local delete stick, the device keeps a short per-game list of contents it has already seen on both sides; a known content that is missing locally is "forgotten", never re-downloaded. A download goes into a RetroArch manual slot file (a free slot, or the slot of the oldest state that is unchanged since it was imported and is already on the server); the unchanged launch import then turns it into a Polaroid, so no native code changed. A pulled state is stamped with the time it was taken (from the sidecar, never later than the server's clock) wherever the store lets the app set a file time (slot.'s private States/ folder; a chosen SAF folder keeps the write time), so a pull does not jump to the top of the Polaroids.

### 5.3 Deep technical

- **Server layout**, beside the 3.0.18 files in `slot-saves/_states/<Core>/`: `<stem>.m-<sha256[0..24]>.state` (the RetroArch slot file bytes as they are, rzip/RASTATE), `<same>.state.meta` (a `StateMeta`: sha256, size, etag, made = the slot file's mtime, device, app, core, `save` = pairing hash, informational only) and `<same>.state.png` (the slot picture, at most 512 KiB, best effort). All PUTs are create-only; a 412 on the state is treated as "already there" and verified by stat (`UploadCheck.stateProblem`); the sidecar is written last and read back. Only objects with a sidecar whose etag, size, core and sha match are considered (a half-written upload is ignored until its sidecar exists).
- **Code:** `CloudStateSlots.kt` (`ManualLimits`, `ManualLayout`, `ManualItem`, `ManualPlan`, `ManualDecide.plan`, `LocalManualStates`, `ManualSlotPick`), `CloudStateSlotSync.kt` (`ManualStateSync`: one PROPFIND per core per run, hash cache by size+mtime, push, pull), `CloudStates.kt` (index `M\tcore\tstem\tsha\twhen` records, `StateReport.manualPushed/manualPulled`, `syncAll` and `pushAfterExit` call `syncManual` under the same lock and gate), `cloud/android/CloudManualStatesUi.kt` (`AndroidLocalManualStates`: lists/reads/writes the slot files in the SAF states folder or `filesDir/States/<core>/`, reads `filesDir/Saves/ManualLinks/<romId>.<core>.links` with `ManualStateLinks` to decide which slot may be replaced).
- **Plan (`ManualDecide.plan`):** union ordered by made desc then sha; wanted = newest 10; push = EVERY local state not on the server (not only the window), newest first, while the game's server total + size + 256 KiB stays within 64 MiB (else reported, nothing uploaded); pull = remote, wanted, not local, not in `known`; `both` are added to `known`. Local states outside the newest 10 are uploaded and counted in `outsideWindow` (reported: kept on the server, not copied to other devices). Over-size (more than 64 MiB) states are skipped and reported.
- **Ring guard (`ManualDecide.pullEvictsUnsent`, review fix):** slot.'s Polaroid ring holds 10 per game, so importing `n` pulled states evicts the `local + n - 10` oldest local ones. After the uploads of the same run, if any of those is neither on the server nor in `known`, the pull is not done and reported as "waiting (... a state not on the server yet would be pushed out)".
- **ROM identity (`RomIdentity`, `StateMeta.rom`, review fixes):** `rom=` = sha256 of `"slot-rom 2|full|<size>|"` + the ROM's bytes, or `"slot-rom 2|sampled|<size>|"` + samples for a CHD above 64 MiB. Files up to 64 MiB are hashed in FULL, so a same-size patch anywhere changes the identity. CHD images above 64 MiB use the first and last 256 KiB plus 16 chunks of 64 KiB across the middle (a CHD header carries the content checksums). Any OTHER image above 64 MiB (ISO, PBP, bin...) has NO identity: a sample cannot tell two same-size patches apart. `.cue`, `.m3u` and `.gdi` descriptors have none either (their text says nothing about the data tracks). A game with no identity, an unreadable or changing ROM, or a hash stopped by CANCEL/the time cap (nothing is cached then) never pulls manual states; it still pushes. The hash runs on the network thread of the run (never the game loader) and checks the run's token every 64 KiB. It is cached persistently (`RomIdentityCache`, `filesDir/SaveCloud/states/rom-identity.tsv`) by URI + size + mtime; when the provider gives no mtime the key is the size plus a fingerprint of the first and last 64 KiB, so the file is not rehashed every sync; the fingerprint also covers 16 x 4 KiB spread across the file (a change elsewhere in a same-size ROM with no mtime is still not noticed: known limit). A server state is pulled only when its `rom` equals this device's identity; a missing or `none` value never pulls. ROMs whose provider gives no mtime are hashed in full once per app session (the identity is cached in memory only for them, never written to `rom-identity.tsv`). The `N` records are keyed by the save stem: a Clean Up rename clears the records of the old hashed stem (`forgetKey`), so a `rom=none` sidecar uploaded under a hashed stem is simply never completed or pulled once the game has its plain name (take a new state). Sidecars written by earlier 3.0.19 test builds carry the old `slot-rom 1|` identity: they never match and never pull (take a new state). A sidecar with `rom=none` is completed only by the install that wrote it: when this install uploads a sidecar without an identity it records the content's sha in the state index (`N` lines, `StateIndex.addNoRom`), and only those shas are completed later (the device name is NOT trusted: two phones of one model share `Build.MODEL`), by a conditional replace (If-Match) of the sidecar only (`completeSidecar`); a 412 means someone else wrote it and it is left alone. The core must match too (`readMeta`).
- **Times (review fix):** a remote `made` later than the server's clock (device clock + `CloudSync.clockSkewMs`) is clamped to it; when `clockSkewed()` is true the remote times are treated as unknown (0), uploads are written with made = this device's file time plus the measured skew (0 only when the skew is unknown), and nothing is pulled (reported "this device's clock is off"). A local file time later than the server's clock is clamped on upload.
- **Upload check (review fix):** before a slot is uploaded `LocalManualStates.isUsable` runs the same `RetroArchCompression.decode` the install and the launch import use; a truncated or damaged slot is reported and never reaches the server.
- **Slot pick (`ManualSlotPick.pick`):** first free of `.state`, `.state1`..`.state9`; else the oldest link stamp whose slot is unchanged since the link AND whose content is in `known`; else null (reported "no free slot", nothing overwritten). A slot without a link (not imported yet) is never replaced.
- **Pairing:** a pull is not gated on the save (unlike the eject state), because loading a Polaroid is an explicit action; `save=` in the sidecar is informational. Neo Geo (Geolith `.nv`/`.mcr`) and NGP flash data are not inside a state, so a foreign Polaroid can sit with different NVRAM or card contents.
- **When it runs:** SYNC NOW, after the library scan in AUTOMATIC, and after an eject (also when the eject wrote no resume state). Never during play: pulls are reported as "waiting" and happen at the next sync. MANUAL mode: only SYNC NOW.
- **Limits and open points:** server objects accumulate (the client never deletes); prune `_states/<Core>/` by hand. Per-game cap 64 MiB means about 10 states of up to ~6 MiB each beside the eject state; PSX-sized states may hit it and are then reported, not dropped silently. Process death: pause runs `nativeSuspend` (2 s latch), so sleeping or backgrounding saves SRAM and the resume state; a hard kill without `onPause` does not. Android glue not compiled here: CI only.
- **Tests:** `CloudManualStatesTest` (layout names, plan, known/forgotten, cap, slot pick, index round trip, ring eviction guard, local states outside the window, pull stamping, future/skewed times, same stem with another ROM, old sidecars without identity, truncated slot, `StateIndex.forget`, push create-only with sidecar and picture and no DELETE/MOVE, second-device pull, no resurrection after local delete, no free slot, install failure, tampered object, missing sidecar, MANUAL gate and playing, eject without a resume state, over-cap message).


## 6. slot AJ 3.0.20: states wait for a clean save, kept cloud states, local autosave backups

### 6.1 Plain language
- The resume state is uploaded only when its save is in a clean state: not while the save has a question in CHOOSE SAVES, not after the game started without its synced save or without a cloud check (until the save synced cleanly), and not when the save looks blank. It waits for the save upload of the same eject first. A held state stays on this device and goes up at a later sync.
- Before a resume state replaces the one on the server (a one-sided change, or the player's KEEP THIS DEVICE), the server's is kept next to it under a name that is never overwritten (`<game>.a-<code>.state`), so it can be recovered by hand (or pruned with `tools/save-server/prune_versions.py --states`).
- **RESTORE AUTOSAVE:** slot. keeps the last 3 automatic resume states of every game on this device: the one a game starts from (copied right after the launch, so the eject cannot overwrite it unseen), and the one replaced by a cloud state or an undo. Save Backups (in-game menu) > RESTORE AUTOSAVE lists them with time, where they came from (LOCAL / CLOUD), why they were kept and their size; choosing one puts it back (the current one is kept first). An identical autosave is not kept twice. These backups stay on this device: they are not synced or exported. Save and Eject first to restore one.

### 6.2 Engineer level
The eject state and the save are uploaded by two independent workers after an eject. 3.0.19 let the state go up even when the save upload had turned into a question, so the cloud could end up with a state that belongs to a save the cloud does not have. Now the state worker asks the saves engine for a "hold" reason first (and waits for that game's save upload to finish). The decision rule changed too (section 7: both changed asks instead of taking the newer one; a tiny state still never replaces a real one), and the loser on the server is no longer lost: a server-side copy, named by the content hash so it is immutable and idempotent, is made before the overwrite. The autosave backups are a plain rolling buffer of 3 per game in private storage, with a small metadata file per slot; a backup is skipped when its size and mtime (then its hash) match the newest one, so the cost at launch is one stat in the common case.

**Decision E(iii) (unchecked launch):** an eject state that differs from the cloud's never becomes current after an unchecked launch while the save is unclean: a launch that skipped or failed its check marks the game stale, a game that started without its synced save is marked fresh, and either mark holds the eject state's upload. The marks clear only when the save syncs cleanly (or the player decides), and only then does the state follow. This is the smallest rule that reuses the saves engine's own knowledge instead of a second per-state mark.

### 6.3 Deep technical
- `CloudStates(saveHold = { game -> CloudSync.stateHold(game) })`: checked for `StateAction.PUSH` / `PUSH_NEW` only; manual states (create-only content objects that never replace anything) are not held. `stateHold`: waits up to 60 s while `exitQueued[core TAB stem] > 0` (or until the run is cancelled), then returns a reason for a pending conflict, a FRESH_START or stale mark, or a blank-looking local `.srm`; null otherwise.
- Kept state: `StateLayout.kept(core, stem, sha) = slot-saves/_states/<Core>/<stem>.a-<sha24>.state` (sha of the replaced state from its sidecar) and `+ .meta`, made by `COPY Overwrite: F` (412 = already kept) before the `If-Match` PUT; verified by one PROPFIND (size equals the sidecar's, sha ETag when present). Matches neither `StateLayout.stemOf` nor `ManualLayout.shaPrefixOf`, so no device lists it as a live or manual state.
- `AutosaveBackups(root = filesDir/States/_autosave-backups)`: `<core>/<stem>.<1..3>.state.auto`, `.meta` (`slot-autosave 1`, made, origin local/cloud, why, sha256, size, srcSize, srcMtime), `.png` when the state had a picture (`<stem>.state.auto.png` beside it). `backUp` skips on equal size+mtime of the newest backup's source, else copies to a temp file and skips on an equal sha; otherwise the free or oldest slot is replaced (meta removed first, state and picture renamed in, meta written last), so a cut leaves a slot that is not listed. A backup whose size differs from its meta is not listed. `restore` copies and verifies the backup, keeps the current autosave (abort when that fails), then writes it through `AndroidLocalStates.write` and removes the cloud-state marker.
- Hooks: `CloudStatesUi.beforeLaunch` queues `keepAutosave(game, "launch")` on the game loader (runs right after the launch task, with or without cloud sync); `AndroidLocalStates.install` (`before-cloud`) and `undo` (`before-undo`) call it before replacing; RESTORE AUTOSAVE uses `before-restore`. UI: `SaveBackupsCloud.autosaveCount/openAutosaves` (SaveUi Save Backups home) -> `CloudStatesUi.openAutosaves`.
- Tests: `AutosaveBackupsTest` (rotation of 3 without touching other files, identical skip by mtime and by content, picture/origin/why, restore keeps the current one first and aborts without it, damaged copy not listed), `CloudStatesTest` (kept copy, hold).

### 6.4 Pictures on the server (3.0.20 stage 2)
After an eject state upload, its picture (`<stem>.state.auto.png`, max 512 KiB) goes up create-only as `_states/<Core>/<stem>.p-<state sha24>.png`: immutable, named by the state it belongs to, so it can never show another moment. Used by the CHOOSE A SAVE card of the cloud copy (only when the cloud eject state's `save=` equals the cloud save's sha) and by CLOUD COPIES. Not read by the sync itself; prune by hand if ever needed.

## 7. The eject state asks when both changed (slot AJ 3.0.20, S-ASK)

### 7.1 Plain language
When the resume state on this device AND the one in the cloud both changed since this device last synced it (for example you played on the Odin and on the KPA, both with the same save), slot. no longer takes the newer one by itself: it asks in Cloud Saves > CHOOSE SAVES ("CHOOSE A SAVE STATE"), with a card for each state (its picture, when it was made, its size and which device made it). KEEP CLOUD puts the cloud's state on this device (this device's is kept in the autosave backups); KEEP THIS DEVICE uploads this device's (the cloud's is kept on the server as `<game>.a-<code>.state`); LATER leaves both as they are and you keep playing from this device's. While the question is open the state is neither uploaded nor downloaded, and the launch never offers the cloud state over it. If the save of the game also has a question, that one comes first; the state question appears once the save is settled, so a device never ends up with one device's save and the other's state. Manual save states (Polaroids) are not affected. Devices still on 3.0.19 keep the old newest-wins behaviour, so update all of them.

### 7.2 Engineer level
The eject state uses the same three-way merge idea as the saves: the base is the content this device last uploaded or downloaded (`StateIndex` base). One side changed: that change moves (push or pull) as before. Both changed (or never synced and different): instead of comparing times, `StateDecide` looks at the pairing: if BOTH states were taken with the save this device has, that is a real conflict and becomes a question (`StateAction.ASK`); if only one of them goes with the current save, that one is the consistent pair and moves; if neither does, both stay. Questions are stored in the index file (they survive a restart) and are re-derived each sync: a question that no longer applies (one side moved on, or both now hold the same content) is closed by itself. The state question waits behind the save's own question through the existing hold (the save is answered first; then the next sync looks at the state again), which keeps save and state paired without a second, combined dialog.

### 7.3 Deep technical
- `StateAction.ASK`; `StateDecide.decideTimes` after the one-sided rules: `localPaired && remotePaired -> ASK`, `localPaired -> PUSH`, `remotePaired -> PULL` (same guards: SKIP_SMALLER), else `UNDECIDED` ("neither state goes with this device's save"). Times and the clock skew no longer decide anything for states.
- `StateIndex.Question(core, stem, localSha, localSize, localMadeMs, remoteSha, remoteEtag, remoteSize, remoteMadeMs, remoteDevice)`, persisted as `Q` lines (12 tab fields), dropped by `forget`. `CloudStates.syncOne`: RECORD_BASE / PUSH / PUSH_NEW / PULL / NOTHING / UNDECIDED close the game's question (a transient skip such as a sidecar being rewritten leaves it, L3); ASK asks `saveHold` first (a held save CLOSES an open question and records none: "state question waits: ..."; it is asked again once the save is clean, M3), else records it and adds the game to `StateReport.asked`. `prefetch` (pull only) never touches questions; `launchCheck`'s offer needs PULL, so no offer while a question is open.
- `CloudStates.resolveQuestion(game, q, keepCloud)`: under the state lock, re-reads both sides and re-decides; anything other than the same ASK with the same two shas closes the question (`Stale`). KEEP CLOUD = `download` + `install` (the install keeps this device's state in the autosave backups, `before-cloud`, and the undo backup). KEEP THIS DEVICE = `push` (the cloud's state is copied create-only to `.a-<sha24>` first, then If-Match). Done closes the question.
- Glue: `CloudStatesUi.questionCount/stateQuestions/resolveStateQuestion`; `CloudUi` adds the count to CHOOSE SAVES and the status bar (`pendingCount`), runs the state questions after the save questions (`stateQuestionsStart` / `stateFlow`, cards with the device's paired autosave picture and the cloud's `.p-<sha24>.png`), answers inside a run (Clean Up gate, SYNC TIMEOUT, CANCEL SYNC; refused while Clean Up works or a game runs). A background eject or sync gives one toast per NEW question (`StateIndex.setQuestion` returns true only for a new question or a new pair of shas; an open one is counted in `StateReport.open`, never toasted again).
- Review fixes: a cloud state the player already turned down (launch offer, or KEEP THIS DEVICE, which now records it as declined) is never asked about again: this device's goes up (with the hold and S2 checks); both answers clear a downloaded-but-not-installed copy from `incoming/`; an answer is refused while the save is held (and a hold closes an open question until the save is clean); the answer re-checks the save before it uploads; only RECORD_BASE / PUSH / PUSH_NEW / PULL / NOTHING / UNDECIDED close a question (a sidecar being rewritten leaves it); the count is what CHOOSE SAVES can list (none while Sync save states is off; questions of games no longer in the library are closed); LATER moves on to the next question; a tapped card asks once more.
- A 3.0.19 build that opens the index ignores the `Q` lines and drops them at its next write; 3.0.20 re-derives every question at the next sync, so nothing is lost but the question may reappear.
- Modes: AUTOMATIC (eject, background, SYNC NOW), SYNC THIS GAME and CLOUD COPIES as before; MANUAL moves states only on SYNC NOW, and answers work in any mode.
- Tests (`CloudStatesTest`): decision table, sa1 (Odin/KPA both changed: asks, persisted across a reopen, no upload or pull while open, no launch offer, prefetch does nothing), sa2 (KEEP THIS DEVICE uploads, cloud's kept as `.a-`), sa3 (KEEP CLOUD installs, this device's in the backups, quiet afterwards), sa4 (a stale question closes; a one-sided change does not ask), sa5 (the question waits while the save is held), plus the updated no-base cases.
- Mixed fleet: 3.0.19 devices still decide both-changed eject states by time; update every device.

- Notes (second review): each NEW eject while a question is still unanswered changes this device's sha, so the question is new and toasts again (one toast per eject, by design). `StateReport.open` (questions already open and unchanged) is diagnostic and used by tests; the page shows the total count. An answer checks the save hold before the state lock, after it, after a KEEP CLOUD download and right before the upload, and re-reads the save before writing (N2). A declined cloud state that comes back as a question goes up from this device only through the same tiny-state guard (N1). A question that can no longer be stored closes the old one (N5).

## 8. One slot, one state on every device (3.3.0)

Not tried on a device. This replaces the "set union" rule of section 5 for devices on 3.3.0.

### 8.1 Plain language

Each of your ten Polaroid slots now means the same on every device. Overwrite a state on one device and the same slot
follows on the others. The state it replaced stays on your server.

- A state here is only replaced when you have not changed it **and** it is safe on the server.
- If the same slot changed on two devices, slot. asks in **Cloud Saves > Choose Saves**, with both pictures:
  **Keep Cloud**, **Keep This Device**, **Keep Both** (only when a slot is free on both sides) or **Later**. Both stay
  until you choose.
- Deleting a state on one device leaves it on the others.
- **Cloud Copies** (from Save Backups) shows what is in each slot and its earlier states; the rest are listed as
  **Other State**. Putting one back asks which slot it goes into. A slot that can't be replaced says why.

Update every device. A 3.2.0 device still syncs, but it does not know the slots: what it uploads shows as Other State
until an updated device places it.

### 8.2 Engineer level

The states themselves stay immutable, content-addressed objects (section 5). New is one small file per game that says
which object each slot holds, now and before. Think of a branch ref with a reflog over git objects.

Sync is a **three-way merge per slot**: what this device has, what it last synced (the base) and what the table says.
One side changed: that side wins. Both changed: ask. The table is updated with compare-and-swap (HTTP `If-Match`), so
two devices cannot both overwrite it.

Android's folder access can neither rename nor replace a file in one step. So moving or replacing a slot file first
copies the contents to private storage with a note of what was where (a **write-ahead journal**). After a crash, a
complete change gets its bookkeeping finished and an incomplete one is put back.

Trade-off: history is kept on the server and never deleted, so the 64 MiB per game fills faster. A full share stops
uploads, and a slot whose new state is not uploaded is not replaced anywhere.

### 8.3 Deep technical

**Table** `slot-saves/_states/<Core>/<stem>.slots`: header `slot-state-slots 1`, lines `slot, sha24, made, device,
set-at` (tabs, times in epoch ms), at most 10 entries per slot, 32 KiB read cap. Parsing is strict; a table that
can't be read allows uploads only. A cut exactly at the end of a line is not detectable.

**Code** (`saves/cloud/`): `CloudStateSlots.kt` (`SlotTable`, `SlotDecide.decide(local, base, head)`,
`SlotSync.plan`), `CloudStateSlotSync.kt` (`ManualStateSync.Run`, `SlotMover`), `CloudStates.kt` (`slotQuestions`,
`answerSlot`, `slotTargets`, `slotTable`), `CloudCopies.kt` (`bySlot`, `cut`), `CloudPages.kt`, `android/CloudUi.kt`,
`android/CloudStatesUi.kt`, `android/CloudManualStatesUi.kt`.

**Order of a run:** recover the journal and list > hash > ROM id > sidecars > table > plan > uploads > list again >
plan again > write the table (`If-None-Match: *` or `If-Match`; on 412 read and plan again, once) > moves > bases >
pulls. A stop anywhere is picked up by the next plan.

**Index lines** (`SaveCloud/states/index.tsv`): `X core stem slot sha` (base of a slot), `Y core stem folder
table-etag` (what was last looked at), `E core stem sha` (a state deleted here, 60 per game). 3.2.0 skips all three.
Sidecars of 3.3.0 carry `slot=`. Bases are dropped when the save name, the account or the states folder changes.

**Journal:** `files/SaveCloud/states/slot-changes/<sha24 of core+stem>-<folder>/` with `<sha>.state`, `<sha>.png` and
`journal` (`slot-journal 1`).

**The rule that is never bent:** a slot is replaced only when it is unchanged since its Polaroid was linked and its
content is on the server now. It is checked in the plan, with a stat after the download, and by hashing the real file
right before the write. An answer from the player does not get past it.

**Other rules.** After 3.2.0 two devices often hold the same states in another order; when both contents are on the
server and unchanged the plan swaps the slots. A deleted state does not return to an empty slot by itself; a slot in
use still follows its head. A head from another ROM is never taken. A states folder that can't be opened skips the
game. Slot questions are held in memory and found again by the next run.

**Known limits.** A launch between a stop and the next sync may add a second Polaroid of a state. A replaced state
keeps its old Polaroid without a RetroArch slot, and the ring may later drop its oldest one (only when it is on the
server). It cannot be told apart from a deletion when a state was replaced under 3.2.0, or an old state of a slot is
put back into that same slot while it is empty: the slot then stays empty. The Android folder code is compile-checked
only.

**Dead ends.** Recording bases before the moves put a wrong base on a slot after a stop (found by the random test).
Treating "known here, in no slot" as always deleted stopped a restored copy from reaching other devices.

**Tests:** `CloudStateSlotsTest`, `CloudStateSlotSyncTest` (every cut point of a move, swap and replace; random runs
of three devices), `CloudManualStatesTest`, `ManualStateLinksTest`, `tools/save-server/test_prune_versions.py`.
Build notes: [round-b-spec/changes/B1.md](round-b-spec/changes/B1.md), [B2.md](round-b-spec/changes/B2.md),
[B3.md](round-b-spec/changes/B3.md).

## 9. Fewer requests, and states that were never finished (3.3.0-test24)

Not tried on a device. No time was measured.

### 9.1 Plain language

**A shorter conversation with the server.** To sync save states, slot. asked the server about your games one at a
time, even when nothing had changed. It now reads each folder's list once and only asks about a game when there may be
something to do. You should notice the cloud icon busy for less time, but that has not been timed.

**One sync after several changes.** Deleting three games in a row used to start a sync for each. slot. now waits until
you stop (5 seconds, at most 20) and syncs once.

**A half-finished upload.** If a device sends a save state and stops before it finishes (battery, lost network), the
other devices did not know what that state was and left it alone for ever. Now, after ten minutes, a device that has a
newer state for the same save can take its place. The unfinished one is **kept on the server** first, under its own
name; it can be fetched from the PC but not loaded in the app. If slot. can't be sure it is safe (some servers give no
way to check), nothing is replaced and the game is listed under **Didn't Sync**.

### 9.2 Engineer level

**Listing instead of one query per item.** This is the N+1 query problem. A full run already fetched a directory
listing per emulator folder, then sent one metadata request per game plus one small download for that game's
description file (the *sidecar*). Now the listing, together with sidecars cached by their version tag (ETag), answers
for games with nothing to do. The trust rule is the usual one for a cache: **a cached answer may only lead to "do
nothing"**, or to a create-only upload that fails harmlessly if the file appeared meanwhile. Anything that sends over,
fetches, asks or records something new reads the server again first and decides again.

| Full run, from the server log (before) | Requests |
|---|---|
| AYN Thor | 122 to 162 |
| RG Rotate | 172 to 194 |

Expected after, **an estimate and not a measurement**: about 30 (Thor) and 35 to 48 (Rotate) for a run with nothing to
do. The first run after the update still downloads each cloud state's sidecar once, then caches it. The save-file sync
was already listing-driven and is unchanged.

**Debouncing.** Library changes are now collected like keystrokes in a search box: each change re-arms a 5 s timer,
with a 20 s ceiling so that a steady stream cannot postpone the run for ever.

**The abandoned upload.** A state upload is two writes, the file and then its sidecar, with no transaction around them.
A device that dies in between leaves a file nobody can interpret. It may now be replaced, under a strict rule: it is
really abandoned (ten minutes by the **server's** clock), the replacing device has something new that belongs to the
save it has now, and a copy of the old bytes is made **and verified by content hash** before the overwrite. The
overwrite is still a compare-and-swap (`If-Match`). Trade-off: a very slow uploader could be overtaken; its own next
run finds its bytes kept and treats them as its last synced state, so nothing is lost.

### 9.3 Deep technical

**Listing answers** (`saves/cloud/CloudStates.kt`).
- `listing(core)` returns `Listed(listing, takenNanos)`; `runLocked` and `pullFor` pass it to `syncOne` / `lookAt`.
  Eject, snapshot and prefetch pass none.
- `remoteFromListing` answers only if the listing is at most `StateLimits.LISTING_FRESH_MS` (60 000 ms) old and there
  is no pending upload record for the game. No state entry, or size 0: `Absent`. Otherwise it needs the `.meta` entry's
  ETag, a cached sidecar for exactly that ETag, and `describes(meta, entry, game)`; else `null` (ask the server).
- `remote()` now caches a valid sidecar with `StateIndex.setSidecar` (existing `C` lines, no format change).
- `settledByListing` lets these stand: `NOTHING`, `SKIP_PAIRING`, `SKIP_UNPAIRED_LOCAL`, `UNDECIDED`, `SKIP_TOO_BIG`,
  `SKIP_SMALLER`, `PUSH_NEW` with no remote, and `RECORD_BASE` **only when the recorded base already has this sha and
  this ETag** (the spec would have re-read every `RECORD_BASE`, which is every game that is in step). `PUSH`, `PULL`,
  `ASK` and `SKIP_REMOTE_UNKNOWN` always `stat` again.
- Manual (Polaroid) slots were already listing-driven. One `GET .slots` per game with a table remains.

**Joined library changes** (`saves/cloud/AutoSyncPolicy.kt`): `LIBRARY_CHANGED` goes to `settleLibrary`:
`LIBRARY_SETTLE_MS = 5 000`, `LIBRARY_MAX_MS = 20 000` from the first uncovered change (`libraryFirstMs`, cleared in
`now()`). Not in front: nothing is scheduled, the change stays owed and `RESUME` runs it. `CloudAuto.wantAll()` uses the
same trigger, so it is delayed too. Launch checks and eject uploads do not wait.

**Abandoned state.** `lookAt` considers it only for `Look.RUN` (a run or the eject upload), a decision of
`SKIP_REMOTE_UNKNOWN`, a file that is not this device's own pending upload (`ownUpload`), and after the announcement was
read and did not describe it (`Remote.Found.unannounced`; a failed read is "not known" and blocks).
`StateDecide.replacesAbandoned` then needs all of:

| Condition | Source |
|---|---|
| local state paired with the save here, and `sha != base` | `P` record, index |
| server ETag is `sha256-<hex>`, and not the local sha | `CloudLayout.shaFromEtag` |
| age `>= NO_DESCRIPTION_MS` (10 min) by server time; clock skew known and not skewed | `serverAge` |
| remote size > 0, local not tiny next to it | `ShrinkGuard.stateShrinks` |

The action becomes `PUSH` (the save hold and the other push checks still apply). `keepAbandoned`: read `.meta` once more
(if it now describes the file, stop); `COPY` (no overwrite) to `StateLayout.kept(core, stem, sha)`, 412 meaning already
kept; `stat` the copy and require the same size **and** the same sha in its ETag. Then the normal `If-Match` upload and
sidecar. No sidecar is copied for the kept file. Log line: `<game>: the unfinished cloud state is kept as <name>`. No
`DELETE`, no `MOVE`, no server change.

**When it is listed instead.** A new, paired state waits, the file is old enough to count as `NO_DESCRIPTION`, and the
ETag has no sha or the server age is unknown: the report says
`<game>: the cloud state was never finished by its device; this device's state is not uploaded`. That text is neither
quiet nor retrying in `SyncProblems.kt`, so it appears under Didn't Sync.

**Known issues.** A state much smaller than the unfinished one does not replace it and is not listed under Didn't Sync;
the game shows only under States Left Alone. A slow uploader whose sidecar arrives between our second `.meta` read and
our upload makes our sidecar write fail its condition; the next run repairs it (`repairPending`). A cached listing can
be up to 60 s old, so a change made in that window is seen by the next run.

**Tests:** `StateDecideTest`, `CloudStatesTest`, `CloudStatesRunTest`, `AutoSyncPolicyTest`, `SyncProblemsTest`,
`RealServerTest` (against the real `save_server.py`).

## 10. A faster state sync after wake (3.3.0-test25)

Not tried on a device. No time was measured; the causes below are read from the code and from one log.

### 10.1 Plain language

After waking the device, slot. checked your games' save and state files one by one before it could say "up to date".
On one library of 87 games the log showed about 20 to 30 seconds of that. slot. now looks at each state folder once,
and only opens a game's files when there may be something to do. Nothing about what is sent or fetched has changed.
The Debug Log now says how long each part of a sync took.

A state file that you change **outside slot.** (a file manager, another app) while a sync runs may be noticed one sync
later.

### 10.2 Engineer level

On Android, a folder the user picked is reached through the Storage Access Framework: every file lookup is a call into
another process, much slower than a `stat`. A full state pass made about 14 to 17 such calls per game, and read each
save file twice, to conclude "nothing to do".

- **Do not read what cannot change the answer.** The save file only matters when something may be sent or fetched. With
  no state on either side, or the same state on both, it is no longer read.
- **One directory listing instead of many lookups.** A pass lists each `<states folder>/<Core>/` once. This is a cache,
  and it may be stale, so it has one rule: **it may only ever answer "nothing to do"**. Any game that might need an
  upload, a download, a question or a deletion note is read file by file, as before, and those decisions are made on
  that fresh read. Uploads stay conditional.
- **Invalidation.** A counter (an epoch) goes up whenever something here may change a state file: an eject, a restore, a
  download put in place, a slot move. A listing made before the last change, or more than 30 s ago, is not used.
- **The unplugged-card trap.** A removed SD card answers "no such file" for everything, which would look like "no
  states". The root folder is checked before and after a listing; if either check fails there is no survey.
- **Only where listings are trustworthy.** Only Android's own storage provider (internal storage and SD cards). Cloud
  and third-party providers are read file by file as before.

The trade-off: a change made behind slot.'s back between the listing and a game's turn is seen by the next pass. The
same change made one second after the game's turn was already seen only by the next pass.

### 10.3 Deep technical

**Lazy save** (`saves/cloud/CloudStates.kt`). `StateDecide.withoutSave(local, remotePresent, remote)` returns `NOTHING`
(no state on either side) or `RECORD_BASE` (same sha on both, both within `MAX_STATE_BYTES`), else null; `judge()` uses
it before `decide`. `save` in `lookAt` is a `lazy` value; `leftKind` is not called for those two actions, so it is not
forced. `ManualStateSync.sync` takes `saveLater`; `push` asks for it before the slot file is copied or anything is
sent, and returns null (nothing uploaded) when a launch is in the way, so a sidecar never says `none` for that reason.

**Survey.** `saves/FolderSurvey.kt` answers `Unknown`, `Absent` or `File(size, mtime)` for a name. A folder, size <= 0,
two matching entries, or a name differing only by case are `Unknown`. `saves/cloud/StatesSurvey.kt` (`ListedStates`)
gives no answer when a state replacement (`replaceOpen`) or a slot change (`changeOpen`) was cut off.
`saves/cloud/android/AndroidStatesSurvey.kt` groups games by store (`SafSaveStore.listsWhole`), lists on the game
loader, and reads `place`, `replaceOpen` and `changeOpen` there too, so the answers touch nothing later.

**Engine.** `runLocked` takes a survey when first needed: at least `SURVEY_MIN_GAMES` (8) games of work, at most
`SURVEY_TAKES` (4) per pass, fresh for `SURVEY_FRESH_MS` (30 000 ms) while `localEpoch` is unchanged. The epoch is read
before the listing. It is bumped by `noteEject`, `noteLaunch`, `forget`, `pushAfterExit`, `pushSnapshot`, `pullFor`,
`takeNewer`, `acceptOffer`, `noteRestored`, `noteUndone`, `resolveQuestion`, `takeCloud`, `answerSlot`,
`pullStateCopy`, `retire`, `install`, and before every slot install, replace or move in `ManualStateSync`.

| Settled from a survey | Conditions |
|---|---|
| Eject: no state on either side (`idleLocal`) | `Look.RUN`; not unsent, no pending upload; listing fresh; survey `Absent` and server `Absent` |
| Eject: same state on both, recorded | as above; sidecar cached and describes the listed file; remembered hash matches the listed size and time (time > 0); `meta.sha256`, hash and base agree; base ETag = listed ETag |
| Manual slots: none (`idleSlots`) | all ten `Absent`; uploads allowed; no answers to carry out; not unsent; no manual objects on the server; **no slot bases** (so `noteDeleted` records nothing); **same place** as last seen (so `slotsAt` forgets nothing) |

`idleLocal` hands the server side it used to `lookAt`, which does not ask the listing again: were the listing to turn
60 s old in between, a survey's local side would be judged against a fresh server one. (This closes a gap in the spec.)
`lookAt` also checks the outcome: an idle answer that does not end settled as `NOTHING` or `RECORD_BASE` is thrown
away and the game is looked at again without the survey, file by file (a guard; no known input reaches it). A state
over the size limit is never idle.

**Not changed, and open.** The save pass still reads every save file in a full run (`CloudSync.readLocal`). The
`SAVES_PASS read=` figure of the next log says whether that is worth changing (spec section 9). The second full pass
after an interrupted one stays as it is. Timing lines: [debug-log.md](debug-log.md), section 4.
