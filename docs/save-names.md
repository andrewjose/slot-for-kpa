# Save names by file name, and copies of a game (3.3.0)

Not tried on a device. Checklist: [round-b-spec/PLAYTEST.txt](round-b-spec/PLAYTEST.txt).

## Plain language

**Your save goes by the game file's name.** Move a ROM to another folder, keep it in two folders, or have it on two
devices: with the same file name and the same system it is one save, one place where you left off and one set of
Polaroids. A hack, or a version you want to play separately, needs a file name of its own.

**The same game in two folders shows once** when the two files are identical. When they differ (another version),
both show, and the label says which folder each is from. They still share one save.

**Old "Name [1a2b3c4d]" saves keep working.** slot. tells you once if you have any.
**Library > Saves > Clean Up Save Names** gives them the normal name. If the normal name already has a save, it asks
which one to go on with. Nothing is deleted.

**One thing that was broken in 3.2.0 is fixed.** A game that was in two All Systems folders was saved as
"Game (folder)" inside slot., so that save never reached your save folder or the cloud. After the update you just go on:
the game starts where you left it, with its Polaroids, and from then on its save has the normal name. You need not run
anything.
- If there was also an older save with the normal name, it goes to Save Backups and slot. tells you.
- If your save folder has a save of that game that slot. did not put there, slot. asks which one to use, and keeps the
  other. slot.'s own older copy is replaced, and kept beside it as `.folder-<date>`.
- If the cloud has a different one (from another device, or an older one), the next sync asks. Nothing is overwritten.
- If slot. has not yet compared the two copies, both show and nothing of them is changed, until a later scan or until
  you start one.
- If storage is full, the game does not start and slot. says why. Your saves are untouched; free some space and try again.

**If you use saves "with the ROMs"** and the game is in two folders, the save lives in the first folder of your list.
If the other folder holds a different save, slot. keeps a copy of it in Save Backups and tells you. It does not
delete or move your file.

No ROM file is ever renamed, moved or deleted by any of this.

**Replacing a ROM with a new build.** Give the new file the same name and it goes on with the same save. Do it in the
PC's ROM folder: every device then gets it. If you replace it on a device instead, ROM Sync leaves it alone and lists it
under Needs You, because the PC still has the old one.

**Known limit: renaming a ROM.** A ROM renamed on the PC is a new game for slot.: it starts with an empty save, and the
save stays under the old name. The old file on the device is offered by Clean Up ROMs. Nothing is lost: rename the file
back and the save is there again. Moving a ROM to another folder of the same
system without renaming it is fine.

## For software engineers

Up to 3.2.0 the save name came from a registry keyed by the ROM's address (on Android a document URI, a path-like
id). The address changes when a file moves, so a moved file looked like a second game with a clashing name and got a
suffix, like a new primary key for the same record. Now the name is a pure function of file name and system. Three
problems follow from that, and a fourth from a bug in 3.2.0.

1. **Private files.** Besides the save, slot. keeps its own files per game: resume states, Polaroids, and one-shot
   guard flags such as "the resume state is older than the save". If two copies shared the save but not the guards,
   one could restore stale state over newer progress. So the private key is derived from the save name too. Old files
   are renamed once; an interrupted rename is noted in a small journal file and finished later (write-ahead logging).
2. **One folder.** Change detection compares a folder's file with the hash slot. last saw there. Two folders under one
   name would make its own older copy look like an outside edit. So each name has one home folder, computed from the
   order of your ROM folders and not stored.
3. **The library.** The scan indexes every copy and marks identical ones hidden. The shelf draws one; the save code
   still knows the others. Favorites, recents and the selection are looked up through that list.

Comparing file contents is I/O, so it is bounded: names first, then sizes, then a cached hash. A scan spends at most
8 seconds comparing and the next scan carries on. Until a pair has been compared, both show.

4. **The names of 3.2.0's "Game (folder)" saves.** This is a one-time data migration: it runs after the first scan and
   before any sync, or at the launch if that comes first. "What was played last" comes from the old library's title for
   the game, else from file times. It copies before it replaces, can be repeated after a crash at any point, and does not
   decide about data outside slot.: it leaves a note that makes the save folder question come up and clears the
   cloud's merge base, so that a differing cloud save is a conflict and not a fast-forward.

   Cloud runs are held behind a gate until this is done once per process: a sync that ran first would write under the new
   key and make the migration look finished. The gate opens on every way out of the scan (also none, failed, incomplete)
   and by itself after 10 minutes. As a second line, files that a sync did write first are merged, not taken for a
   finished migration.

Trade-offs:
- Two systems can share a save folder (Game Boy / Game Boy Color / GBA, and NES / Famicom Disk). The first one started
  keeps the plain name, the other gets a tag: `Tetris [GBA]`. Two devices that started them in opposite order disagree,
  and the first cloud sync asks.
