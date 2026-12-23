# Extra save files: a newer one in the save folder is no longer written over

Files: `.nv`, `.mcr` (Neo Geo, Geolith), `.flash` (Neo Geo Pocket, Beetle NeoPop), `.ngf` (Neo Geo Pocket, RACE).

## Changelog fragment
- **Neo Geo and Neo Geo Pocket saves from another device are no longer overwritten.** A newer save file in your save
  folder is now used, or slot. asks which one to keep. The other one is always kept.
- **A save that changes in your save folder while you play is kept**, for every system, as `<file>.folder-<date>`.

## 1. Plain summary
Most games have one save file. Neo Geo and Neo Geo Pocket games keep theirs in other files, and slot. did not look at
those again once it had its own copy. If you played on in another program, or a sync brought a newer file, slot. started
with its older copy and, when you ejected, wrote that over the newer one. It said nothing and kept no copy.

Now these files work like every other save. If only the folder's file is newer and there is nothing to resume, it is
used. If you would resume where you left off, or both files changed, slot. asks the question it already had ("USE THE
FOLDER'S SAVE" / "RESUME WHERE YOU LEFT OFF"). The file you do not pick is kept.

One gap was open for every save, the normal `.srm` too: a file that arrives in the folder **while you play**, or that
slot. could not read when the game started. Ejecting wrote over it. Now that file is first kept beside the save with
its date in the name. There is no question at eject.

After the update slot. asks once for a game whose two files already differ, because it cannot tell which is newer.

## 2. Engineer level
**Cause.** Launch read the folder's extra file only when there was no private one (or Restore/Import had just named it).
Eject always wrote the private one to the folder. The only copy made was `.before-slot`, and only if none existed yet,
so just the first file ever replaced was safe.

**Fix.** The `.srm` already has a record of what slot. last saw in the folder (a hash in `FolderSync/`). The extra files
now get the same record, which makes a three-way comparison possible: last seen, folder, slot.'s own.

| Folder's file | slot.'s own | Result |
|---|---|---|
| as last seen, missing, empty, or the cut-off beginning of slot.'s own | any | slot.'s own stays, written at eject |
| changed | as last seen, nothing to resume | folder's is used, own goes to `FolderBackups` |
| changed, with its own newer auto-state | as last seen | both of the folder's are used, own goes to `FolderBackups` |
| changed | as last seen, slot. has a state to resume | ask |
| changed | changed too | ask |
| different, never seen in this folder | any | ask |

A save state holds the old file's content in its memory (for Geolith certainly), so using the folder's file also sets
slot.'s resume point aside, as for the `.srm`.

**Second guard.** A file can also change while the game runs, or be unreadable at launch. At eject, a folder file that is
not what slot. last saw is first kept beside it as `<file>.folder-<date>`. This covers the `.srm` as well, which had the
same gap at eject (its launch rules were already right and did not change).

**Choices.** No dates are compared, since sync programs change them. One answer counts for all files of the game. An
unknown difference asks even without a resume point, where the `.srm` takes the folder's: a copy that failed before the
update would otherwise bring an older save back.

## 3. Deep detail
All in `RetroArchStorage.kt`; no native code, no new file format, no new text.
- `extraUse(folder, own, last, resumes)`: the table above, as `FolderCopies.StateUse` (`FOLDER`, `OWN`, `ASK`). `resumes`
  is the `.srm`'s condition (`asked || hasResumePoint`, not `bringsItsSave`), evaluated last because it can read the state.
- `importBeforeLaunch`: plans the extras before anything of the question is applied and throws the existing
  `FolderSaveChanged`. `folderExtras` (was `adoptedExtrasForPairing`) holds the extensions taken from the folder, so the
  cloud state's pairing hash sees the files this launch really uses. USE_FOLDER writes `state-stale.once` unless the
  folder's own changed auto-state resumes or a cloud state is PAIRED. RESUME writes `<file>.folder-<date>` and also puts
  slot.'s own in `FolderBackups`, because a folder state may still resume and replace it.
- `writeSaf`: extras are `printed`; `changedSaveBackup` picks the dated name when the old bytes are not the last
  print, for `.srm` and the extras. Not for an empty file or the cut-off beginning of the new one. Being in `writeSaf`, it
  also covers Share Core Saves' copies; the shared GBA export still refuses to write over a changed file, as before.
- Prints: `FolderSync/<Core>/<stem>.<ext>.seen`, tree and hash; no `own=` line, both sides are compared by content.
- Restore, Import and cloud downloads still go in without a question (adopt marker). New: if the player answers RESUME
  in that same launch, slot.'s own extras stay too and the folder's are kept beside.
- A failed write while applying the choice now counts as "save folder unreadable": the game starts with slot.'s own
  files and nothing is exported. Before, only a log line.
- `SiblingSavesFolder` reads the same prints, so it now recognises extras slot. synced.

**Tests.** `FolderSaveChangeTest` has the decision table and the backup name. The real `importBeforeLaunch` and
`exportAfterSave` were also run off-device on an in-memory document provider, for all four file types: 52 checks failed
before the fix, none after; for the `.srm` at eject 5 failed before and none after. The existing `.srm`/state scenarios stayed green. That harness is not in the repo.

**Known limits.**
- `.rtc` (clock) files and auto-states are not covered by the dated copy at eject.
- `<file>.folder-<date>` copies are not cleaned up, as for the `.srm`.
- After "keep the folder's" in a folder transfer, the next launch of that game asks once more.

**Merged with the shared save names (`NAMES.md`).**
- The "resume point is older" guard is written under the game's private id, not the ROM's address.
- Records are per core and save name; a coded name has its own. When the first copy's folder changes, the record names
  another folder, so a different file asks, as for the `.srm`.
- Clean Up with the coded save as the winner forgets the plain name's records of these files too (`forgetSynced`).
- ROM Sync: with saves "with the ROMs" the kept copies stand beside the ROMs. `*.folder-*`, `*.before-transfer-*` and
  `*.slot-*` are now in the device's ignore rules, like `*.kept-*`; before, they could be pushed as ROMs.
- Off-device, all four file types and the `.srm`: a file changed in the first copy's folder while the other copy runs, the
  question from either copy and its answer for both, a folder that goes and comes back, an unreadable folder, a coded
  name beside the plain one, Clean Up into the other folder.

## Needs a device
1. Neo Geo Pocket: play, save, eject. Replace `Game.flash` in the folder with one from another device. Launch: the
   question appears. Try both answers; the other file is in the folder as `.folder-<date>` (resume) or in slot.'s backups.
2. The same with a Neo Geo memory card (`.mcr`) and with RACE (`.ngf`).
3. Play and eject several times with no outside change: never a question, no `.folder-` files.
4. First launch after updating from 3.2.0 with matching files: no question.
5. For a `.srm` game and one of the above: replace the file while the game runs, then eject: the replaced one is kept as `.folder-<date>`.
