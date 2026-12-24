# Save names follow the file name (round B)

Spec: `NAMES-SPEC.md`. Replaces `MOVE.md` and section A of `SPEC.md`. Owner's decisions: same file name and same system is one save and one set of states, in any folder on any device; a hack gets its own file name; D1-D5 as recommended.

## Changelog lines
- A game's save and states now go by its ROM's file name wherever the file is. The same game in two folders, moved, or on another device is one save. No more "Name [1a2b3c4d]" names.
- The same name on two systems that share a save folder (Game Boy and GBA, NES and Disk System): the second one started gets the system in its save name, like "Tetris [GBA]".
- Saves that still have a coded name keep it until you run Library > Saves > Clean Up Save Names. slot. tells you once if there are any.
- The same game in two ROM folders shows once, when the files are identical. A different version with the same name keeps its own cart, with its folder's name on the label.
- Fixed: a game that was in two All Systems folders had "(folder)" in its save name inside slot., so its save never reached the save folder or the cloud. The latest save, the resume point and the Polaroids now come along by themselves after the update; another, older save of the game goes to Save Backups with a notice. Where the save folder or the cloud has a different one, slot. asks.

## Plain
Before, slot. told two files with the same name apart by where they were. If you moved a ROM, or had it in two folders, the second one could start without your save. Now only the file name and the system count, as in RetroArch. Move your ROMs as you like; the save, the place you left off and the Polaroids come along. If you have a hack of a game, give its file another name, or it shares the original's save.

If the same game is in two folders, you see it once. If the two files are not the same (another version), you see both, and the label says which folder each is from. They share one save. When saves go with the ROMs, it is in the first of the folders; if the other folder has a different save, slot. puts that one in Save Backups and tells you. No file of yours is moved or deleted.

Saves with a code in the name from earlier versions still work. Library > Saves > Clean Up Save Names gives them the normal name; when both names have a save it asks which one to go on with, and nothing is deleted.

## Engineer
The save name is a pure function of the file name, instead of a lookup in a table keyed by the ROM's address. Three things follow:

1. **Private files.** slot. keeps its own files for each game (resume states, one-shot guards such as "the resume state is older than the save", Polaroid links). They were keyed by a hash of the ROM's address. Two copies sharing a save but not these guards would undo each other's progress, so the key is now a hash of the save name. Files of an older version are renamed once, after the scan or at the game's first launch. A rename that is cut off is noted in a journal and ended by the next one.
2. **One folder.** With saves "with the ROMs", two copies can mean two folders. slot. remembers one "last seen" version for each save; with two folders it cannot tell its own older copy from a changed file. So a name has one home folder, that of the first copy. It is computed from the order of the ROM folders, not stored, so there is no state to go stale. When the order changes the home, the rule "last seen in another folder and different: ask" covers the switch.
3. **The library.** The scan's index has every copy; identical ones after the first are marked hidden and kept apart, so the shelf shows one, while the save code still knows the other folders. A cart also lists the addresses of its hidden and former copies. Favorites, recents and the last selection are looked up through that list, and per-game settings are copied once.

Comparing files costs reading time. It is limited: names first, then sizes, then a hash that is kept by address, size and date. A scan reads for at most 8 seconds and the next one goes on. Until a pair is compared, both show.

Two families of systems share save folders, so a name can meet across systems there. First come keeps the plain name. The trade-off: two devices that started the two games in opposite order disagree, and the first cloud sync asks.

Coded names are not switched silently, because that would show another copy's progress without asking.

**"Game (folder)" names are the exception: they are taken over by themselves.** There the player had one game in mind, and without this the first launch after the update started without the latest save. It is a data migration that runs once per game, after the scan and before any sync, or at the game's launch when that comes first. What was played last goes on. The rules for everything else: a file that is replaced is copied first, other versions go to Save Backups with a notice, and what lies outside slot. (save folder, cloud) is never decided here, only marked so that the existing questions come up. If it can't be done (a full disk), the game does not start, because playing would make a second line of progress.

