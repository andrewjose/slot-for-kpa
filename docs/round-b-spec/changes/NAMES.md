# Save names follow the file name (round B)

Spec: `NAMES-SPEC.md`. Replaces `MOVE.md` and section A of `SPEC.md`. Owner's decisions: same file name and same system is one save and one set of states, in any folder on any device; a hack gets its own file name; D1-D5 as recommended.

## Changelog lines
- A game's save and states now go by its ROM's file name wherever the file is. The same game in two folders, moved, or on another device is one save. No more "Name [1a2b3c4d]" names.
- The same name on two systems that share a save folder (Game Boy and GBA, NES and Disk System): the second one started gets the system in its save name, like "Tetris [GBA]".
- Saves that still have a coded name keep it until you run Library > Saves > Clean Up Save Names. slot. tells you once if there are any.
- The same game in two ROM folders shows once, when the files are identical. A different version with the same name keeps its own cart, with its folder's name on the label.
- Fixed: a game that was in two All Systems folders had "(folder)" in its save name inside slot., so its save never reached the save folder or the cloud. Clean Up Save Names finds such saves.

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

`private_id = sha256("slot-save-name\n" + family + "\n" + save stem)`. `Saves/SaveNames.tsv` stays 4 columns and is written only by Clean Up.

**Clean Up order in Rust:** set files under the target id aside and write the journal, switch the row, rename the files. A journal whose source name is still in a row was stopped before the switch: it is dropped, nothing was renamed.

### Deviations from the spec
1. **`<id>.moved` note.** Written when an id got its files and at every first launch. Without it the losing copy's old private files would be brought in later, once the id has none (a guard is used up by one launch), and an old resume state could write an old save back. It also makes the rekey safe while a game runs, so there is **one call site** (on the scanner, both paths), not two.
2. **Two systems with the same name and private files each**, neither launched yet: `rekey` leaves both; each launch brings its own.
3. **The engine asks `peek`, not `resolve`.** Kotlin's launch asked `resolve` just before; no file work on the render thread.
4. **Coded rows of ROMs that are gone** are offered only when a save, state or private file has that name. Otherwise Clean Up would ask about nothing.
5. **No question for a different save in another copy's folder:** it is kept in Save Backups and the player is told. The home is fixed, so using that save is a restore, which Save Backups already does.
6. **"Game (folder)" save names.** Up to 3.2.0 `RomFolders.merge` put the folder in the shelf title of a game that was in two All Systems folders. The engine named its save by that title and the app's side did not, so the save stayed in slot.'s own storage. The title is not changed any more; the folder has its own field. Clean Up offers those saves, and their private files stay with that name until then.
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
- Going back to 3.2.0 and then to 3.3.0 again: resume states made in between stay under the old id.
- A `.ccd`, `.mds` or lone `.m3u` image is never taken for identical: both show.
- Two images above 64 MiB that differ only between the samples (16 for a CHD, whose header has checksums; 257 of 64 KiB for others) are taken for identical.
- With another set of ROM folders the hidden copies are found anew; what was remembered under a copy that is gone still counts.
- Two copies with **different** content (D4): an upload after an eject has the played copy's content hash. An upload that a later full sync makes has the hash of the copy that stands for the save. A wrong label only makes another device refuse the state.
- `.nv` / `.mcr` / `.flash` written over at an eject: a separate fix, not part of this.

### Tests
- Rust: `save_names` (23), `moved_files` (3).
- `slot-android` `library` (settings taken over), `slot-ui` `cart` (folder on the label and over a picture).
- JVM: `RomCopiesTest`, `RomFoldersTest`, `LibraryGamesTest`, `SaveNameCleanupTest` (round B part), `FolderSaveChangeTest`, `CloudSyncTest` (second copy, cleaned up name), `ImportPlanTest`, page and notice tests.
- Local only, not in the repo (`/home/claude/rbn-saf`, the real `RetroArchStorage` over a fake SAF tree): copies played in turn, with and without a resume point, Share GBA Saves, `.nv`, `.flash`; a failed copy; the home gone; a restore; a new first folder, empty or with a save; Clean Up into the other folder.
- **Not run on a device.** `AndroidSaves.keepOtherSaves` / `settle`, `RomFiles` and the calls in `MainActivity` are only compiled.

### To check on a device
1. Update over 3.2.0 with a game that has a resume state and Polaroids: both are there.
2. Move a ROM to another folder, scan, start it: save, state and Polaroids are there.
3. The same file in two ROM folders: one cart. Its favorite star, label and chosen core are those of the copy played before. Remove the first folder: the other one shows, with the save, the resume state and the star.
3b. Two versions with one name in two folders: two carts with the folder on the label, also over box art. Play one, then the other: progress goes on, no question. Put another save in the second folder: the notice, and the save in Save Backups, once.
3c. How long the first scan takes with many copies (each scan compares for 8 seconds at most, then another one follows).
4. `Tetris.gb` and `Tetris.gba`: two saves.
5. The notice about old names, then Clean Up with a game that has both names: each choice.
6. Two devices after a Clean Up on one: the first sync asks.

## Resume
All steps done; review (step 10) is open. Rust: `cargo +stable test -p slot-android --lib --offline` (also `--features runtime-tests`, `RUSTFLAGS="-L /tmp/egllib"`, about 8 minutes). Kotlin: CI Checks (dispatch on the branch). Local harness in the build container: `/home/claude/rbn-kt/run.sh` (JVM tests), `and.sh` (types of the Android glue, except `MainActivity`), `/home/claude/rbn-saf/go.sh`.
