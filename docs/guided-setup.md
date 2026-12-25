# Set Up From Server (guided setup, 3.3.0)

Not tried on a device. Checklist: [round-b-spec/PLAYTEST.txt](round-b-spec/PLAYTEST.txt).

## Plain language

**Library > Set Up From Server** takes a new device to "playing with my saves" in one place:

1. **Server**: address, user, password, device name.
2. **Check**: slot connects and signs in. If it can't, the page says why and what to do.
3. **ROM folder**: choose or make a folder for your games.
4. **What to get**: the games you have saves for (the starting row), everything, your own choice per system, or
   nothing for now.
5. **Setting up**: games download and their saves follow. You can leave the page; slot carries on.

It skips what is already done, so you can open it again at any time. Games show on the shelf while the download is
still running. If you start a game before its save has arrived, slot asks as usual, and **Start Without** is there.

A build made with your server address shows the welcome page on a fresh install, until you answer it or choose a ROM
folder. In other builds there is only the Library row. **Not now** is remembered.

It does not bring settings, per-game options, labels or cart designs (the server does not have them). BIOS files come
from your build or from the BIOS Folder row. Emulators outside slot are not set up.

## For software engineers

This is a wizard over engines that already exist: the Cloud Saves account, the save sync and ROM Sync's download
queue. It adds no sync or save rules.

- **State is derived, not counted.** Each step looks at reality (is an address stored? did the check pass? is the
  folder readable? is the queue empty?) and the first step that is not satisfied is shown, much like a build tool
  that only reruns the targets that are out of date. Closing the app loses only this run's connection check and device-name answer.
- **Pure core, thin shell.** `SetupFlow` maps facts to a step and to the work to start; `SetupDriver` runs that work
  through an interface (`SetupEnv`); only `SetupUi` touches Android. The logic therefore runs in plain JVM tests.
- **"Games I have saves for"** is a join between the file names in the server's save folders and the server's ROM
  index, by file name without extension, limited to systems the save's emulator can run. It is computed on the
  device; the server needs no change.
- **Stored:** only "declined", "finished" and your answer to step 4. The password goes into Cloud Saves' private
  preferences and nowhere else; a stored one is never put back into the form.
- **Trade-off:** *Everything* sets every system to Auto-sync, and that stays after the setup. *Games I have saves
  for* leaves every system as it was (Off on a fresh install), so nothing else is fetched, updated or uploaded until
  you turn a system on.

## Deep technical

| Part | Where (`android/app/src/main/java/fyi/slot/konkr/`) |
|---|---|
| Facts, steps, save-to-game match (`SetupFlow`, `SetupPick`) | `setup/SetupFlow.kt` |
| Pages as data | `setup/SetupPages.kt` |
| Driver, queue counter, server listings, device-name memory | `setup/SetupDriver.kt` |
| Android window, picker, welcome offer | `setup/android/SetupUi.kt` |
| Probe, name look-up, save fetch | `saves/cloud/android/CloudUi.kt` (`setupProbe`, `setupNameLookup`, `setupSync`) |
| Listing, queueing | `roms/android/RomUi.kt` (`setupListing`, `setupQueue`, `setupTransfers`) |
| Rescan while the queue runs | `roms/RomRescanRule.kt` |

- UI action 65 (the last Library row) opens it. Preferences `setup_declined`, `setup_done`, `setup_choice` in
  `slot_konkr_library`; `setupNameSeen` in Cloud Saves' private file.
- Steps: `SERVER, CHECK, DEVICE_NAME, ROM_FOLDER, WHAT_TO_GET, GO, DONE`.
- Check causes: no network, Tailscale down, server silent, wrong login, certificate, plain http (refused without a
  request), other.
- **Device name** is asked only when this install has never synced and `slot-saves/_devices/<name>.json` already
  exists. The install writes that file itself after its first sync, so whether it was there is noted before.
- **Matching** (`SetupPick.offer`): the save's whole stem first, then the stem without a ` [8 or 12 hex]` suffix, so a
  ROM whose own name ends like that still matches. Case is ignored. A disc set also matches by its title. Folders in
  `slot-saves/` that start with `_` are skipped. A save with several matching games takes all of them. Saves with no
  game are counted on the page.
- A choice is offered only if its size plus ROM Sync's space margin fits the free space.
- Saves are fetched once the queue has been idle for two ticks (1 s each) and no scan is pending; if the server is
  not reached it retries every 15 s.
- The queue is counted per game, not per file; items finished before the setup started are not counted.
- **Rescan rule:** after 10 finished games, or 10 minutes with at least one, and never while a game is loaded.
- A finished setup forgets the step-4 answer for the next run, so *Everything* is not applied again over your own
  system modes.

**Known issues.**
- B on a finished ROM Folder page goes to the server form; to go forward again, pick the folder again.
- After the app is closed during the download, the closing notice counts only what was still to download.
- The Android classes are only compiled: the folder picker, Tailscale and the welcome offer are untested.

Tests: `setup/SetupFlowTest`, `SetupPickTest`, `SetupPagesTest`, `SetupDriverTest`, the `RomRescanRule` test.
Spec: [round-b-spec/SPEC.md](round-b-spec/SPEC.md) section G.
