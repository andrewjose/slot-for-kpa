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

Before a wipe of the devices (not code): run Clean Up Save Names on each, Sync Now until nothing is owed, no question is open, and no coded names are left on the server. Do not put an older copy of the server's data folder back under the same address.
