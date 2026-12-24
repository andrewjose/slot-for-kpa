# Review of the save and save-state sync (a04f935a): what became of it

Explanation at three levels: `../cloud-saves.md`, section 12. Steps to try: `PLAYTEST.txt`, part 3B. Tests: `CloudSyncReviewTest`.

| Finding | What it was | Status |
|---|---|---|
| B1 | Neo Geo and Neo Geo Pocket saves (no `.srm`) never came down from the cloud, nor out of Save Backups | fixed |
| A1 | After a crash, RESUME could upload over a newer cloud save unasked | fixed at the root (slot.'s newer copy counts as "not in the save folder yet") and after the import (what the game starts from) |
| A2 | Nestopia's Disk System saves (`.sav`) never left slot.'s storage | fixed |
| S1 | Back in a loaded game that was played on elsewhere: only a notice, and only about the state | fixed: a page, about the save too, in every mode, again when the network returns |
| S2 | The question pages show the cloud's device only sometimes, and the server's time | **known limit**: needs a description file beside each save on the server |
| C1 | The clock was asked about by itself and held the resume state back | fixed |
| D1 | No save folder: a new clock set the resume point aside | fixed |
| E1 | Restore at a launch left out a file that failed to download | fixed |
| Known issue 1 | Share Core Saves: an older save under the other core's name went up unasked | fixed, noted after the import |
| Known issue 2 | An answer about one file lifted the marks of the whole game | fixed |

Found on the way and fixed: a restored or downloaded `.nv`, `.mcr`, `.flash` or `.ngf` could be undone by slot.'s older resume point; a sync that got only one of a game's files installed that one alone.

Before a wipe of the devices (not code): run Clean Up Save Names on each, **start and eject once every game that was in two All Systems folders ("Game (folder)" in 3.2.0)** (until then its latest save can be in slot.'s own storage only, and since N1 Cloud Saves does not list it as waiting), Sync Now until nothing is owed, no question is open, and no coded names are left on the server. Do not put an older copy of the server's data folder back under the same address.

## Second review (a04f935a..7a1f4333)

| Finding | What it was | Status |
|---|---|---|
| N1 | A taken-over save counted as "not in the save folder yet" until its first launch | fixed (`RetroArchStorage.ownNewer`; `OwnNewerTest`) |
| N2 | New file dates on the PC made every device download every ROM over 64 MiB again | fixed: listed under Needs You, only Get fetches (`RomReviewFixTest`; `../rom-sync.md` D11) |
| N3 | After a crash the next launch called this device's newer save "may be older" | fixed: the save that is copied back is marked unsent (`CloudSyncReviewTest.a1...`, now with the mirror at the base as on a device) |
| N4 | "Played on another device" could come up over a game that was still starting | fixed (`LaunchWindow.over`) |
| N5 | Opaque ETags: own sleep upload taken for another device's | **known limit** (`../cloud-saves.md` 12.4) |
| N6 | Needs You has no "leave it like this" | **known limit** (`../rom-sync.md` D11) |
| N7 | The extra save files were compared by time, not by the exact mark | fixed (`OwnNewerTest`) |
| N8 | A sync in the moment before the export lifts the "goes on from another save" mark | **known limit** (`../cloud-saves.md` 12.4) |

## Check of the second review's fixes (7a1f4333..ff2e766a)

| Finding | What it was | Status |
|---|---|---|
| R1 | Since N3: "Resume where you left off", then a launch that ended before the sync heard of it. The next launch copied slot.'s save over the downloaded one and it was uploaded over the newer cloud save unasked. The same after Clean Up's set-aside | fixed: `RetroArchStorage.copyOwnBack` reports such files before it writes, `CloudSync.noteCopyBack` sets FRESH_START. `afterImport` notes it with Sync Mode Off too. Second half: where `copyOwnBack` does not run (Share GBA Saves, a read error), `importBeforeLaunch` reports a kept file as never seen in the folder, tells the sync before it sends one there, and keeps the KEPT note for `.nv`, `.mcr`, `.flash`, `.ngf` and `.sav` too (`CloudSyncReviewTest.r1...`; `/home/claude/rbt-saf/a1.kt`) |
| R2 | A copy that failed half way left no unsent mark; a failing clock counted as a failed save | fixed: marks first, each file by itself (`CloudSyncReviewTest.r2...`; `/home/claude/rbt-saf/a1.kt`) |
| R5 | The Needs You reason for a file with new dates on both sides did not say what Get does | fixed: "Get keeps both" |
| R3 | The look for "played on another device" that is skipped because the game does not run yet is not repeated before the next return to slot. | **known limit** |
| R4 | A taken-over save with no file in the save folder keeps its takeover note for that session: after a crash in it, the next launch can ask one question too many | **known limit** |
| R6 | An interrupted "Resume where you left off", then another program changes the save in the folder, then Resume again: slot.'s save goes up over the cloud save without a question. The cloud's stays on the server in `_versions` | **known limit** (contrived) |
