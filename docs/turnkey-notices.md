# Turnkey sync: new and changed messages (3.2.0)

Strings copied from the code. `<Game>`, `<Device>`, `<n>` and similar stand for values filled in at run time; long titles are cut to fit the line. Background: [turnkey-sync.md](turnkey-sync.md). Not seen on a device.

## New notices (top of the screen)

| Line 1 | Line 2 | When |
|---|---|---|
| `Offline: cloud not checked` | `slot syncs when you're connected` | no network |
| `Tailscale isn't connected` | `Trying to start it` or `slot syncs once it's connected` | tailnet server, VPN down |
| `The server isn't answering` | `slot keeps trying` | no answer |
| `Connecting Tailscale` | | while waiting for Tailscale |
| `The Tailscale app isn't on this device` | | OPEN TAILSCALE, app missing |
| `Cloud saves restored` | `<n> games` | several downloaded games got their saves (one game: `Cloud save restored` / `<Game>`) |
| `Save state restored` | `<Game>` | downloaded game with a state and no save |
| `Save states restored` | `<n> games` | same, several |
| `Cloud Saves is set up` | `<n> down, <n> up`, or `<n> down, <n> up, <n> need(s) your choice` | first sync of an Automatic setup |
| `Saves are up to date` | | first good run after the server was away, nothing owed |
| `<n> need(s) your choice` | `Library > Saves > Cloud Saves` | same, something waits |
| `Resuming from <Device>` | `<time>` | a newer moment was taken at launch |
| `<Device> played on since` | `Eject to choose` | newer moment found while playing, Wait for Cloud Check off (back from sleep: a page since 3.3.0) |
| `Save state is for <core>` | `This device uses <core>` | state exists only for the other core |
| `Downloading the save state` | | launch is fetching a state |
| `Can't read the ROM folder for <SYSTEM>` | `Library > ROM Folder` | Server Library |
| `No ROM folder yet` | `Library > ROM Folder` | Sync Now, no folder and no Auto-sync system |
| `Not enough space` | `<size> needed, <size> free` | Sync Now, nothing fits |
| `Couldn't open Tailscale` | | ROM Sync page |

## Changed
- `Resuming from the cloud state` is replaced by `Resuming from <Device>` / `<time>`.
- A failed Sync Now says `Server can't be reached` with the cause as line 2 (`No network connection`, `Tailscale isn't connected`, `The server isn't answering`, `Sign-in failed`, `The server sent an error`).
- ROM Sync status line: `Last sync failed <time ago>: <cause>`.
- BACK on any launch question gives the existing `Launch cancelled`.
- Options note for Automatic: `Automatic: syncs when slot starts or comes back, and after an eject.` New: `On: slot asks Tailscale to connect when the server needs it.` / `Off: slot never starts Tailscale.`
- `First sync pending: Sync Now shows its plan.` now shows in Manual only.
- test15: status line `New account: old sync records not cleared, not syncing`, with the cross icon, when the records of the account before could not be cleared. No other new text: the SAVE FOLDER page (a newly chosen states folder) and `One device played on from a save state since the last sync.` (now also with Sync Save States off) are the existing ones. After CANCEL SYNC the icon is the plain cloud while something is unsent.

## Notification
Title `slot. sync` (the old ROM one said `ROM Sync`; its channel is replaced by `Sync`). One line:

| Work | Line |
|---|---|
| Upload | `Sending <Game> (save)` / `Sending <Game> (save state)` |
| Download | `Getting <Game> (save)` / `Getting <Game> (save state)` |
| Listing | `Checking for newer saves` |
| ROM check | `Checking ROMs` |
| ROM transfer | `<transfer words> · <Game>` |
| Waiting | `Waiting for a connection` / `Waiting until you eject` |
| Between two tries | `Syncing saves` |

While the line is about ROMs it has `Pause` or `Resume`, and `Cancel`.