- Coded names are not switched by themselves, because that could show another copy's progress without asking.
- A hack with the same file name as the original shares its save and states. A local resume state made by other ROM
  content can fail to load. This is the cost of the rule.

## Deep technical

| Part | Where |
|---|---|
| Rule, system tags (`Saves/SaveSystems.tsv`), `resolve` / `peek` / `private_id` / `rekey` / `plan` / `apply` | `crates/slot-android/src/save_names.rs` |
| Renaming private files: `carry`, journal `<new id>.moved-from`, note `<new id>.moved` | `crates/slot-android/src/moved_files.rs` |
| JNI id for Kotlin | `PrivateId.kt`, `RetroArchStorage.Target.privateId` |
| Which copies show (`copy_of`, `copies`, `copy_folder`) and same content (`rom-copies.tsv`) | `RomCopies.kt` (`RomCopies`, `RomContent`), `RomFiles.kt` |
| Favorites, recents, settings taken over once | `library.rs` (`shown`, `take_over`) |
| Folder name on a cart label | `crates/slot-ui/src/cart.rs` (`label_text`, `label_art`, `name_band_text`) |
| Home folder; a different save in another copy's folder | `AndroidSaveLocator.home`, `AndroidSaves.keepOtherSaves` |
| Clean Up | `saves/SaveNameCleanup.kt` |
| Rekey after a scan, one-time notice | `MainActivity.followSaveNames` |
| Takeover of "Game (folder)" | `crates/slot-android/src/save_names/takeover.rs`, `saves/TakenOver.kt`, `RetroArchStorage.takenOver` |
| No cloud run before that | `RunControl.holdForNames` / `namesDone` (`saves/cloud/CloudCancel.kt`), `MainActivity.settleNamesUnscanned` |
| A downloaded save follows the game to another home folder | `saves/DownloadedSave.kt` |
| Save folder and slot. differ after a Clean Up: ask | `RetroArchStorage.nameTaken` |
| One name for app and engine at a launch | `save_names::launch` / `launched` |

- `private_id = sha256("slot-save-name\n" + family + "\n" + save stem)`; it replaces `sha256(ROM URI)`.
- `Saves/SaveNames.tsv` keeps its 4 columns (family, uri, stem, assigned) so 3.2.0 can read it. Launches do
  not write it, except for a takeover; Clean Up does.
- Order of copies: place of the ROM folder in the list, then the shallower path, then the address. Never scan order.
- Content: every file of a set, not only the cue or playlist. Images above 64 MiB are compared by samples (16 for a
  CHD, whose header carries checksums; 257 of 64 KiB for others).
- Clean Up order in Rust: set aside what is under the target id and write the journal, switch the row, rename. A
  journal whose source name is still in a row was stopped before the switch and is dropped.

**Dead ends.** An earlier design recorded which ROM owned a same-named save and asked "same game or different game"
(parked at commit `e782059f`). Then a narrower "follow a moved ROM" fix was built and removed again
([round-b-spec/changes/MOVE.md](round-b-spec/changes/MOVE.md)). The owner chose the plain file-name rule.

**Known issues and limits.**
- Takeover: details, order of steps and limits are in [NAMES.md](round-b-spec/changes/NAMES.md). In short: of two
  identical copies that were both played, the last one goes on and the other's save is in Save Backups; a taken over
  game that has a cloud save usually asks once (with a save folder not when the cloud has slot.'s own older copy).
- The same file name on Game Boy and GBA (or NES and Disk System) is one save until one of the two is started on the
  device: a cloud save of one can be loaded by the other. The older one stays in Save Backups and on the server.
- A takeover that can't be written (any storage error) stops the launch with "free some space", also when the cause is
  another one.
- Two files identical at every sample but different elsewhere, above 64 MiB, count as identical.
- A `.ccd`, `.mds` or lone `.m3u` image is never taken for identical, so both copies show.
- Names that differ only in case are one library entry but two private saves.
- Going back to 3.2.0 and then updating again leaves resume states made in between under the old id (still on disk).
- With saves "with the ROMs", Clean Up takes slot.'s private copy of a ROM that is gone, not a file in its old folder.
- A cloud state write that was cut off just before the update keeps the old id and is not finished.
- `keepOtherSaves`, `RomFiles` and the `MainActivity` hooks have only been compiled.

Tests: Rust `save_names` (with the takeover), `moved_files`, `library`, `cart`; JVM `RomCopiesTest`, `RomFoldersTest`, `LibraryGamesTest`,
`SaveNameCleanupTest`, `TakenOverTest`, `DownloadedSaveTest`, `CloudCancelTest` (the gate), `FolderSaveChangeTest`, `CloudSyncTest`.

Spec and build notes: [round-b-spec/changes/NAMES-SPEC.md](round-b-spec/changes/NAMES-SPEC.md),
[NAMES.md](round-b-spec/changes/NAMES.md).