## Deep technical
| Part | Where |
|---|---|
| Rule, tags (`Saves/SaveSystems.tsv`), `resolve` / `peek`, `private_id`, `rekey`, `plan` / `apply` | `R/save_names.rs` |
| Renaming private files by id: `begin`, `carry`, journal `<new>.moved-from`, note `<new>.moved` | `R/moved_files.rs` |
| Engine id from core and save name | `R/game.rs` (`open_internal`) |
| `PrivateId` (JNI), `Target.privateId` | `K/PrivateId.kt`, `K/RetroArchStorage.kt` |
| Which copies show (`copy_of`, `copies`, `copy_folder` in the index; hidden ones under `"hidden"` in the cache file) | `K/RomCopies.kt` (`RomCopies.mark`, `order`) |
| Same content (`rom-copies.tsv`) | `K/RomCopies.kt` (`RomContent`), `K/RomFiles.kt` |
| Favorites, recents, selection through `copies`; settings taken over once | `R/library.rs` (`shown`, `take_over`) |
| Folder on the label, and as a band over a picture | `slot-ui/src/cart.rs` (`label_text`, `label_art`, `name_band_text`) |
| Home folder: the first copy's that slot. may write to | `AndroidSaveLocator.home` |
| A different save in another copy's folder | `AndroidSaves.keepOtherSaves`, before the import of a launch |
| Every copy (`copies`), one for each save (`games`) | `LibraryIndex` in `K/saves/LibraryGames.kt` |
| Clean Up: `Fix.taken`, `Fix.codedWins`, `Homes.apart` / `settle` | `K/saves/SaveNameCleanup.kt` |
| Call after each scan, one-time notice | `MainActivity.followSaveNames` |
| "Game (folder)" saves take the plain name | `R/save_names/takeover.rs`, called by `launch` and `rekey` |
| Their other saves to Save Backups, forget the cloud base, states of disc sets | `K/saves/TakenOver.kt`, `AndroidSaves.settleTakenOver` |
| Ask about the save folder's save after a takeover | `RetroArchStorage.takenOver`, `importBeforeLaunch` |
| One name for app and engine at a launch | `save_names::launch` (Kotlin), `launched` (engine) |

`private_id = sha256("slot-save-name\n" + family + "\n" + save stem)`. `Saves/SaveNames.tsv` stays 4 columns and is written only by Clean Up.