## NOW line
Cloud Saves uses the lines above, or: `Not synced yet`, `Tailscale isn't connected`, `The server isn't answering`, `The server can't be reached`, `The last sync had errors: see Help`, `<n> waiting for you`, `Waiting for another device to send`, `Syncing again soon`, `Not sent yet: press Sync Now`, `The last sync did not finish`, `Everything is up to date`.

ROM Sync uses its transfer lines, or: `Paused`, `Transfers are waiting`, `The last sync failed`, `Some transfers failed: see Transfers`, `Not synced yet`, `ROM Sync is paused`, `Waiting for Wi-Fi`, `Waiting for the charger`, `Everything is up to date`.

## Pages

| Title | Text | Rows |
|---|---|---|
| `KEEP SAVES IN SYNC?` | `slot can get your newest saves whenever it starts or comes back, and upload them when you eject. A save that changed on two devices still asks you first. Now it syncs only when you press Sync Now.` | `SYNC AUTOMATICALLY`, `KEEP MANUAL` |
| `CLOUD SAVE NOT REACHED` | `<cause sentence> <Game> has a save in the cloud and none on this device. Starting now begins a new game. Your cloud save stays, and slot asks before anything replaces it.` | `TRY AGAIN`, `BACK`, `START NEW ANYWAY`, `OPEN TAILSCALE` |
| `CLOUD NOT CHECKED` | `<cause sentence> slot can't tell whether another device has a newer save or save state for <Game>. If both changed, slot asks which to keep.` | `TRY AGAIN`, `START ANYWAY`, `BACK`, `OPEN TAILSCALE` |
| `TWO VERSIONS OF THIS SAVE` | `The save of <Game> on this device and the one in the cloud are different. Starting now plays this device's. Both are kept until you choose. To choose first, go back: Library > Saves > Cloud Saves.` When this device's may be an older one it begins: `The synced save of <Game> is missing on this device. Starting now plays this device's copy, which may be older.` | `BACK`, `START WITH THIS DEVICE'S` |
| `SAVE STATE NOT HERE YET` | `<Device> has a newer moment of <Game> (<time>)` then `It hasn't arrived on the server yet.` or `It couldn't be downloaded. <cause sentence>` | `TRY AGAIN`, `START WITHOUT IT`, `BACK` |
| `TWO SAVE STATES` | `You played <Game> on this device and on <Device> since the last sync. Which moment do you want to resume? The other one is kept.` | `USE <DEVICE>'S`, `RESUME THIS ONE`, `BACK` |
| `SAVE STATE FROM ANOTHER ROM VERSION` | `<the newer-moment sentence>, made with another version of this ROM. It may not load, or behave oddly.` | `START FROM THE SAVE`, `TRY THE STATE`, `BACK` |
| `SAVE FOLDER` (wording as before, shown in more cases) | `Your save folder has a different game save from where you left off in slot.` Also asked when a save or eject state never reached the folder and the folder's file changed since, even if only the state differs. | `USE THE FOLDER'S SAVE`, `RESUME WHERE YOU LEFT OFF` |
| `NO SAVE FOUND` (changed) | adds `Your place here is kept in the autosave backups.` when this device has a newer state; B goes back to the shelf | `USE IT`, `START WITHOUT` |
| `NO ROM FOLDER` | `Auto-sync needs a folder on this device to download into. slot makes one folder per system inside it.` | `CHOOSE ROM FOLDER`, `CLOSE` |
| `ROM FOLDER NOT AVAILABLE` | `slot can't read the ROM folder for <SYSTEMS>. The card may be out, or access was lost.` | `CHOOSE ROM FOLDER`, `CLOSE` |

Cause sentences: `This device has no network connection.`, `Tailscale isn't connected on this device.`, `The server isn't answering. The PC may be off, asleep or restarting.`, `The server's secure connection failed. Its certificate may have expired, or this device's date is wrong.`, and when only another sync held things up, `slot is still syncing another game.`

