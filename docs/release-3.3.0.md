# slot AJ 3.3.0

The changes since 3.2.0 at three levels. The owner playtested and approved the release; features were not each checked
separately on a device. "Not tried on a device" lines in the linked documents date from when those parts were written.
Full list and known issues: [CHANGELOG](../CHANGELOG.md). Release text: [release-notes-3.3.0.md](release-notes-3.3.0.md).

## 1. Plain language

- **Your save follows the game file's name.** Move a game or keep it on several devices and it is one save. A renamed
  file is a new game to slot.
- **Polaroid slots match across devices.** If one slot changed in two places, you are asked which to keep.
- **One Sync Now button** on the MENU does saves, states and games, and can show what it is doing.
- **A new device sets itself up** from your server: Library > Set Up From Server.
- **You can delete a game from one device** (SELECT, then L1). The server keeps its copy.
- **Systems you never chose are now Off** for ROM Sync. Turn on the ones you want.
- **One known annoyance:** Fast Forward sometimes has no sound. Turn the sound row Off and On.

## 2. For software engineers

- **Identity.** A save's key used to come from the file's address, so a moved file looked like a new record. It is now a
  function of file name and system. Old private files are migrated once, with a journal, before any cloud run.
- **Save-state slots.** States are immutable content-addressed objects; a small per-game table maps slot to object. Sync
  is a three-way merge per slot, and the table is replaced only if unchanged on the server (compare-and-swap).
- **Cost of a sync.** On Android each file lookup in a user-picked folder is a call to another process. A pass now lists a
  states folder once and may use that listing only to conclude "nothing to do"; anything else is read file by file.
  No timing was measured.
- **Guided setup** adds no sync rules: each step is derived from what is true now (address stored, folder readable, queue
  empty), so it can be reopened at any point.
- **Failure classes.** Label downloads tell apart "cancelled", "offline", "busy" and "not found"; only the last is
  remembered as a miss.
- **Trade-off:** by-name saves mean a hack with the original's file name shares its save.

## 3. Deep technical

| Area | Document (deep section) | Main code |
|---|---|---|
| Save names, copies, takeover | [save-names.md](save-names.md) | `crates/slot-android/src/save_names.rs`, `moved_files.rs`, `RomCopies.kt` |
| Slot table, journal, plan | [cloud-states.md](cloud-states.md) section 8 | `saves/cloud/CloudStateSlots.kt`, `CloudStateSlotSync.kt` |
| Fewer requests, unfinished states, survey | [cloud-states.md](cloud-states.md) sections 9, 10 | `saves/cloud/CloudStates.kt`, `saves/FolderSurvey.kt` |
| Save sync rules, Sync Now page | [cloud-saves.md](cloud-saves.md) sections 12 to 14 | `saves/cloud/` |
| Guided setup | [guided-setup.md](guided-setup.md) | `setup/` |
| ROM Sync protections, debug requests | [rom-sync.md](rom-sync.md), [server README](../tools/save-server/README.md) | `roms/`, `tools/save-server/save_server.py` |
| Labels | [late-labels.md](late-labels.md) | `LabelNet`, `LabelOutcome`, `LabelPassGate` |
| Fast Forward sound | [ff-audio-stretch.md](ff-audio-stretch.md) | `crates/slot-android/src/audio_stretch.rs` |
| Debug Log timing lines | [debug-log.md](debug-log.md) section 4 | |

- **Version:** `versionName` 3.3.0 in `android/app/build.gradle.kts`; `versionCode` is `3000000 + 1000 x CI run number`.
- **Release:** a push to `build/test-apk-v2.2.2` runs `.github/workflows/test-apk.yml`, which tests, builds, refuses an
  APK holding BIOS, personal or koko files, publishes `v<versionName>` and then the rollback re-stamps.
- **Updater:** `SlotUpdater` reads this repository's releases; asset `slot-aj-<version>-arm64.apk`, hash from the asset
  digest or `SHA256SUMS.txt`, same package and signer, higher `versionCode`. A personal build is not checked
  automatically; **Check for Updates** still works and warns before installing.
- **Open:** silent Fast Forward (cause unknown); the save pass still reads every save file in a full run.