**Takeover of "Game (folder)".** Rows `(uri, "Game (SD)", "Game (SD)")` beside the ROM's plain stem mark such a game. The group is the ROM and its identical hidden copies (`copy_of` in the library JSON); at a launch before the first scan, the ROM alone.
- *Which save goes on.* For each ROM: the name its title had in 3.2.0's `rom-library-cache-v1.json` (the engine used exactly that), if it has a save, or only a resume state; else the newest file. Of several copies: the newest save or state. Files that are blank (all 00 or FF) are no save.
- *Names.* A coded name that only the app's side gave (`Game [code]` with no save under it) becomes the plain name, unless a ROM with other content has that: then each version goes on under its own name.
- *Files.* `.srm .rtc .nv .mcr .flash .ngf` of every core of the family, with their dates (two cores' saves are compared by date), the record of what two cores agreed on (`Saves/Shared`), and the cheats. A replaced file goes to `Saves/FolderBackups/<core>/Game.<ms>.<ext>` first. The "Game (SD)" files stay.
- *slot.'s own files* go to the plain id (`Index::carry`). When the save that goes on is not the one last played (that was blank), `state-stale.once` is set. Another copy's Polaroids and its resume point are copied in as Polaroids while there are fewer than ten.
- *Notes for Kotlin.* `Saves/TakenOver/<id>.tsv` (`save`, `name`, `states` lines) and `FolderSync/<core>/Game.taken-over` (`newer` or `ask`). `name` clears the cloud base: the server's save and this one, when they differ, are a question (NEVER_SYNCED). With a save folder the question may not come: until the game's first launch a sync reads the folder's file, which is still slot.'s own older copy. When the cloud has that same one, the sync records the base again, and the eject after the first launch sends the save that was taken over without a question. The older one is kept (`.folder-<date>`, Save Backups, the server's `_versions`).
- *At the launch, with a save folder.* Nothing there: slot.'s goes there at eject. The file slot. last saw there: replaced, kept beside it as `.folder-<date>`. Anything else, one that a sync just downloaded, or one newer than the save that goes on (`ask`): the question. The note is dropped after the first launch that found a file.
- *Order.* Copies and notes, files, rows (`SaveNames.tsv`), slot.'s own files. Cut off anywhere, it starts over. Not for a name that was launched (`.moved`), nor, at a scan, for the ROM launched last: it can be running.
- `SaveNames.tsv` then says `Game (SD)` -> `Game`, so 3.2.0 finds the save too after going back.

**Clean Up order in Rust:** set files under the target id aside and write the journal, switch the row, rename the files. A journal whose source name is still in a row was stopped before the switch: it is dropped, nothing was renamed.

**No sync before the names are settled.** `RunControl.holdForNames` (from `onCreate`) makes every cloud run wait, and `namesDone` opens it: after `followSaveNames` of the first scan, or `settleNamesUnscanned` (the stored index) when there is no ROM folder, no access, a failed scan or an incomplete one that is not kept; in a `finally`; and by itself after 10 minutes. Automatic runs answer BUSY and come again after 5 s; Sync Now and the uploads after an eject wait and can be cancelled. Once in a process. A later pass takes the exclusive side of the same lock; when a run is under way it tries again after 10 s. Clean Up is refused until then. A file that a sync did write under a new id first (`moved_files::SYNCED`) no longer keeps the older ones away: they are put beside it (`Index::join`).

**Neo Geo Pocket.** NeoPop and RACE are two save families, but 3.2.0 had one private id for the ROM: the files of the core that is not selected go to its own name first (`split_cores`).

**After a Clean Up** where the coded save won, `RetroArchStorage.nameTaken` leaves the note of a takeover ("ask"): the save folder and slot.'s own storage can hold different saves then, and without it the launch would take the folder's. KEEP THE PLAIN COPY and KEEP BOTH never copy a file to slot.'s own storage that the plain name has in the save folder.

**A save that was put there for the next launch follows the game** (`saves/DownloadedSave.kt`): with the ROMs, when the name's home is another folder by the time it is started.

**When the home folder changes, an older save there is a question for the cloud too** (independent review, M1). The home is computed, so removing or adding a ROM folder can switch it to one with an old save. That file differs from the cloud base while the cloud does not, which looks like "changed here": it went up over the newer save. `SaveIndexEntry.cloudRoot` now says which folder held the base (`SaveLocation.root`: authority and document id). `CloudSync.oldCopy` takes a differing file in another folder for an old copy (OLD_COPY: asked at the sync and before the launch), unless the game is unsent and slot.'s mirror is that very file. All save files count, each by itself. A launch from an old `.nv`, `.mcr`, `.flash` or `.ngf` also drops that file's base, for the fresh-start mark goes with the `.srm`; the `.rtc` is left out there, a session writes it anew.
- *Launches that are not looked at* (Share Core Saves with a GBA game, a paused game, a failed copy to the save folder) are noted all the same, with no question and no request: `LaunchLook.noteOnly`, `CloudSync.noteOtherFolder`. Without it their eject makes what came of the older save slot.'s latest one, and it goes up. Only an older save in another folder counts there, not "no save here": the other core can have it.
- *The clock goes with the save:* taking the cloud's `.srm` takes its `.rtc` too and closes the question about it. When the clock can't be looked at, the answer is not carried out and the question stays. Answering the `.rtc` (or an extra file) first writes that file only (`SaveRestore.restoreExtras`); the older `.srm` stays as it is, with its question.
- *Stored* as a `#root` line after the entry in `SaveIndex/index.tsv`: 3.2.0 skips a line with 9 fields and would lose every base; a `#` line it only drops.
- *Bases of 3.2.0* get their folder once, when the index is first opened: the one where a launch or an eject last saw the file (`FolderSync/<core>/<file>.seen`), before a launch can note another. Without one it is `?`: with the ROMs a differing file then asks, in a chosen folder it goes up as before. A sync that finds file, base and cloud the same notes the folder.
- *Cost:* the save of a game that was only ever downloaded, never started, and then changed by another emulator between the last sync of 3.2.0 and the first full one of 3.3.0, asks once.
- *States* have no such hole: an eject state goes up only when it is the one noted at its eject or download, with the save that is here, and Polaroid slots forget their bases when the folder changes (`StateIndex.slotsAt`).

### Deviations from the spec
1. **`<id>.moved` note.** Written when an id got its files and at every first launch. Without it the losing copy's old private files would be brought in later, once the id has none (a guard is used up by one launch), and an old resume state could write an old save back. It also makes the rekey safe while a game runs, so there is **one call site** (on the scanner, both paths), not two.
2. **Two systems with the same name and private files each**, neither launched yet: `rekey` leaves both; each launch brings its own.
3. **The engine asks `peek`, not `resolve`.** Kotlin's launch asked `resolve` just before; no file work on the render thread.
4. **Coded rows of ROMs that are gone** are offered only when a save, state or private file has that name. Otherwise Clean Up would ask about nothing.
5. **No question for a different save in another copy's folder:** it is kept in Save Backups, with its clock (`.rtc`), and the player is told. A clock alone is no reason: it changes with every session. The home is fixed, so using that save is a restore, which Save Backups already does.
6. **"Game (folder)" save names.** Up to 3.2.0 `RomFolders.merge` put the folder in the shelf title of a game that was in two All Systems folders. The engine named its save by that title and the app's side did not, so the save stayed in slot.'s own storage. The title is not changed any more; the folder has its own field. Those saves are taken over by themselves (above). Clean Up only offers one when the game was already launched under its plain name, which no released version does.
7. **KEEP THE PLAIN COPY / KEEP BOTH copy nothing to a plain name** when the plain save is in another copy's folder (3.2), and also when the plain side is only a state inside slot. with no battery save: the coded save would be paired with a foreign state.
8. **KEEP THE PLAIN COPY where the plain side has no save at all** and the coded one is copied in (existing rule D2): the coded side's private files go along.
9. **USE THE CODE-NAME COPY removes the "last seen" prints of the plain name** (bookkeeping, not saves). They describe the replaced file and would cause a false "the folder has another save". When the name saves in another copy's folder, the files there are first copied to `<name>.kept-<time>`, and the next launch puts the chosen save in their place.
10. **"Print of another folder" asks**, except right after KEEP FOLDER in the folder transfer: that answer is remembered (`.chosen` print, now for `.srm` too).
11. **Undo of a cloud state** and the list of downloaded games compare by save, not by ROM address.

### Known limits
- Those of the spec (1.2, 1.4, section 5).
- Two copies whose names differ only in case are one entry in the library but have two private saves.
- Saves "with the ROMs": of a ROM that is gone, Clean Up takes slot.'s private copy, not a file in that ROM's old folder.
- A cloud state write cut off just before the update (`SaveCloud/states/replacing`) keeps the old id and is not ended.
- Takeover: of identical copies that were both played, the one that was not last keeps only what fits: its save in Save Backups, its resume point and Polaroids while there is room (all stay on disk). A launch before the first scan ends knows only the started copy; the other one is then for Clean Up. Copies that a scan could not compare (no time left, or unreadable) wait: nothing of them is renamed until a later scan has compared them, or until one is started. Such a launch takes the started copy alone.
- Takeover of a disc set: RetroArch's state files are copied to the new name; the cloud's states under "Set (folder)" stay there under that name.
- A taken over game that also has a cloud save usually asks once at the next sync, also when the cloud's is only the older one of this device. With a save folder it may not ask in that last case ("Notes for Kotlin").
- `Game.gb` and `Game.gba` (or `Game.nes` and `Game.fds`), neither started on this device yet: a save that a sync got for one of them is loaded by whichever is started first, and goes up as that one's after the eject. The older one stays in Save Backups and on the server.
- Copies on a storage provider without file dates are compared again at every scan.
- A "Game (folder)" game whose copies were not compared yet, with saves only inside slot.: a sync can put the cloud's save under the plain name before the comparison. The takeover then finds a save there; the replaced one is copied first, as always.
- The next folder has exactly the synced save, and the newest one, played offline, was never sent: the sync sees nothing to do there. The newer save is still in slot.'s own storage and in the old folder, and the next launch asks.
- Share Core Saves, and the next folder has an older save of a GBA game only under the other core's name (`gpSP/` when it is played with mGBA): the launch brings that one in, and the eject sends it with no question. The replaced one is in the server's `_versions`.
- Clean Up with a coded and a plain save in two ROM folders: when the coded one was just downloaded and not started since, the choice goes on with slot.'s own copy of it; the downloaded one goes to Save Backups with the notice.
- Going back to 3.2.0 and then to 3.3.0 again: resume states made in between stay under the old id.
- A `.ccd`, `.mds` or lone `.m3u` image is never taken for identical: both show.
- Two images above 64 MiB that differ only between the samples (16 for a CHD, whose header has checksums; 257 of 64 KiB for others) are taken for identical.
- With another set of ROM folders the hidden copies are found anew; what was remembered under a copy that is gone still counts.
- Two copies with **different** content (D4): an upload after an eject has the played copy's content hash. An upload that a later full sync makes has the hash of the copy that stands for the save. A wrong label only makes another device refuse the state.

### Tests
- Rust: `save_names` (43), `moved_files` (3).
- `slot-android` `library` (settings taken over), `slot-ui` `cart` (folder on the label and over a picture).
- JVM: `RomCopiesTest`, `RomFoldersTest`, `LibraryGamesTest`, `SaveNameCleanupTest` (round B part), `FolderSaveChangeTest`, `CloudSyncTest` (second copy, cleaned up name), `ImportPlanTest`, `TakenOverTest`, page and notice tests.
- Local only, not in the repo (`/home/claude/rbn-saf`, the real `RetroArchStorage` over a fake SAF tree): copies played in turn, with and without a resume point, Share GBA Saves, `.nv`, `.flash`; a failed copy; the home gone; a restore; a new first folder, empty or with a save; Clean Up into the other folder. `/home/claude/rbt-saf` adds the first launch after a takeover and after a Clean Up (205 checks: both Share GBA Saves settings, with and without a resume point, each extra file, a download before the launch).
- **Not run on a device.** `AndroidSaves.keepOtherSaves` / `settle` / `settleTakenOver`, `RomFiles` and the calls in `MainActivity` are only compiled.

### To check on a device
1. Update over 3.2.0 with a game that has a resume state and Polaroids: both are there.
1b. Update over 3.2.0 with a game that is in two All Systems folders: do not run Clean Up; start it. Save, resume point and Polaroids are there. Once with a save folder, once without; once with a different save of it in the cloud.
2. Move a ROM to another folder, scan, start it: save, state and Polaroids are there.
3. The same file in two ROM folders: one cart. Its favorite star, label and chosen core are those of the copy played before. Remove the first folder: the other one shows, with the save, the resume state and the star.
3b. Two versions with one name in two folders: two carts with the folder on the label, also over box art. Play one, then the other: progress goes on, no question. Put another save in the second folder: the notice, and the save in Save Backups, once.
3c. How long the first scan takes with many copies (each scan compares for 8 seconds at most, then another one follows).
4. `Tetris.gb` and `Tetris.gba`: two saves.
5. The notice about old names, then Clean Up with a game that has both names: each choice.
6. Two devices after a Clean Up on one: the first sync asks.

## Resume
All steps done; review (step 10) is open. Rust: `cargo +stable test -p slot-android --lib --offline` (also `--features runtime-tests`, `RUSTFLAGS="-L /tmp/egllib"`, about 8 minutes). Kotlin: CI Checks (dispatch on the branch). Local harness in the build container: `/home/claude/rbn-kt/run.sh` (JVM tests), `and.sh` (types of the Android glue, except `MainActivity`), `/home/claude/rbn-saf/go.sh`; with the extra save files (`EXTRAS.md`): `/home/claude/rbm-saf/go.sh`.