**Removed:** the launch page `NEWER SAVE STATE` (`USE CLOUD STATE` / `KEEP THIS DEVICE'S`).

## WAITING FOR YOU (Cloud Saves)

| Kind | Reason | Row |
|---|---|---|
| Save | `The save has two versions: choose which one to keep.` | `CHOOSE A SAVE` |
| Save state | `Two devices played on: choose the moment to keep.` | `CHOOSE A SAVE` |
| Save | `A save is in the cloud and none is here. slot asks when you start the game.` | `CLOUD COPIES` |
| Save | `The newest save isn't in your save folder yet. Play and eject once more.` | none |
| Save / Save state | `It could not be sent. Sync This Game says why.` | `SYNC THIS GAME` |
| Save / Save state | `Not sent: no game on the shelf uses it now (<core>).` Opened, it adds: `It is safe on this device. Choose that core again, or put the ROM back, and slot sends it.` | none |
| Save state | `It is not sent before its save is in sync.` | `SYNC THIS GAME` |
| Save state | `The state made at the eject is too big to sync.` | none |
| Save state | `One of the two states is unusually small, so neither replaced the other.` | `CLOUD COPIES` |
| Save state | `The cloud's was made with another version of this ROM.` | `CLOUD COPIES` |
| Polaroids | `This game's room on the server is full: new ones aren't sent.` | none |
| Polaroid | `It is too big to sync.` | none |
| Polaroid | `One from another device finds no free slot here.` | none |
| Polaroid | `One from another device may belong to another version of this ROM.` | `GET IT ANYWAY` |
| Clock | `This device's clock is off, so states aren't taken. Set the time in Android.` | none |

`LEAVE IT` (items without a question): `It stops waiting for you. A newer one counts again.` Empty page: `Nothing is waiting any more.`

## New save question reason
`You played on here from a save state since the last sync.`, `Another device played on from a save state since.`, or `One device played on from a save state since the last sync.`; the cards add `played on from a save state`.

`The synced save is missing here; this device's copy may be older.`; the card adds `may be an older copy`.

## CHOOSE A SAVE STATE, this device's card
When slot can't tell which save this device's state goes with (after RESTORE AUTOSAVE or an undo, for example): `Keep this device's save state of <Game>? It stays on this device and isn't uploaded: slot can't tell which save it goes with. The cloud's state stays there. Your next eject here sends a new one.`

## Added in 3.3.0

Copied from the code. Not seen on a device.

| Line 1 | Line 2 | When |
|---|---|---|
| `<n> game(s) need(s) your choice` | `Library > Saves > Cloud Saves` | new questions, now also for a Polaroid slot |
| `Kept the cloud's save state` / `Kept this device's save state` / `Kept both save states` | `<Game>` | a slot question was answered |
| `<Game> changed meanwhile` | `The next sync looks again` | the answer came too late |
| `Couldn't apply the choice` | `<Game>: <reason>` | the answer failed and the page was left |
| `State is in slot <n>` | `<Game>` | a state was put back from Cloud Copies (slots count 1 to 10; 3.2.0 said 0 to 9) |
| `Kept another save` | `The one in <folder> is in Save Backups` | another copy's ROM folder holds a different save (saves with the ROMs) |
| `<n> old save name(s)` | `Library > Saves > Clean Up Save Names` | once per app version, after a scan |
| `Shader settings reset` | | Shader Settings, Reset to Preset |
| `Set up from your server` | `<n> game(s), <n> save(s)` | guided setup finished |
| `Other device's save is here` | `Start <Game> again` | after Eject and Use That One |
| `Couldn't use the other one yet` | `Library > Saves > Cloud Saves` | the same, but it could not be put in place; both are kept |
| `Not synced: play and eject once more` | `Its newest save isn't in your save folder yet` | Sync This Game after a crash |

The full list of message sites is generated into [menu-unify/TOASTS.md](menu-unify/TOASTS.md)
(`python3 -I docs/menu-unify/tools/toast_inventory.py .`; `--check` fails on a site without an entry). Notices posted
with `SlotNotice.post` (such as the setup's) are not in it.

## test23: a save state that is left alone

Said once per state, at the launch, when the launch had nothing else to say about states. A new cloud state is said again.

| Title | Second line | When |
|---|---|---|
| `Cloud save state not used` | `It belongs to another save` | the cloud's state was made with another save than this device's |
| `This save state isn't synced yet` | `The next eject sends a new one` | it is not known which save this device's state goes with |

The Cloud Saves page shows `STATES LEFT ALONE: <n>, see Help`; Help names up to five games with the reason.

## Didn't Sync (test23)

**For players.** If something could not be synced and will not sort itself out, slot says so once ("1 item didn't sync - See Cloud Saves") and lists it, with the reason, under Cloud Saves > Didn't Sync. Being offline, or a server hiccup, stays quiet unless it is still failing a day later.

**Engineer level.** `SyncProblems.kt` keeps a ledger (`files/SaveCloud/problems.tsv`) of (source, item, reason). It only records what the runs already report; no sync decision changed. Sources: save run errors and skips, save state run errors and skips, the waiting list (without the save/state questions, which have their own notices), downloaded games still waiting for a state, the clock, file names that can't be synced, the cloud server itself, and ROM Sync's failed transfers and Needs You list.

**Technical.** An entry is told once (`take()`). A "retrying" one (`DavFailure.transient`, 412, "changed during ...") shows only when it was seen again 24 h or more after it first was. An entry is closed only by evidence: save entries by that item being transferred or a clean full run, state entries by the game's state being looked at to the end without the line, standing sources by the next snapshot. Closed entries are kept 30 days so a permanent one that returns (also after a restart) is not told again; it is still listed.

Not covered: a ROM Sync check that fails before it queues anything; ROM Sync items when cloud saves are not set up (the list lives on the Cloud Saves page); failures in the launch-time prefetch and check (they have their own notices, and the next full run records what is left); a failure while slot is not running is listed the next time it runs.

## Sync review fixes (test23)

**For players**
- Manual save states (Polaroids) synced from another device now load in Game Boy games.
- Restore Autosave no longer loses the file it is restoring from.
- ROM Sync no longer leaves a red icon for a file that turned up on the device after the check.
- A game that slot cannot sync now says why in Cloud Saves, and so does a save state it has to leave alone.

**For engineers**
- Gambatte appends optional cartridge ("Sachen") fields to its save states. A state exported without them did not load; they are now added both when a state is adopted and when it is loaded, so files already synced work unchanged.
- The backup pruner treats `*.part` files as leftovers; the one a restore is reading from is now excluded.
- A download whose target already exists is now "done" if the content hash matches, otherwise it goes back to planning. Failed queue rows that a newer check shows as settled are dropped.
- "Why is this game not synced" is one function, used by the log, the Didn't Sync list and the debug report.
- `RealServerTest` runs the client's uploads against `tools/save-server/save_server.py` on localhost (skipped without python3).

**Deep technical**
- `game.rs`: `current_layout(which, state)` = `add_sachen` for Gambatte, applied in `adopt_retroarch_manual_states` and `load_manual`.
- `AutosaveBackups.restoring` guards the sweep. `RomTransfer.alreadyThere()` returns Done or Replan; `RomQueue.add(item, planStarted)`, `RomQueue.dropSettled(paths)`.
- `CloudLayout.whyLeftOut(core, stem)`; `StateLeftKind.NO_DESCRIPTION` (`said-nodesc`) after 10 minutes, measured on the server's clock.
- `tools/slot-roms/slot_roms.py` `check_device()` refuses a near-miss spelling of a known device name and warns on an unknown one. The copy installed on the PC has to be updated separately.
