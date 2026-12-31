# Changelog — slot. for Android

This changelog covers the public releases of slot. for Android, an Android port born on the KONKR Pocket Advance (formerly slot. for KONKR Pocket Advance). Earlier development experiments are preserved in Git history.

## v3.3.1 (2026-12-30)

Six-button pads work without setup, you can hide the shelves you don't want, and Android apps can have a shelf of their own. The owner approved this release. Six-button pads passed the owner's check on a Retroid Pocket Classic; hiding systems and the APPS shelf were not checked separately on a device. Overview at three levels: [docs/release-3.3.1.md](docs/release-3.3.1.md).

### Six-button pads (C and Z)

- **Mega Drive:** the game's A, B, C, X, Y and Z are the pad's own. On the handheld's own controls this starts once C or Z has been pressed one time.
- **SNES, GBA, PlayStation:** Z is the heavy punch shoulder (L, L, R1) and C the heavy kick shoulder (R, R, R2). The C / Z row in Controls can change or turn this off.
- A choice you already made in Controls is kept.

### Shelf

- **Hide a system:** START → Settings → Interface → Shelves. Its games also leave Recents and Favorites on this device. No file is touched, and showing it again brings everything back.
- **APPS shelf:** press X on an app in Apps (X SHELF). Marked apps appear on one APPS shelf, after Favorites, each as its icon on a square case. A opens it.
- Details: [docs/hide-systems-app-shelf.md](docs/hide-systems-app-shelf.md), [docs/controls.md](docs/controls.md).

### Known issues

- APPS shelf icons are drawn again each time slot. comes back to the front.
- With every system hidden, Cart Studio says "No games yet".
- The "access expired" folder message may overlap an app case.
- PlayStation L3 and R3 are dropped by the Controls layouts (older than this version).
- PlayStation: releasing Z while the real R1 is held also releases R1.
- Archived games are read from .zip only; .7z is not read.

## v3.3.0 (2026-12-28)

One save per file name, the same Polaroid slots on every device, and Set Up From Server. The owner playtested and approved this release; the items below were not each checked separately on a device. Overview at three levels: `docs/release-3.3.0.md`. Things to try: `docs/round-b-spec/PLAYTEST.txt`.

**Before you update:** take a server backup, and update every device. If a game is in two All Systems folders, read the "Fixed" line under Save names first.

### Shelf

- **Clean Up ROMs** has a **Select all** checkbox above the list. Removing still asks first, and games changed on this device are still kept.
- **A faster sync after wake.** The save state sync now looks at each state folder once and leaves a game's save files alone when it has nothing to do; before, it asked about every file of every game. What is sent, fetched or asked is unchanged. A state file changed outside slot during a sync may be noticed one sync later. The Debug Log now times each sync. No speed-up was measured. Details: `docs/cloud-states.md`, section 10.
- **Labels: an interrupted or offline try is no longer a failure.** A download cut short by leaving slot is not remembered as "no label"; a pass that runs before the network is up retries after 10, 30, then 60 seconds, or when slot is back in front; a busy server is asked again after 10 and 30 seconds; and when the disc cover site fails, the LaunchBox box is used. Details: `docs/late-labels.md`.
- **Keep Screen On.** A new MENU row holds the screen on until the device next sleeps, for long syncs and downloads. It is not saved as a setting; the row reads Let Screen Sleep while it is on.
- **Sync Now shows what it is doing.** A new DETAILS row lists what runs now or why nothing moves, what is still queued (saves, states, game transfers), and the last 15 sync lines of the log. It updates about once a second and changes nothing. The log now has a line for each finished upload and download. Details: `docs/cloud-saves.md`, section 14.
- **Sync Now on the MENU.** The second row syncs saves and states, then ROMs, on one page with one status line; X cancels what has not started. It keeps to Wi-Fi Only, Only While Charging and Pause and turns no system on. About is now reached by scrolling. It says "up to date" only when everything was looked at: save states that could not be checked, items that went to Didn't Sync and failed game transfers are named, and when nothing moved but something will be tried again it says `Saves: N left for later`. ROM Sync's "Check Now" row is renamed SYNC NOW: unlike the MENU row, what it queues still downloads on mobile data and off the charger. Retry, Resume and the Server Library's Get do the same for the game you chose, and none of them lets other queued files through any more. With nothing queued, ROM Sync no longer says "Everything is up to date" when it is paused, or when Wi-Fi Only or Only While Charging has kept it from checking for ten minutes. Details: `docs/cloud-saves.md`, section 14.
- **Fewer requests in a sync of save states.** A game with nothing to send or fetch is now judged from its folder's list instead of being asked about one by one, and several library changes in a row (ROMs deleted one by one) start one sync, 5 to 20 seconds later, instead of one each. Not timed. Details: `docs/cloud-states.md`, section 9.
- **Labels do less repeated work.** One name list is downloaded once instead of twice, a network flicker no longer starts a pass with nothing to do, and a disc or cartridge already read is not read again while slot stays open. The Debug Log now times each step. No speed-up has been measured. Details: `docs/late-labels.md`.
- **Debug Log: Fast Forward sound summary.** When a Fast Forward ends, one line says whether the sound switch was on, how it was played and how much audio reached the speaker, to track down a silent Fast Forward.
- **Delete a game from this device:** SELECT on a game, then L1. It asks first, starting on Cancel, and warns when no other copy is known. When identical copies of the game are in several folders, a tick list asks which copies to delete; nothing is ticked at the start. All discs go; saves and states stay. Your server keeps its copy, and ROM Sync does not download the game again until you use Get.

### Saves

- **A save state one device never finished uploading no longer blocks the others.** After ten minutes, a device with a newer state for the same save keeps a copy of the unfinished one on the server and puts its own in place. When that can't be done safely because the server gives no way to check, the game is listed under Didn't Sync. Details: `docs/cloud-states.md`, section 9.
- **No silent sync failures.** Cloud Saves has a Didn't Sync list with the reason for each item that could not sync and will not sort itself out, and slot says so once. A state left alone on purpose gets its own notice.
- **Fixed:** a name containing ".." now syncs; a rejected "newer state is coming" announcement to the server; an entry stuck on "look for save again"; Restore Autosave and Gambatte Polaroids from another device; labels for WonderSwan and Neo Geo Pocket retry by themselves, and "Saving labels" no longer stays on screen.

- **Fixed: Save Backups could look in the wrong system for some zipped games.**

### Fixed

- **Zipped Game Boy, Game Boy Color, Game Boy Advance, Neo Geo and Disk System games now sync their saves and states.** They were left out: nothing went up at eject or Sync Now, and Save Backups said "No saves kept for this game". Open slot. and run SYNC NOW after updating.

### ROM Sync

- **A request from the PC ends when you cancel its downloads.** It showed "queued" for ever; it now shows failed, "cancelled on the device". The same goes for a request whose downloads are no longer in the queue.
- **No more busy loop.** When the queue runs and nothing moves, slot now waits one second before it tries again.
- **The Server Library fits small square screens:** one list, L1/R1 change the system, START opens the actions. Larger screens are unchanged.
- **Debug requests (off by default):** your PC can ask a device for its status and Debug Log. Needs the new save server.
- **Every system now starts Off.** Systems you set keep their setting. A system you never set is Off after the update: its games here are not updated and new ones are not offered for upload until you turn it on. Tap order: Off, On demand, Auto-sync.

### Save names and copies

- **A game's save and states go by its ROM's file name wherever the file is.** The same game in two folders, moved, or on another device is one save. No more new "Name [1a2b3c4d]" names. A hack needs a file name of its own, or it shares the original's save.
- The same name on two systems that share a save folder (Game Boy and GBA, NES and Disk System): the second one started gets the system in its save name, like "Tetris [GBA]".
- Saves that still have a coded name keep it until you run **Library > Saves > Clean Up Save Names**. slot. tells you once if there are any.
- **The same game in two ROM folders shows once** when the files are identical. A different version with the same name keeps its own cart, with its folder's name on the label. A different save in another copy's folder (saves with the ROMs) goes to Save Backups, and you are told.
- **Fixed (3.2.0):** a game that was in two All Systems folders had "(folder)" in its save name inside slot., so its save never reached the save folder or the cloud. After the update it goes on where you left it, with its resume point and Polaroids; there is nothing to run. An older save of the same game goes to Save Backups, and slot. tells you. If the save folder (from elsewhere) or the cloud has a different save of it, slot. asks before anything is replaced.

Details: `docs/save-names.md`.

- After the update, Cloud Saves waits for the first scan of your games, so that nothing is synced under a name that is not settled yet. Sync Now waits too, and can be cancelled.
- Neo Geo Pocket: the resume point and Polaroids of both cores (NeoPop and RACE) come along.
- Clean Up Save Names: "Keep the Plain Copy" keeps the plain save also when only the save folder has it, and slot. asks at the next start when the save folder and slot. have different saves. A game whose sync was paused stays paused.
- Saves with the ROMs: a save that was downloaded comes along when you move the game's ROM to another folder before you start it.
- Saves with the ROMs and Cloud Saves: when a game's saves come from another folder than at the last sync (its first ROM folder is gone, or a new one comes first) and an older save is there, slot. asks instead of uploading it over the newer one, also with Share Core Saves and for a game whose sync was paused.

### Cloud Saves

- **Fixed: Neo Geo and Neo Geo Pocket saves come down from the cloud.** They were uploaded, but another device (or a fresh one) never got them, and Save Backups could not put them back.
- **Fixed: after a crash or an empty battery in the middle of a game,** a newer save from another device could be replaced without a question. slot. now brings the save of the interrupted game to your save folder first and asks which of the two to keep. The same when you choose "Resume where you left off" over a downloaded save, also when that start was interrupted. When no other device played on, nothing is asked and the save goes up.
- **Back in a game you left loaded** while you played it on elsewhere: the game pauses and slot. asks. **Eject and Use That One** gets the other device's save and resume point (this one's go to backups); **Keep Playing Here** changes nothing, and slot. asks after you eject. This works in Manual too, without save states, and when the network comes back a little later.
- The clock file (`.rtc`) goes with its save and is never asked about by itself.
- Nestopia: the saves of Disk System games (`.sav`) are now copied to the save folder, backed up, exported and synced.
- An answer about one save file no longer lets another file of the same game go up unasked.
- A cloud save is put in place completely or not at all when a download fails, also at the start of a game.
- Without a save folder: a new clock from the cloud no longer sets your resume point aside.

- The Sync Report names what was left alone, and why.
- Fixed: Help was cut off at the bottom of small screens during a sync.

Details: `docs/cloud-saves.md`, sections 12 and 13.

### Save states

- **A Polaroid keeps its slot on every device:** overwrite a state on one device and the same slot follows on the others. The state it replaces stays on your server. Deleting a state on one device still leaves it on the others.
- A slot changed on two devices is asked about in **Cloud Saves > Choose Saves**: keep the cloud's, keep this device's, keep both (when a place is free) or decide later. A question stays listed while the answer can't be carried out yet.
- **Cloud Copies** shows the states slot by slot, with the earlier ones of each slot, however many a game has; the rest show as Other State. Putting one back asks which slot it goes into.

Details: `docs/cloud-states.md`, section 8.

### Saves in your folders

- **Neo Geo and Neo Geo Pocket saves from another device are no longer overwritten.** A newer `.nv`, `.mcr`, `.flash` or `.ngf` file in your save folder is used, or slot. asks which to keep. The other one is kept.
- **A save that changes in your save folder while you play is kept** when you eject, for every system, as `<file>.folder-<date>` (not the `.rtc` clock file).
- **ROM Sync ignore rules (side effect):** `*.folder-*`, `*.before-transfer-*` and `*.slot-*` are now ignored on the device, so slot.'s copies of saves are not uploaded as ROMs. A real ROM with one of these in its name is not synced either, unless a `!` rule brings it back.

- **Skip games on one device:** a `.slotignore` file under `_devices\<device name>\` in the PC's ROM folder holds rules for that handheld only, for example no PS2 on a small one. Nothing is deleted, and the server needs no update.
- **Clean Up ROMs** leaves a game whole when an ignore rule skips one of its files.
- **Fixed, Share GBA Saves:** after "Resume" at the question about a changed save in the folder, slot.'s save is copied to the folder again when you eject.

Details: `docs/saves-export-backups.md`, section 5.

### ROM Sync

- **A ROM you changed or replaced on the device is never renamed or replaced unasked.** Before, Auto-sync, Sync and Set Up From Server renamed it ("Game (from odin3)") and put the server's older copy back under its name, so the save stayed with the old copy. Now both copies are left alone and the game is listed under **Library > ROM Sync > Sync Settings > Needs You**. To keep both, use Get in the Server Library; it says what happens and asks first.
- A game you did not touch still follows the PC by itself.
- When you keep both, this device's copy is uploaded only after you allowed uploads for that system. In a system where you chose "Keep on this device only" it stays on the device.
- **Files of other emulators are not synced as ROMs:** saves and memory cards (`.sav`, `.eep`, `.sra`, `.mcd`, ...), states (`.ss1`, `.st0`, ...), cheats, patches (`.ips`, `.bps`, `.xdelta`, ...), `SAVEDATA/` and `PPSSPP_STATE/`. Copies already on the PC stay there. A `!` rule brings a kind back.
- **A big ROM that got a new date on the PC is listed under Needs You** (over 64 MB, same size, no difference found). slot. can't tell a patched file from one that was only copied to another drive, so it downloads nothing by itself: moving your library does not make every device fetch it again. If you patched the game, use Get in the Server Library; it keeps its name and its save. When slot. does see other content and you did not touch the game here, it still updates by itself. This works for changes made after the first check with this version.
- **Sync This System** reads the server's list again when it is older than five minutes, and stops when it can't. Get still works with an old list.
- Server: temp files left by a killed upload are removed at the next start.

Details: `docs/rom-sync.md`.

### Setup, sound and shader

- **Library > Set Up From Server** sets up a device: server, check, ROM folder, what to get, progress. A build with a server address also shows it on a fresh install. It starts on the games you have saves for. Games appear on the shelf during a long download (every 10 games or 10 minutes), not only at its end. Details: `docs/guided-setup.md`.
- **Fast Forward sound:** where Android refuses its pitch-keeping stretch, slot. now stretches the sound itself, so it no longer plays at a raised pitch. Fast Forward Sound keeps its default (Off on new installs). Details: `docs/ff-audio-stretch.md`.
- **Shader Settings (personal builds only):** the Custom shader has a page for vignette, spotlight, mask, halo, bloom, gamma, temperature, saturation and NTSC artifacts, per system and per game, with Reset to Preset. Details: `docs/koko-mode-s.md`, section 4.

### Known issues

- **Fast Forward sound can be silent** although Fast Forward Sound shows On. The cause is unknown. Turning the row Off and On again fixed it the one time it was looked at. The Debug Log writes one `FF audio summary` line after each Fast Forward; please send it if it happens.
- A ROM renamed on the PC is a new game: it starts with an empty save, and the save stays under the old name. Rename the file back to get it.
- The same file name on Game Boy and Game Boy Advance (or NES and Disk System) is one save until one of the two is started on the device.
- A save state much smaller than an unfinished one on the server does not replace it, and the game shows only under States Left Alone.
- The questions about two saves do not always name the other device, and show the server's time.
- Needs You (ROM Sync) has no "leave it like this".
- A label already marked "no label" by the old interrupted-download fault stays marked: use Rescrape label or Redo All Labels.
- Set Up From Server: B on a finished ROM Folder page goes back to the server form; pick the folder again to go on.
- No sync speed-up has been measured.
- Narrower cases are listed in `docs/save-names.md`, `docs/cloud-saves.md` (12.4), `docs/rom-sync.md` (D11) and `docs/round-b-spec/REVIEW-sync.md`.

### Going back to 3.2.0

- Saves and by-name states are found. Resume states and Polaroid links made or renamed by 3.3.0 are not seen by 3.2.0 (they stay on disk).
- Every other setting stays; the Shader Settings values go at 3.2.0's next save.

## v3.2.0 (2026-12-23)

**Turnkey sync:** saves and save states sync by themselves, and the menus and messages of this fork are rebuilt in slot's style. The entries below down to v3.1.0 are all part of this release; three of them were test builds.

- Saves and states sync when slot starts, comes back or gets a network, and after an eject or sleep. New setups are Automatic; Manual installs are asked once.
- Eject on one device, continue on another. If both changed, slot asks, and keeps both.
- Status icons show what sync is doing and what is waiting for you.
- **Before you update:** take a server backup (`snapshot.bat`). Save states made before sync was set up are sent only after that game's next eject, so you may get a few "which one?" questions at first.
- The server scripts in `tools/save-server` are updated on the PC, separately from the app. The app update does not require it.
- **Limits:** if a device has no connection after an eject, the others cannot know a newer moment exists. If Android has closed slot completely, what is left is sent at the next start.

Details: `docs/turnkey-sync.md`, `docs/menus.md`.

## v3.1.0-test15 (test build, part of v3.2.0)

The 16 short LOW items of the sync review (`docs/onboarding/REVIEW-turnkey.md`), then a review of those fixes. **Nothing here has been run on a device.** What to try: `docs/onboarding/PLAYTEST.txt`, part 2B.

- **CANCEL SYNC stays cancelled.** It no longer starts again after a minute. What is unsent shows as the plain cloud, and goes out at the next eject, network change, return to slot, or when you leave slot.
- **The check mark is stricter:** after a sync that failed, one game's upload does not bring it back. Manual mode no longer shows endless dots for a failed save download, and its error shows. A stuck account change shows the cross instead of no icon.
- **With Sync Save States off,** a newer cloud save asks before it replaces play that only exists in this device's save state. A game you only opened and ejected within a minute does not ask.
- **A newly chosen states folder** no longer puts an older state from that folder over slot's own without asking. SAVE FOLDER asks once per game, only when nothing says which is newer.
- **A game's clock file (`.rtc`)** is no longer set back at the next launch when its copy to the save folder had failed (Pokémon Gold, Silver, Crystal).
- **After slot is installed again,** the device knows its own earlier "a state is coming" note and does not wait for it. For this the note carries a hashed install tag (see `docs/turnkey-sync.md`); it only goes to your own server.
- **Tailscale is recognised by short MagicDNS names and its IPv6 addresses** for the message and for starting it. Nothing else changes: plain http is still refused.
- **ROM Sync:** a check skipped for Wi-Fi Only or charging runs at the next chance, and a request from the PC uses a server list that is at most 5 minutes old (it was up to two days).
- **Smaller:** games that wait for your answer stay under WAITING FOR YOU after a sync that was cut short; the mark of a save that never reached its folder is stored before Android can end slot; a core that takes over a minute to start is still a launch; save-state backups of "Super Mario Bros" are no longer cleaned up with those of "Super Mario Bros. 3"; running out of memory during a sync ends it as an error instead of dots forever.
- **From the review of these fixes:** pressing CANCEL SYNC and leaving slot right away sends what is unsent every time, not only when the cancelled sync had already ended; a slow frame long after a failed launch no longer counts as "a game is starting".

## v3.1.0-test14 (test build, part of v3.2.0)

Fixes from an independent review of test13's sync (`docs/onboarding/REVIEW-turnkey.md`: 7 high, 11 medium), then a second review of the fixes together. **Nothing here has been run on a device.** What to try: `docs/onboarding/PLAYTEST.txt`.

- **An older or half-written save never replaces a newer cloud save by itself.** If the synced save is missing from your save folder, or only partly there, slot asks. Losing access to the ROM folder is an error, no longer a switch to slot's own copy.
- **TWO VERSIONS OF THIS SAVE:** a game whose save changed on both devices no longer starts without a word. Go back and choose, or start with this device's; both are kept.
- **Restored and undone save states are not sent to other devices** as if they went with your current save. They stay here until your next eject. The question page says when a state stays on this device.
- **RESUME WHERE YOU LEFT OFF keeps the folder's save** beside yours (`.folder-` and the date), also when only the save state had failed to copy. If another emulator played on after a good copy, slot keeps its own older save too.
- **A clock that was set back no longer hides a save or state that never reached the folder.**
- **A power cut during a download or a copy:** saves are really on the storage before slot counts them as synced, a cut-off state is put right at the next look, and a damaged file in the folder no longer blocks later copies.
- **The check mark means it again:** not after a sync that was cut off, had no time for save states, or left the save of a game that is no longer on the shelf (listed under WAITING FOR YOU, for example after a core switch).
- **The ! stays visible when the server is away.** An expired certificate is named as such, not as Tailscale or the PC being off.
- **Eject and sleep on a slow card:** slot stays awake until the copy and the uploads are over.
- **A Polaroid is only replaced when its state is on the server now.**
- **First start after the update:** a save state from before sync was set up is not sent until that game's next eject, and slot asks if the cloud has another one.

## v3.1.0-test13 (test build, part of v3.2.0)

Turnkey sync. Checks was green on `71d518c2`. **Nothing here has been run on a device or on the server PC.** Details at three levels: `docs/turnkey-sync.md`; new and changed messages: `docs/turnkey-notices.md`.

- **Saves and save states sync by themselves** when slot starts, comes back or gets a network, and after an eject or sleep. New setups are Automatic; Manual installs are asked once. Wait for Cloud Check is on by default.
- **Eject on one device, continue on another:** a newer moment is taken at launch, or slot says why it can't be. A save is not replaced by itself over play that only exists in a save state.
- **A save or eject state that never reached its folder is no longer rolled back** by the folder's older file (failed copy, or slot closed before it ran). slot keeps its own, and asks on SAVE FOLDER if the folder's changed too. A copy that breaks off puts the older file back.
- **A game started because its folder couldn't be read is reported at eject and sleep,** so an uncopied save is not synced until a copy works.
- **Launches that stop before the game** (BACK, an error) no longer leave notes for the next one, and uploads are held while an eject is still being copied.
- **A downloaded game brings its save,** and a launch with no save here asks the cloud.
- **Three messages for no network, Tailscale off and a silent server.** slot asks Tailscale to connect (Start Tailscale, on by default).
- **Status icons show the work,** with a NOW line, WAITING FOR YOU, and one silent notification while slot finishes sending.
- **ROM Sync** retries by itself, updates games already here in On demand, accepts other folder names for a system, and says when there is no ROM folder or no space.
- **Server (`tools/save-server`, updated on the PC separately):** a watchdog task, a read-only `check-server.ps1`, and a boot task with no 72 hour limit.
- **Limits:** if a device has no connection after an eject, the others can't know a newer moment exists. If Android has closed slot completely, what is left is sent at the next start.

## v3.1.0-test12 (test build, part of v3.2.0)

Fixes from an independent review of test11's menus and messages (`docs/menu-unify/REVIEW-FABLE.md`). **Not yet seen on a device.**

- **You are told when a sync replaced a save on this device:** "Cloud save replaced this device's", with the game and where to undo it. It waits until you have seen it, also when the same sync has a question or ran out of time. A normal download of a newer cloud save is told too; it used to be silent. The full sentences are in the Cloud Saves page's Help (Y).
- **Cancelling a launch says "Launch cancelled",** not that the game is broken.
- **A short message is no longer lost because another one was still showing.**
- **Launch questions ignore A for the first 0.6 seconds,** so an impatient second press can't answer them. B and the D-pad work at once. The starting row is unchanged.
- **After CHOOSE A SAVE the message says which copy was kept,** not "Done".
- **Cancel Sync is the X button** of the Cloud Saves page, no longer the Sync Now row, so a double press can't stop the sync you just started. It is not offered while your choice between two saves is being applied, and a choice cut short by the Sync Timeout stays open instead of being called out of date.
- **Save Backups messages are short,** and say what to do next.
- **Menu paths in messages are the real ones** (for example Library > Saves > Cloud Saves). Undo a replaced save in Save Backups > Backups.
- **The Debug Log hides your save server's name however it is written, and all IP addresses.**
- A page that is working can no longer get stuck if its result page fails to open.
- Answering an out-of-date save question no longer closes a newer one about the same game.

## v3.1.0-test11 (test build, part of v3.2.0)

Menus and messages, on top of everything under v3.1.2 below. **Not yet seen on a device.** Details at three levels: `docs/menus.md`.

- **The fork's own pages now look and work like slot's menus:** Cloud Saves, Save Backups, Export / Import Saves, Clean Up Save Names, ROM Sync, Clean Up ROMs, folders, updates, sign-in. Values are on the right and change with left / right, one line explains the row you are on, Y opens longer help, and B goes back to the row you came from.
- **Library is shorter:** Saves and ROM Sync are pages of their own.
- **Messages are one or two short lines at the top of the screen.** A problem stays until you have seen it. Imports, syncs, clean-ups and folder copies end on a page with the counts.
- **CHOOSE A SAVE and CHOOSE A SAVE STATE open on this device's card,** which asks once more, instead of on KEEP CLOUD. Words, order and what each answer does are unchanged.
- **Safer starting rows:** Reset to Fresh Install and every restore or delete start on CANCEL; an import that would replace a save starts on SKIP EXISTING; an accidental second press of A never answers the next question.
- **New pages** when an emulator is missing (with its store page), a game or core can't start, or damaged settings were repaired.
- **"Launch Check Budget" is now "Launch Check Wait".** The setting is the same.
- **The Debug Log no longer names your save server.**

## v3.1.2 (not released by itself; part of v3.2.0)

Kotlin is built by CI only (not built locally) and nothing below has been run on a device. **The server part (`tools/save-server`) is updated on the PC, separately from the app:** copy `save_server.py`, `romsync_common.py`, `prune_versions.py` and `snapshot.py` together and restart. A brand new, empty ROM folder needs one start with `--roms-init` (or put a game in it first).

### Games, controls and shaders

- **If slot hits an internal error while drawing, it saves your game before closing.**
- **A SAVE FAILED menu when Save and Eject cannot write** (SD card full or pulled): **Retry**, **Cancel** (back to the game menu) or **Eject Without Saving**. Nothing is thrown away unless you pick the last one.
- **With changed hotkeys, SELECT and the Hotkey Button no longer stay "held"** after a menu or an eject.
- **The Hotkey Button can be more buttons:** B, C, X, Y, Z, L1, R1, L3, R3, SELECT or START (Settings > Controls > Hotkeys > Hotkey Button, press A, then the button). If you choose L1 or R1, that button stops doing its usual L1 / R1 shortcut.
- **Six-button pads: C and Z can be mapped**, and other systems' Controls get a C / Z shortcut row while such a pad is connected (not PlayStation).
- **Custom shader: Y ("Use for All") makes the shown preset the default** for every system you have not picked a preset for.
- **The Shader row names the Custom preset** (for example "Custom: TV NTSC") instead of only "Custom".

### Labels

- **Neo Geo Pocket and WonderSwan carts: old box art no longer lingers.** It is cleared from the shelf at once, stays cleared after a restart, and R1 (Rescrape label) no longer puts it back. A label you picked yourself is never touched.
- **A game keeps its label when you move it,** or remove its folder and add it again, without downloading it again (your own picks included). The game counts as the same when system, file name and size match; a renamed file counts as a different game.

### Saves and Cloud Saves

- **Import Saves "Overwrite older only" no longer trusts the date alone.** It replaces a save only when the file's copy is at least 2 minutes newer and does not look blank, much smaller or a different size. Anything doubtful is kept and listed with both sizes and dates; "Overwrite all" still replaces it, after a backup. A save that changes while the import screen is open makes that game be skipped.
- **A power cut is much less likely to leave slot's notes about your saves empty.**
- **Clean Up Save Names** also looks in the other Game Boy system folders (and NES / FDS) before giving a game its plain save name back, and asks if a save is there.
- **CANCEL SYNC** also stops syncs waiting their turn, and works while the server's name is still being looked up.
- **Starting a game with an unreachable server waits for one LAUNCH CHECK BUDGET,** not two.

### ROM Sync

- **Clean Up ROMs warns you first** when the server suddenly lists almost none of a system's games (an unplugged drive).
- **Very large games with no file date on record** can be recognised as unchanged again.
- **"Not now"** waits 24 hours, or until the new files change, before asking to upload again. Sync This System still always asks.
- **Cancel works while ROM Sync is waiting to retry** after a network problem.

### Server (`tools/save-server`; works with the 3.1.0 app)

- A save upload that does not say what it replaces is refused, so another tool cannot overwrite a save blindly (`--allow-unconditional-saves` restores the old behaviour).
- An unmounted ROM drive that leaves an empty folder behind is reported as unavailable, not as an empty library (`--roms-adopt` after moving the library on purpose).
- On Windows, an upload no longer fails because something else had the file open for a moment.
- Old save copies are cleaned up by the PC's clock, not the handheld's; listing a folder of new games answers without waiting for them to be hashed; the NTFS short name of the ROM folder is refused too.

### Internal

- The Checks workflow also runs Android Lint and keeps its report (it never blocks a build).

## v3.1.1 (not released by itself; part of v3.2.0)

- **Fix: a controller no longer drops to Player 2 mid-game.** After the game library was rescanned, slot forgot which controllers were connected, so Follow Menu Pad could move Player 1 to the built-in controls and leave your pad on Player 2. The list is now kept, and ports already swapped this way are put right once after the update (only with Follow Menu Pad on: Player 1 goes back to the built-in controls, and the next menu press on your pad takes it). The Debug Log now records controller changes. Not yet confirmed on a device. Details: `docs/controller-list-fix.md`.
- **Pocket carts: a translated or hacked WonderSwan / Neo Geo Pocket game wears the original game's scan (personal build).** A cart whose checksum matches no official dump (a fan translation, hack or renamed dump) is matched by its file name against the official game list; when a name is close enough and the personal build holds that game's scan, the cart shows it and the shelf adds the file name (it is another dump's label). Close revisions of one game are tried together; a name that is not close stays a text label. On Andrew's 52 WonderSwan files this matches 45 (the other 7 have no scan or no close name). The public APK holds no scans and never runs this. Details: `docs/ws-ngp.md` (Labels, title match). Tested offline on pure-JVM `ArtGuess` + `PersonalLabelsTest`; the on-device flow is not tested yet.

## v3.1.0 (2026-12-20)

Kotlin is built by CI only (not built locally). What was run on a device (an Odin 3 Portal handheld, personal test builds): ROM Sync in the test3 and test4 builds and a subset of the device checklist in test5; WonderSwan pocket-cart labels and the Saturn region fix in test6. **Not verified on a device:** the ROM Sync fixes below beyond those checks, and Neo Geo Pocket labels (see Known issues). Overview at three levels: `docs/rom-sync.md`; device test list: `docs/rom-sync-spec/device-checklist.md`.

- **ROM Sync (new).** Keep your ROM library on the PC and let slot browse it, fetch from it and send new games back, using the Cloud Saves server and account. The PC is the master and the server never deletes. New Library rows **ROM Sync** (per-system Auto-sync / On demand / Off, Wi-Fi only, charging only, ignore rules, removed-here and keep-here lists), **Server Library** (browse by system, search, Get, Fetch Missing, Sync This System, size and free-space check, pause/resume/cancel) and **Clean Up ROMs** ("No longer on the server"); a status-bar icon while transferring. Downloads resume, pause while a game runs, and keep both copies on a conflict.
- **ROM Sync test5 fixes (app).** A `.cue`/`.gdi`/`.m3u`/`.ccd`/`.mds` sheet now waits until every data file of its game is done: a bin that is paused, failed (server full, refused size, three network failures) or cancelled holds its sheet ("Waiting for its data files") or fails it, so a lone cue never reaches the server or the shelf. Clean Up never offers or deletes a game changed on this device since it was synced. A kept download part records the server copy it came from and is continued only for that same copy. A `missing` request no longer renames conflicting games; a Server Library conflict rename no longer leaves the game to be read as "removed here" when its download fails. The Server Library and Auto-sync share one folder rule and scan (a second All Systems folder no longer causes duplicates). State files are written with fsync before the rename. Leaving slot mid-game clears "Paused while playing"; network retries start again once bytes move. Round 2: Clean Up treats a big file (sampled hash) whose date changed as changed, removes a game whole or not at all, and refuses to list or remove anything in a ROM folder it cannot read (card out, access lost); an `.m3u` waits for its `.cue` files and fails if one is cancelled or dropped; a download that keeps losing its part file no longer retries forever. Not yet verified on a device.
- **Server (`tools/save-server`).** Serves `/slot-roms/` beside `/slot-saves/`: Range/If-Range, resumable create-only uploads, content-hash ETags (`samp1` for files over 64 MiB), `/roms/index.json`, `.slotignore`, a per-device request queue, device status files and a read-only `/roms/` page. New helper module `romsync_common.py`: **copy it together with `save_server.py` when updating a running server.**
- **PC tool `slot-roms` (`tools/slot-roms`).** List, get, missing, sync and `request` (ask a handheld to fetch a game); offline, stdlib only.
- **CI.** The Checks workflow now runs the server, CLI and shared-vector tests.
- **WonderSwan and Neo Geo Pocket carts: a cart with no label scan of its own shows a plain text label.** The box-art guess from 3.0.22 (a box, title screen or snap put on the cart's plastic) is gone for these four systems: it read as the wrong picture on a cart. A personal build can carry real label scans (`assets/personal/labels`, packed after CI by `tools/fork-dev/personal-apk/add_labels.py`; the public APK has none). On the first start after the update the pocket carts are looked at once more: a label the app saved earlier is replaced by a scan, or removed when there is none; a label you picked yourself (Cart Studio) is never touched. Details: `docs/ws-ngp.md` (Labels).
- **Fix: a Saturn or PlayStation disc read by an older reader keeps its region.** A CHD scanned by the earlier reader kept an empty region for good, so an untagged Japanese disc kept the tall US case; the marker is now compared by version (3) and the disc is read again once. Verified on a device (Castlevania SotN and Radiant Silvergun carts).

### Known issues in 3.1.0

- **Neo Geo Pocket carts can still show box art** where an earlier version saved one (seen in test6; WonderSwan carts are correct). The cause is not found. A label you pick in Cart Studio replaces it.
- **ROM Sync:** an empty mount point on a Linux server passes the "ROM root lost" guard; a `samp1` entry with a file date of 0 stays Kept until downloaded again; the NTFS 8.3 short name of the `slot-roms` folder is not ignored; "Not now" asks again at every Check Now; cancelling from the notification during a network-retry wait is not instant; the server hashes big files while answering a listing.
- **Save sync (also in 3.0.23, found by review, not fixed here):** the Kotlin bookkeeping files are not fsynced before the rename; an import with "overwrite older only" trusts the file's date; the same ROM name on two devices can get two cloud identities; an unconditional PUT can replace a save; Windows replace needs a retry; pruning orders versions by the device clock. Planned for a 3.1.x round.

## v3.0.23 (2026-12-18)

- **Refresh Library is the first row of the Library menu** (it was sixth, between Share Saves and Redo All Labels). The rows below it are otherwise unchanged.
- **Star apps in the Apps drawer.** Press Y (the button that stars a game) on an app to star it. Starred apps show a small star and sit at the top of the list, A to Z, above the other apps, which stay A to Z. Press Y again to un-star. Stars are kept on this device only. Kotlin is built by CI only; not verified on a device.

## v3.0.22 (2026-12-16)

- **Fast Forward sound starts Off on a fresh install** (it was On). Existing installs keep their setting. The time-stretch that would keep the pitch down is parked.
- **Custom (koko) shaders start on koko TV NTSC** until you pick a preset (it was the first one, koko Light).
- **Curvature row for Custom shaders.** In a paused game's Screen page, Custom now has a Curvature row: Preset (the preset's own), Off, Faint, Very Light, Light, Medium, Strong. It sets koko's curvature switch and its Warp X/Y. One setting for every system. Details: `docs/koko-parked.md`.
- **WonderSwan and Neo Geo Pocket carts now get labels.** Their carts never did: no official-name list existed for either system, so every cart was logged as a "network error" and asked about again at each launch (60 carts in one log). The No-Intro lists for WonderSwan, WonderSwan Color, Neo Geo Pocket and Neo Geo Pocket Color are now used (a Color cart can match its mono sibling's list and back), and the guessed game's label is its libretro-thumbnails box art (title or snap screen when there is none). A system with no list at all is now a final "not found", not a retried network error; real network failures still retry. Kotlin is built by CI only; not verified on a device. Details: `docs/ws-ngp.md` (Labels).

## v3.0.21 (2026-12-16)

- **Cloud saves: a separate status-bar icon for "server unreachable".** The cloud in the status bar now shows a cloud-off glyph (the cloud broken by a slash) when the last sync could not reach the server at all (no answer, timeout, failed secure connection, or a launch check that timed out). The error icon is now a cloud with a cross: the server answered but refused the login, returned a 5xx, or some files failed. Both stay until a later sync works, are never hidden by waiting conflicts, and follow the light/dark bar ink; priority is syncing, then unreachable/error, then the exclamation mark, then the check. A save-state transfer that fails after an unreachable save sync keeps the unreachable icon. The automatic launch check sets the icon the same way. Kotlin is built by CI only; not verified on a device. Details: `docs/cloud-unreachable-icon.md`.
- **SELECT screen: button hints, and Rescrape label.** The board / core screen now has a second row of hints: **X Names: On/Off** (the file name on the cart) (X already toggled the file name on the cart, but nothing said so), **Y Backups** (hidden on launcher shelves) and the new **R1 Rescrape**, which fetches only the selected game's label again. A label you picked yourself is never replaced (the toast says so), the old label stays if nothing better is found, and the result is a toast. Both rows were moved up slightly (373 / 397) to fit above the slot; the hint texts are short so the row fits the board at full size. Details: `docs/select-screen-prompts.md`.
- **Scraped labels appear on the shelf as soon as they are saved (native half).** A new `nativeLabelChanged` hook marks the cart's picture stale and redraws it on the render workers (in place, no flash and no decode on the GL thread); a picture that was being drawn when the label landed no longer stays label-less. Details: `docs/late-labels.md`.
- **Scraped labels reach the carousel sooner (Kotlin half).** New labels were handed to the shelf one per 100 ms pulse and only after 3.2 s of no scrolling; a cart whose picture was being drawn at that moment kept the label-less picture. Labels are now queued once per game and handed over eight per pulse (the native side redraws them in the background, see the select-screen entry). Games that ran out of tries during a long outage get a fresh set of tries when a later label pass starts (at most 3 times per run, 5 minutes apart). Details: `docs/late-labels.md`.
- **Rescrape one game's label (Kotlin half).** `AutoCartLabels.rescrapeOne(context, uri, platform, force)` fetches again only that game's label, on the right pass for its system; a label you picked yourself is protected, and the old label comes back if nothing better is found. The button is on the select screen.
- **Saturn box art is shown whole.** A scan that is not close to the case's picture window (more than 8% off its shape) used to be squeezed 1.45x and then cut: a whole-box scan with its back lost about half of itself, a square Japanese cover in the tall US case lost its sides. Both Saturn cases (tall US, square Japan) now scale such a scan to fit entirely and fill the rest of the window with the case's own colour; nothing is cut or stretched. Scans of the window's shape (the usual 512x864 front-and-spine one) and every other system keep the front-cover fit. Details: `docs/saturn-whole-box.md`. Not verified on a device.
- **Narrow-screen logo strip.** For a 4:3-ish screen (4:3, about 1.28-1.46:1), where neither Watomsk's side frame nor the band under the picture fits, the picture (at Original Ratio) now shrinks about 6.5% and a thin one-line system logo strip goes under it: PlayStation, TurboGrafx-CD, NES / Famicom Disk, Super Nintendo and Neo Geo (the other band-logo systems keep their bands). The Bezel row is the switch, and Band Colour recolours the logo. How: `watomsk::narrow_plan` decides (Side / Band / Strip), `watomsk::fit_strip` draws it, in Band Colour if one is chosen; 17 `*-strip.png` assets made by `tools/watomsk-overlays/strips.py`. The player hook-up is `slot_gfx::Fit::Inset`, `video_mode::WatomskFit::Strip` and `runtime.rs` `game_bezel` (not seen on a device). Details and preview: `docs/narrow-strips.md`.

- **Shelf moulds read the region from the disc or cart header when the file name has none: Saturn, N64, PS1/PS2/PSP.** An untagged Japanese Saturn disc (`RSG_EX_SAT.chd`, a translated `...[PS1 script].chd`) now gets the square Japanese case, a Japanese N64 cart the portrait box. Saturn: the area codes in IP.BIN; N64: the country byte; PS1/PS2/PSP: the product code prefix. A name tag still wins ("(USA)" stays US); then "fan translation means Japan"; then the header (unchanged order, the same one Kotlin's label and art picks use). Older indexes are re-read once per game on the next scan (`home_region_v` marker); only games whose name has no region are opened. Details: `docs/region-from-header.md`. Not verified on a device.
- Docs only: shader loader, 3-slot stacking and koko-aio implementation spec (`docs/shader-loader-spec.md`) plus the slang converter scripts (`tooling/shader-survey/slang/`). Superseded by the stage 0 and koko Custom shader entries below.
- **Custom shader (koko-aio) test build: Mode S only, personal APK only.** A new **Custom** entry at the end of the home-console Shader row (Settings > Systems > <system> > Shader, and the in-game Screen page) runs koko-aio's 17-pass CRT chain inside slot.'s own picture rectangle. Bezels, Screen Size, Fit and the power animation stay slot.'s; koko's own bezel, background, ambilight and backdrop are forced off. L1/R1 on that row cycle 9 koko presets (light, bare, slotmask, slotmask-fast, slotmask-nofb, balanced, lottes, tv-ntsc, tv-ntsc-md); the choice is kept per system. The converted shaders are GPL-3.0 derived work and are injected only into the personal APK (`tools/fork-dev/personal-apk`, `make-personal-apk.sh`), never committed or put in a CI artifact; a public build has no Custom entry. Needs the ES 3 context above plus float render targets, else (or on any compile/link/GL error or a black result) it keeps the plain picture and writes a line to the Debug Log. The Debug Log also gets `koko applied/timing/passes/baseline` lines (GPU time per preset vs. slot.'s CRT-Pi, where the GPU has `EXT_disjoint_timer_query`), the point of this build. Not verified on a device; the runner is tested against the Python reference on Mesa llvmpipe only. Details: `docs/koko-mode-s.md`.
- **Internal, no visible change: OpenGL ES 3 and a GPU info line.** The player now asks Android for an ES 3 context (falls back to ES 2 when the device has none; same on the Linux framebuffer build) and writes one `gl:` line (GL version, renderer, vendor, key extensions, limits) to the Debug Log when graphics start and after a graphics recovery. Prepares the shader loader (stage 0). Not verified on a device.

- **Screen Size no longer shows Integer while an LCD Effect is on.** Pixel Transparency and Sunlight Shimmer already ran at any size (since 2026-11-26); Settings > Systems > <system> > Screen Size still displayed Integer whenever the system had an effect on. It now shows the system's own Screen Size, so it can be read and changed with an effect on (Andrew, 2026-12-14). Not verified on a device.
- **Personal build: the wallpaper now also applies once on an install that already had settings** (it only did on a truly fresh install). It is skipped if you picked a wallpaper picture of your own; after the one time it is yours to change (Andrew, 2026-12-15). Not verified on a device.
- **Reset to Fresh Install dialog:** RESET is now the first button, and the text spells out what is reset and what is kept (games, saves, states, labels, folders, per-game choices, orientation, an imported wallpaper). A backup of each save is still made first; EXPORT SAVES FIRST stays as the second button (Andrew, 2026-12-15).
- **Fast Forward Sound no longer silent on devices that refuse the time-stretch.** The slot log from the Odin showed Android rejecting the pitch-preserving speed-up ("arguments out of range"), which muted fast forward while Settings still said On. It now falls back to playing the sped-up audio at a raised pitch, and stops retrying the stretch on that device. Devices that can stretch are unchanged (Andrew, 2026-12-15). Not verified on a device.
- **Cart labels for Neo Geo Pocket Color and WonderSwan Color.** The automatic label lookup asked ScreenScraper only for the mono systems (25, 45), which don't hold the Color games, so .ngc/.ngpc and .wsc carts found nothing. It now asks the Color system first (82, 46) by file extension and falls back to the sibling system for misnamed dumps. Carts already marked "not found" stay so until Library > Redo All Labels (Andrew, 2026-12-15). Not verified on a device.
- **Game Boy and Game Boy Color fresh-install defaults:** Screen Size Original Ratio (was Integer), Dot Matrix (Color) / Dot Matrix with Pixel Transparency as before, and Color Correction now on for the original Game Boy too (it already was for the Color). Applies to a fresh install and Settings > Reset to Fresh Install only; existing choices are never changed (Andrew, 2026-12-14). Not verified on a device.

- **Launch check waits up to 10 s by default (was 2 s)** for the cloud (OPTIONS > LAUNCH CHECK BUDGET; applies with Wait for cloud check on). A budget you already chose (2/5/10/20 s) is kept; an unset one now means 10 s. A dead server therefore delays a launch by up to 10 s, then the game starts with "Cloud saves not checked" as before (Andrew, 2026-12-14). Not verified on a device.

## v3.0.20 (2026-12-14)

Stage 1, safety (after an independent robustness review of 3.0.19). Not verified on device; Android glue compiled by CI only.
- **Both changed always asks.** A save changed on this device AND in the cloud since they last matched is never decided by the newer time any more (Andrew's scenario: Odin and KPA both play after a passing check, the later exit silently replaced the other's progress). The question says when another device changed the cloud copy while you played here.
- **Started without your synced save.** A synced game that starts with no save, with an older copy from slot.'s mirror or a backup, or after you declined the cloud copy is marked; its exit upload asks instead of replacing the cloud copy ("This device started without its synced save"). The launch check does not clear it; a decision, a download or matching copies do. When a game has no save but slot. has its own copy, the cloud copy is now offered first.
- **Blank and resized saves ask.** A save that is 98% one byte value never replaces one that is not, and any size change of the main save on a replace asks (the 50% shrink guard stays).
- **Save states wait for a clean save.** The eject state waits for the same eject's save upload and is not uploaded while that save has a question, a fresh-start or unchecked mark, or looks blank. Before a state replaces the cloud's, the cloud's is kept as `_states/<Core>/<stem>.a-<hash>.state` (create-only, never overwritten).
- **RESTORE AUTOSAVE.** The last 3 automatic resume states of each game are kept on this device (at launch, before a cloud state or an undo replaces them; identical ones skipped; picture kept); Save Backups > RESTORE AUTOSAVE puts one back (the current one is kept first). Not synced, not exported.
- **Launch check budget and notes.** OPTIONS > LAUNCH CHECK BUDGET (2 s default, 5, 10, 20 s); a skipped check gives one toast ("Cloud check skipped (server did not answer in 2 s); your save is compared when you exit") and the Cloud Saves page shows the last launch check and why (unreachable, busy, error, MANUAL, wait off).
- **Downloads are checked** against a `sha256-` ETag (mismatch = error, nothing applied); a save folder that cannot be listed is reported instead of using slot.'s private copy; an upload that changes the cloud copy's size or blankness is told on the uploading device; toasts no longer claim "newer".
- **Clean Up Save Names** (it could not be completed on the Thor): every refusal is shown on the screen with its reason, the screen says why there is no CLEAN UP button, and each "needs your choice" game offers USE THE CODE-NAME COPY (the plain file is kept aside first), KEEP THE PLAIN COPY or KEEP BOTH. Nothing is deleted. Log lines for what it read and why a game is blocked.
- **Server:** `tools/save-server/prune_versions.py` (dry run by default) keeps the newest N distinct copies plus the largest per save; `--states` for kept eject states. The size warning points at it.
- Docs: `docs/cloud-saves.md` sections 7.4 and 9, `docs/cloud-states.md` section 6.

Review fixes, group 1 (data loss): a blank cloud save question can now be answered with save_server.py (the save is downloaded while planning); a state decided with a save that the save push then replaced is not uploaded; a mostly-empty save that is the synced one no longer holds its state; Clean Up choices never copy a resume state or clock to a save it does not belong to, never reuse a partial "(code ...)" copy, and write new files before overwriting any; autosave backups keep the last good one, skip any content already kept, stay under 256 MiB, drop torn copies, verify restores and follow a Clean Up rename. See `docs/cloud-saves.md` section 11.

Review fixes, group 2 (UI): answers work in every Sync Mode; SYNC THIS GAME's states obey the time cap; safer picture decoding; a hand-pulled state needs the same ROM; Save Backups moves the cloud and autosave rows into a CLOUD AND AUTOSAVES submenu so CLOSE always fits, and CHOOSE A SAVE / CLOUD COPIES scroll their rows; a current cloud copy that changed since it was listed is not pulled; LATER is focused when the cloud has no copy. All devices must be on 3.0.20 for the new rules to protect everything (section 11.4).

Delta review fixes, group 1: blank/size questions on extra save files (.nv/.mcr/.flash/.ngf) can be answered; Clean Up never pairs a resume state or clock with the wrong save; autosave backups of a temporarily missing game are kept 30 days from when it went missing, follow a Clean Up rename even without cloud, keep the state in use, the newest per game and the right "last good" flags, and survive concurrent use (section 11.6).

Delta review fixes, group 2: a cancel stops the save-state part too; a cloud state of a game whose version cannot be checked can be pulled after a second, plain confirmation; scrolling screens open at their headline; ETags from other WebDAV servers compare correctly; answers respect Clean Up and CANCEL SYNC; more messages are redacted; the prune script keeps the pictures of live and kept states (section 11.7).

Final review fixes: leftover autosave files from a kill or a full disk are cleaned up instead of blocking backups; Clean Up gives one clear instruction for a plain-name state without a save; a reused autosave keeps its "suspect" or "good" mark; a half-done rename is put back; a bad "missing since" time restarts the count; scrolling screens keep the focused row visible (section 11.8).

**Eject states ask when both changed (approved by Andrew).** When this device's resume state and the cloud's both changed since this device last synced it, and both go with the save this device has, slot. asks in CHOOSE SAVES (cards with picture, time, size, device; KEEP CLOUD / KEEP THIS DEVICE / LATER) instead of taking the newer one; the loser is kept (cloud: `.a-<hash>.state` on the server; this device: autosave backups). The question survives a restart, nothing moves while it is open, and it waits until the game's save question is answered. Manual states are unchanged. 3.0.19 devices still decide by time: update all devices. See `docs/cloud-states.md` section 7.

S-ASK review fixes: a state you turned down is never asked about again; answering respects the save's own question; one toast per new question; LATER goes on to the next question and tapped cards confirm; the count matches what can be answered.

S-ASK second review: the tiny-state guard also applies to a turned-down cloud state; an answer re-checks the save while it works; docs no longer describe time-based state decisions.

S-ASK third review: wording and docs no longer describe time-based decisions for saves or states (save-server README and decision notes too); a KEEP CLOUD answer never leaves its downloaded temp file behind.

Stage 2/3, UI:
- **CHOOSE A SAVE cards.** Each copy is a card with the picture of its paired resume state (when there is one), size, saved time, device and what is special about it; tap a card (touch) or select it to choose, with one confirmation. The old rows stay; the controller works as before. Eject state pictures go to the server as create-only `<stem>.p-<hash>.png`.
- **SYNC THIS GAME** (Save Backups): one game, saves then states, in every Sync Mode once a server is set; a paused game only after "sync it this once".
- **CLOUD COPIES** (Save Backups): the cloud save, the older copies in `_versions`, the game's cloud states (with pictures) and this device's save; pull one onto this device (current save backed up first, guards still ask; a state goes into a free slot, never over an unsent one). Read-only against the server. Docs: `docs/cloud-saves.md` section 10.

## v3.0.19 — slot AJ (fork, 2026-12-13)

- **Round 5 review fixes (3.0.19).** The SYNC TIMEOUT clock starts when a run gets past Clean Up's gate, not while it waits; an interrupted wait counts as cancelled. Clean Up's journal keeps the old entry as a fallback until an overwrite is confirmed, and a failed create-only write keeps a key only for an exact copy. Queued pushes skip instead of using a stale stem when the game cannot be re-resolved; a rename clears the old stem's records; ROMs with no mtime are hashed once per session instead of cached on disk.
- **Round 4 review fixes (3.0.19).** Clean Up looks again right before copying and fails a game whose files changed since the preview (it never renames without copying newer hashed files); its journal keeps the right entry after a failed overwrite; a throwing apply still clears cloud bases. Only the install that uploaded a `rom=none` sidecar completes it (not any device with the same name); the no-mtime ROM fingerprint now includes 16 middle samples. CANCEL SYNC stops a run that waits for Clean Up, and queued exit pushes use the game's current save name.
- **Round 3 review fixes (3.0.19).** Clean Up's journal is keyed by the real folder (path or tree URI) and holds the size and sha-256 of what it wrote, so a file the game has written to is never overwritten or treated as a leftover; keys are cleared on rename; Clean Up and cloud runs exclude each other (runs wait while it works). The ROM hash runs on the network thread, stops with CANCEL and is cached by a fingerprint when the provider gives no mtime; non-CHD images above 64 MiB have no identity (no manual-state pull). Sidecar writes give up on a 412; only the uploading device completes a `rom=none` sidecar; states skipped for a spent cap say so; failures after a stop are counted, not listed. Sidecars from earlier 3.0.19 test builds (`slot-rom 1`) do not pull.
- **Round 2 review fixes (3.0.19).** Clean Up Save Names journals the files it creates, so a failed copy, a declined apply or a half-written SAF file never leaves a game stuck on "needs your choice", and it is refused while a cloud sync runs. Manual-state ROM identity is now a full sha-256 for ROMs up to 64 MiB (cached by URI, size and modification time), sampled above that, and absent for `.cue`/`.m3u`/`.gdi` (those games never pull manual states); sidecars without an identity are completed by a device that holds the state. A stop (cancel or time cap) between an eject-state upload and its sidecar is repaired by the next sync. CANCEL SYNC also stops the save-state part of SYNC NOW, and the saves and states parts share one time cap. A stop never installs an .srm without its .rtc, no "upload failed" noise after a cancel, and skewed device clocks upload a skew-corrected "made" time.

- **Cloud Saves: SYNC TIMEOUT and CANCEL SYNC.** OPTIONS > SYNC TIMEOUT cycles 30 s / 1 min / 2 min (default) / 5 min / 10 min / NONE: the longest one sync run (SYNC NOW, background sync, state transfers) may take. On expiry, or on **CANCEL SYNC** (Cloud Saves page, shown while a sync runs), the run stops between games, closes requests in flight and reports "Timed out after 2 min: N saves synced, M left, press SYNC NOW to continue."; no half-written file, no base for an unfinished game, the next sync resumes. One cancellation token serves both; launch and eject are never blocked. Stored in the private cloud prefs, not exported. The status bar icon takes no taps: page only. See `docs/cloud-saves.md` section 8.
- **Review fixes for the two features below** (independent review before release): Clean Up Save Names checks every core of the save family, blocks on unreadable folders, recognises its own partial copies, covers state pictures, stops if a game runs, makes the cloud ask about the plain name, and `apply` uses the game's family; manual-state sync uploads every unsent state, waits instead of evicting an unsent Polaroid, stamps pulls with the time taken, clamps times to the server clock, only pulls states made with the same ROM (`rom=` in the sidecar) and checks a slot decodes before uploading it; the Cloud Saves page notes games whose save name carries a `[code]`.

- **Library > Clean Up Save Names.** A game whose plain save name was taken by a ROM that is no longer in the library keeps a `Name [1a2b3c4d]` name forever (SaveNames.tsv never forgets a ROM), so it does not match the same game on another device. The new button shows what it would do, then copies the game's saves and states to the plain name (create-only, nothing overwritten or deleted) and drops only the forgotten ROMs' rows that blocked it. Games with files already under the plain name are listed as "needs your choice". Cloud: the plain name is a new key and asks once at SYNC NOW. New JNI `nativeSaveNamesPlan`/`nativeSaveNamesApply`, menu action 59. See `docs/cloud-saves.md` section 7.
- **Cloud save states: manual states (Polaroids).** Manual save states (RetroArch slots `.state`, `.state1`-`.state9` with their pictures) now sync too, newest 10 per game, as immutable content-addressed objects `<stem>.m-<sha24>.state` (+ `.meta`, `.png`) in `slot-saves/_states/<Core>/`. Create-only, no DELETE/MOVE; a state deleted on a device is not brought back; pulled states go into a free manual slot and become Polaroids at the next launch (pull time as stamp); nothing arrives while a game runs; same Sync Mode, pause and clock rules as the eject state. Over the server's 64 MiB per-game total, uploads are reported. No Rust change. Not verified on device; Android glue compiled by CI only. See `docs/cloud-states.md` section 5. 457 JVM tests (2 known local-stub `ImportPlanTest` failures).

## v3.0.18 — slot AJ (fork)

- **Cloud Saves: Sync Mode.** Settings > Library > Cloud Saves > OPTIONS > SYNC MODE cycles OFF, MANUAL, AUTOMATIC (replaces the SYNC on/off toggle). MANUAL, the default for a new setup, talks to the server only for SYNC NOW, TEST CONNECTION and CHOOSE SAVES: no launch check, no upload on eject, no background sync after a library scan, no cloud restore offer at launch. AUTOMATIC is the 3.0.17 behaviour; OFF does nothing at all, even SYNC NOW. An existing install with Sync ON becomes AUTOMATIC, with Sync OFF stays OFF. In MANUAL a game changed on both sides always asks (Keep cloud / Keep this device / Keep both) because no launch check ran; the newer time never decides. See `docs/cloud-saves.md` (1.1, 2.1, 3.11, 4.5).
- **Personal build preset.** A personal APK may carry `assets/personal/cloud.json` (server address, user, optional device name, optional password: a password makes it personal-only, the APK must never be shared) that fills the empty server fields once. The published build has none. `tools/fork-dev/personal-apk/make-personal-apk.sh` can inject it from a local, never-committed file.
- **Cloud status icon in the status bar.** A small cloud left of the Wi-Fi icon shows the cloud sync state while sync is MANUAL or AUTOMATIC with a server set: dots filling in while syncing, a check when the last sync was clean, a slash when the server could not be reached or a sync had errors (stays until a later success), an exclamation mark when saves wait in CHOOSE SAVES. Nothing when sync is OFF or not set up. New pure `CloudStatusMachine` with unit tests; hooks in `CloudUi` and `CloudEvents`; no Rust change. See `docs/cloud-saves.md` (1.3, 2.2, 3.12, 4.6). Not verified on device.
- **Cloud save states:** with Cloud Saves set up, the resume state slot. writes on Save and Eject now goes to the save server too (after the save, on its own thread), and another device takes it together with the save, so the game resumes at the same moment there. New option Cloud Saves > OPTIONS > **SYNC SAVE STATES** (default ON). Server layout `slot-saves/_states/<Core>/<stem>.state.auto` plus a `.meta` sidecar; no `_versions/` for states (the save stays the versioned source of truth); conditional PUTs, never deletes. A state is only used with the save it was taken with, by the same core, for the same game; a newer local state is never replaced; the replaced one is kept (last 2) and **UNDO CLOUD STATE** puts it back with one tap. Launch: no transfer on the launch path; with Wait for cloud check on, a newer cloud state is offered (USE CLOUD STATE / KEEP THIS DEVICE'S) within the same 2 s check; otherwise it is fetched while you play and offered next time. A cloud state the core refuses boots the game from its save with a toast and offers the previous state back at the eject. States count in the first-sync plan and the sync report. Large transfers stream (64 MiB cap, 10 min budget); `tools/save-server` accepts 80 MiB uploads by default. Native: the exit event says whether a state was written (`"state": true`), and a refused resume leaves `resume-failed.once`. Not verified on device; the Android glue is CI-compiled only. See `docs/cloud-states.md` and `docs/cloud-saves.md` section 5.
- **Save states follow Sync Mode and the status icon.** AUTOMATIC: as above. MANUAL: states move only on SYNC NOW (no eject upload, no launch offer, no background fetch). OFF: nothing. State transfers show in the status bar cloud (dots while running, a slash on errors; a clean state transfer never clears a save error), and SYNC NOW gives one message and one status line covering saves and states.
- **Save server: nightly snapshots and quota.** `tools/save-server/snapshot.py` (stdlib) copies `data/` into `snapshots/data-YYYYMMDD-HHMMSS/` with hard links for unchanged files, skips when nothing changed, keeps the newest 14 plus the first of each of the last 12 months, and restores one file or a whole snapshot (never into `data/`); `make-snapshot-task.ps1` registers a daily 03:00 Task Scheduler task and a "Snapshot now" desktop shortcut. `save_server.py` answers the RFC 4331 `quota-used-bytes` / `quota-available-bytes` properties (root and `slot-saves/`) and sends a `Date` header on every response. The client gained `WebDavApi.quota()` (additive, default "not supported"; `WebDavClient` reads fixture 10b with the hardened multistatus parser); TEST CONNECTION shows it (and the size warning uses it, see the safeguards below). See `tools/save-server/README.md`.
- **Cloud Saves safeguards (G1-G6, approved 2026-12-13).** See `docs/cloud-saves.md` section 6 and checklist 4.7.
  - **Shrink guard:** a sync never replaces a save by a much smaller one on its own (under 50% of a save of 1 KiB or more, or under 16 bytes), in either direction and also when newest-wins would decide: it asks in CHOOSE SAVES with both sizes (new reason "much smaller"). A save state under 1 KiB never replaces a bigger one.
  - **RESTORE PREVIOUS:** in CHOOSE SAVES and in a new SYNC NOW report (shown when a sync downloaded over saves on this device): puts back the save from before the last cloud download (the existing "cloud" backup), with confirmation; the current save is backed up first; nothing is deleted.
  - **Verify after upload:** every save upload is checked (free with `save_server.py`'s sha256 ETag; one GET with other servers); a mismatch is an error, the game is not marked synced and every kept copy stays. Save states are checked by one PROPFIND plus a read-back of the sidecar, never re-downloaded; the sidecar is only written after the state checks out.
  - **Clock check:** the server's `Date` against the device clock at TEST CONNECTION and every sync start; more than 2 minutes apart gives a warning on the Cloud Saves page and in the SYNC NOW message, and newest-wins is off (saves changed on both sides ask, states are left alone).
  - **Per-game pause:** Save Backups has CLOUD SYNC: ON / PAUSED (private setting, not exported); a paused game is skipped by SYNC NOW, the launch check, the eject upload, the background sync and save states, and counted as "paused". Pausing only skips.
  - **Server size warning:** TEST CONNECTION shows the server's used/free space (RFC 4331 quota, or a listing sum with rclone); once per session a toast and page line warn above 1 GiB used, under 500 MiB free or under 10% free, telling you to prune `_versions` by hand or move the data folder.
  - New pure `CloudGuards.kt` with named thresholds and `CloudGuardsTest`; engine tests in `CloudSyncTest`/`CloudStatesTest`. No Rust or server change.
- **Cloud Saves review fixes.** A save state now pairs with **all** of a game's save files, not only the `.srm`: Neo Geo (Geolith `.nv` NVRAM and `.mcr` memory card) and Neo Geo Pocket (Beetle NeoPop `.flash`, RACE `.ngf`) states are only taken with the same files, so a state can no longer roll that progress back; other cores keep the exact earlier hash, `.rtc` never counts, and a save file that cannot be read means "not paired" (`docs/cloud-states.md` 3.5a). A save upload that fails its check makes the next sync ask about that game instead of letting the newer time pull the bad copy. The clock-skew result survives an app restart (newest-wins stays off until a clean check). A cloud state never replaces this device's state unless the current one was backed up first (also for UNDO). MANUAL both-changed questions say "Sync mode is Manual: choose which to keep". USE CLOUD SAVE that ends in a needed choice gives the same toast as the launch check. Switching to MANUAL/OFF or pausing a game cancels an upload still queued; SYNC NOW is unaffected. An explicit CHOOSE SAVES answer still applies to a game paused afterwards (documented). See `docs/cloud-saves.md` 6.2a.
- Not verified on device; the Android glue (`CloudUi.kt`, `CloudStatesUi.kt`, the status bar drawing) is compiled only by CI. The pure Kotlin logic (441 tests with the safeguards and review fixes; 2 known local-stub `ImportPlanTest` failures), the server and snapshot tests (30 + 14) and the Rust lib tests ran locally.

## v3.0.17 — slot AJ (fork)

## What's new in 3.0.17

- **Screen curvature (task E):** two lighter steps, **Faint** (0.2) and **Very Light** (0.35), so the cycle is Off, Faint, Very Light, Light, Medium, Strong. "Faint" and "Very Light" are placeholder names (Andrew may rename them). Old saved values still load. See `docs/curvature.md`.
- **Saves safety nets (task F):** Export Saves / Import Saves (zip with a manifest, plan first, never deletes), per-game Save Backups (manual and automatic, restore backs up first, private-copy backups kept as `<folder>-private`), a private mirror with restore-on-launch, **Next to my games** (a sibling `saves` folder, used as a private source and never overwriting), and import that also picks up plain RetroArch saves sitting beside your ROMs. The one-shot adopt marker now holds the folder save's hash plus an `exts=` line for extra files. See `docs/saves-export-backups.md`.
- **Cloud Saves (task G):** Settings > Library > Cloud Saves syncs saves to a WebDAV server on your own tailnet (Docker or a stdlib Python script in `tools/save-server/`; Unraid later). Three-way base-hash sync, never mtime alone, never deletes, losers kept in `_versions/` and `_replaced/`, first-sync plan, Keep cloud / Keep this device / Keep both, a 2 s launch check that never blocks play, exit push, https only (`tailscale serve`). Not verified on device. See `docs/cloud-saves.md`.

- Curvature: two lighter steps. The Screen > Curvature cycle is now Off, Faint (0.2), Very Light (0.35), Light (0.5), Medium (1.0), Strong (1.6), and steps both ways without the old four-state wrap. Saved values 1/2/3 still load as Light/Medium/Strong; Faint is saved as 5 and Very Light as 4, and an unknown saved value loads as Off. Applies to the pause-menu Screen page and Settings > Screen. Not verified on device (how 0.2 and 0.35 look). See `docs/curvature.md`.
- Saves (task F): **Settings > Library > Export Saves / Import Saves.** Export writes `slot-saves-YYYYMMDD-HHMM.zip` (`manifest.json` v1, `SaveNames.tsv`, `<Core>/<file>`; states only with INCLUDE STATES, default off; no "include backups"). Import shows a plan first (new, newer, older, same, no matching game) and a policy: Overwrite older only (default), Skip existing, Overwrite all. It writes to wherever each game's saves are now, picks up loose RetroArch saves beside the ROMs by file name, rejects zip-slip names and zips without a manifest, backs up a game's save before touching it, never deletes, and is blocked while a game runs.
- Saves: **Save Backups** per game (shelf Select menu then Y; pause menu row). Back up now (manual, never pruned), Restore (backs up the current save first), Rename, Delete. Automatic backups before import, restore and Reset keep the newest 10 per game within 64 MiB; optional BACK UP ON EXIT (off). Stored in `<save folder>/_backups/<Core>/<stem>/<timestamp>-<reason>/` when an all-systems save folder is set, else in slot.'s private storage.
- Saves: a **private mirror** (latest save per game, updated on eject, restore and import) and **restore on launch**: a game with no save anywhere but a mirror or backup copy asks "Use the copy from ...?" (no answer for 2 minutes starts without). A restore or import leaves a one-shot adopt marker so the next launch takes the restored save instead of asking about the changed folder file or resuming the old state. `android:hasFragileUserData="true"` so uninstall offers to keep data.
- Saves: Library > Save Folder > **NEXT TO MY GAMES** sets up a `saves` folder beside the ROM folder (one extra tap in the picker), copies existing `<system>/<Core>/` saves, never deletes, not default. **Reset to Fresh Install** offers EXPORT SAVES FIRST and takes a `reset` backup of every save before it resets.
- Saves, review fixes: a loose save beside the ROMs only matches a game whose ROM is in that same folder (Import > FOUND BESIDE YOUR GAMES and Export; others are counted and left out), and the scan holds at most 16 MiB. The adopt marker records which extra files (`.nv`, `.mcr`, `.flash`, `.ngf`) were written (`exts=` line), so the next launch replaces only those private copies. NEXT TO MY GAMES copies slot.'s own current saves first; a different copy beside the ROMs that changed outside slot. since the last sync is kept too (copied into an empty spot, else a backup labelled "from your games folder, changed outside slot."), never overwritten. Private-copy backups share their main backup's time (`-private` folder), list right after it, count as one of the 10, and a failed private copy no longer blocks the import or restore. Import checks the zip's platform first (GB/GBC and NES/FDS count as one system). A cancelled launch step clears the launch-busy window at once.
- Saves, known gaps: `.m3u` sets use the ROM stem, shared GBA saves are not special-cased beyond the launch marker, loose folders are scanned only where document ids are paths, two games with one core and save stem share the exact import match (first wins). Not verified on device; Kotlin uncompiled locally (CI compiles). See `docs/saves-export-backups.md` (plain, engineer and deep levels, device checklist).

## v3.0.16 — slot AJ (fork)

- Controls: **Settings > Controls > Follow the controller I use** (default ON) makes a pad used in an ordinary menu Player 1. The old Player 1 pad moves to an empty Player 2 slot, or becomes unassigned without displacing a deliberate Player 2 choice and still works in menus. Nothing follows during play or while a game is being inserted, in Multiplayer, during button mapping, from analog-stick input or from the slot. button. OFF keeps the 3.0.15 first-seen Port 2 behaviour. The setting is appended to Controls persistence and defaults ON when an older file has no key. See `docs/controls.md`.
- Shelf shapes: Japan-only N64 names get a new portrait `boxjp` (well 0.718) and Japan-only Saturn names a square `boxsq` (well 1.0), matching measured libretro covers; USA/Europe/World and untagged names keep the old `box`/`saturn`. Cart Studio adds Box (Japan) and Case (Japan), and any deliberate shape still wins. TurboGrafx-CD keeps its wide-spine case but gets a square 232x232 cover well instead of the 8%-squeezed old one. PS2, PSX, PSP, FDS and Dreamcast shapes and the box-art title strip are unchanged. See `docs/home-moulds-accuracy.md`.
- Regions: a fan-translation tag now counts as Japan for every system when the file name has no explicit region; a tag such as (USA) always wins, and the ROM header is the fallback where supplied (N64/Saturn automatic moulds use the name/translation rules). This aligns NES/Famicom, SNES, Mega Drive, NGP/WS, Neo Geo and Rust/Kotlin label picks, and also drives the new N64/Saturn Japan moulds. Adventure Island 4 is a Famicom cart with a Japanese label. A small evidence-verified English-to-Japanese alias table restores Famicom colour/publisher choices for owned translations. GB/GBC/GBA and disc lookups already used the rule and gained regression tests. Limits: this is a name heuristic (it can be wrong for translations of Western games), and an untagged ordinary name cannot be distinguished from a US release. See `docs/translation-region.md`.
- Regions, review fixes: fetched covers and labels (ArtGuess, LaunchBox, GB/GBA official art) now use the same explicit file-name tag as the N64/Saturn case shape, so `(Japan, USA)`, `(Japan, Europe)`, `(Asia)`, `(Taiwan) [T-En]` and lowercase `(ue)`/`(j)` get a cover that fits their well. Kotlin and Rust also agree on comma-joined (`(Korea, Taiwan)`) and prefixed tags in any letter case (`(USA Beta)`, `(usa beta)`). Neo Geo label order, deliberately: `(World)` now tries the US scan first (Europe first before) and `(Asia)` the Japanese one, because World counts as USA and Asia as Japan in the shared rule. Cart Studio's Shape = Automatic on N64/Saturn now saves Automatic, so renaming a file to `(USA)` later switches the case back. A deliberate N64/Saturn shape that happens to match the automatic case (Saturn case, Box, Disc, Jewel case) stays chosen after a later colour or finish edit. The `boxjp`/`boxsq` shell SVGs get a numeric viewBox (`box.py` fix; rendering unchanged).
- Not verified on device; Kotlin is uncompiled locally and its new tests are for CI. Local Rust results are reported in RESUME.md against the known GL/toast baseline failures.

## v3.0.15 — slot AJ (fork)

- New systems: WonderSwan and WonderSwan Color, Neo Geo Pocket and Neo Geo Pocket Color, pulled from upstream slot. 3.0.0 on their own (upstream's Master System, Game Gear, Lynx and Pokemon mini are not in the fork), with upstream's later fixes: the #133 state-generation fix (a state key's generation must be digits only), RACE at 48 kHz (`race_audio_samplerate`), the LCD Effect for both systems (3.1.0) and the WonderSwan Audio Filter, Language and Palette (3.2.x).
- Cores: Beetle NeoPop is the Neo Geo Pocket's default and RACE its alternate (pick per system in Settings > Systems or per game from the board); Beetle WonderSwan runs the WonderSwan and WonderSwan Color. Saves: Beetle NeoPop writes `<game>.flash` and RACE `<game>.ngf`; both are mirrored to the saves folder, imported, exported and transferred like Geolith's `.nv` and `.mcr`.
- Shelves and carts: NGP, WS and WSC home moulds and bars (art from upstream's 3.0 package), cart shapes in Cart Studio, labels and ROM folders (ngp, ngpc, wonderswan, wonderswancolor). A WonderSwan cart opens the menu like PlayStation and TurboGrafx-CD ones, with its one core, so X inside the board toggles the file name band (SELECT opens the board/menu, X on the shelf opens Cart Studio).
- Picture: Neo Geo Pocket 160x152; WonderSwan 224x144 (sideways) or 144x224 (upright games, read from the ROM footer, turned by the core with SET_ROTATION). slot.'s own overlays/bezels for both systems (Auto picks by screen: 4:3, 16:9, 3:2) ported next to the fork's Watomsk bezels. Shader (LCD3x default) and Blending (WonderSwan defaults to Mix) per system; `wswan_60hz_mode` is set automatically from the panel refresh (there is no setting).
- Saturn and Dreamcast games now show their box art in their case, like PS2 and PlayStation (Andrew, 2026-12-09: 3.0.14 still showed discs for them). Disc art is no longer fetched or shown on the shelf for any system; a disc scan saved earlier for a Saturn or Dreamcast game is not drawn and is replaced once, in the background, by the box art (`_box_art_v3` in the disc-label state re-runs the cleanup for everyone who already ran v2, and clears the `.kind` sidecar). A shape picked in Cart Studio (Shape = Disc) still works and wins.
- Known not done: no cheats, no achievements (RetroAchievements), no wallpapers for the two systems.
- Rollback hazard: if WonderSwan BFI (bit 16 of `bfi_systems`, now u32) is enabled, a Previous Versions downgrade to 3.0.14 cannot parse Settings.json. Sideways WonderSwan games get no overlay on the 3:2 KONKR (upright ones do). Settings > Systems > WonderSwan > Controls edits only the sideways `ws` layout (upright `wsv` is in-game only). The shelf's clear WonderSwan Color cart is chosen by file extension; the Color bezel reads the ROM footer.
- Independent Opus review found no blockers; its findings are fixed (save-family aliases for NeoPop and WonderSwan, LCD Effect key consistency, key-coverage test, docs).
- Unverified on device; Kotlin is compiled and unit-tested in the GitHub Checks run 48372579946 (still unverified on device). `every_toast_is_set_at_full_size` and the other known failures are unchanged. See docs/ws-ngp.md (plain, engineer and deep levels).

## v3.0.14 — slot AJ (fork)

- Box shapes now match the real box art. Measured on libretro's Named_Boxarts (the art slot. fetches; 512 px wide covers sampled from the libretro-thumbnails repos): N64 covers are 1.37-1.43 wide-to-tall, Famicom Disk System covers 0.89-1.03, PlayStation 1.00, PS2 0.70, Saturn 0.59-0.60, Dreamcast 0.99-1.04, PSP 0.58. The one shared 3.0.13 box (1.21) fitted none of them well. Now the N64 has a landscape box (312 x 230, well 1.40) and the FDS its own near-square box (312 x 319, well 0.976; new mould `boxfds`, Cart Studio's Box for FDS). PS2 DVD case, Saturn, Dreamcast and PSP UMD cases were already within 3% and are unchanged.
- PlayStation games show their box art in the jewel case again, not a round disc (Andrew, 2026-12-08). (3.0.15: Saturn and Dreamcast follow, see v3.0.15.) A disc scan saved for a PlayStation game is not drawn and is replaced by the box art once, without Redo All Labels (`_box_art_v2`, which also re-runs the 3.0.13 cleanup for FDS, N64 and PS2).
- Found, not changed: the TurboGrafx-CD case well is 1.08 but its box art is about 1.0 (4 samples; two Japanese ones 0.83-0.85), an 8% squeeze. Saturn's Japanese jewel-case covers are square (1.0, 0.71 for some) and get letterboxed in the tall case.
- Unverified on device; Kotlin uncompiled here. `every_toast_is_set_at_full_size` fails in this environment with or without these changes.

## v3.0.13 — slot AJ (fork)

- Controls rebuilt on upstream slot.'s model (branch `controls-upstream-base`; docs/controls.md). One switch, Settings > Controls > Swap Menu A/B (upstream issue #127, ported word for word), swaps A and B in every menu: the shelf, Apps, slot.'s dialogs, the RetroAchievements panel, and the keycaps shown in their legends; games are untouched by Swap Menu A/B. Reset to Fresh Install and Redo All Labels are now slot.'s own dialogs, so they obey the swap (they were Android alert dialogs that ignored it). A new per-controller row, Face Layout (As Sent / Swap A-B X-Y), swaps that controller's A/B and X/Y keys everywhere for that pad, menus included (it edits the pad's key map, which is applied before the menu swap); Swap Menu A/B then flips A/B in menus on top of it. Odin 3 recipe (positional games, bottom button confirms): Face Layout Swap on its pad plus Swap Menu A/B ON, which is what the migration of an Odin file with Face Buttons set produces. Thor in Xbox mode with Face Layout Swap confirms with the right button.
- Removed: the Face Buttons set-up (wizard, first-press prompt, per-pad `a_bottom`), keys kept per controller mode (`builtin#...`) and the Handheld's Own row, and the Thor lower screen's Rewind tab with Gameplay > Rewind Style (Classic / Scrub). Hold-to-rewind is unchanged; Buttons, Trackball and Light Gun stay. A saved Rewind Style value is ignored.
- Migration, once on load: the handheld's own pad with Face Buttons set so the bottom button confirmed (`a_bottom`) turns Swap Menu A/B on; the first customised per-mode key set becomes the plain built-in entry (a `builtin#<descriptor>` entry whose descriptor has no pad of its own moves to that descriptor, so a Thor or Odin pad that Android lists as external keeps its keys and Face Layout); only the handheld's own `a_bottom` counts, never an external pad's; a migrated `a_bottom` pad loses the old X/Y menu swap (printed-Y Clear/Delete now comes from the other top/left button); every pad keeps its key map; obsolete fields are ignored.
- Intentionally dropped fixes (Andrew, 2026-12-08), restorable from history if a regression shows: the AYN/Odin/Thor/AYANEO name rule for built-in pads (9db54dd; symptom: the Thor's pad came back as an external pad after sleep, so it lost Port 1); recognising the built-in pad again when a Controller-style switch re-lists it under a new id (b4d2cbb Kotlin part; symptom: after a mode switch the pad landed on Port 2 or "(off)"); Port 1 takeover when its controller is gone or idle, `auto_port1` and `park_port1` (4c37cbd, 44ec223, fc8c626; symptom: Thor controls dead in game until slot. restarted). Watch for those on the Thor and Odin.
- isBuiltIn now matches upstream's: internal pad, Xbox 360 pad 045e:028e (KONKR), a name containing Retroid, or the exact name Retrogame_Joypad (the RG Rotate's pad counts as built-in).
- Kept from the bundled-BIOS hint of 3.0.10: a missing-BIOS error says to install the personal APK on a build without bundled BIOS.
- Not yet (docket, nothing started): upstream Hotkey Button remap (#158), C/Z six-button pads, cheat catch-up, full RG Rotate support (low priority). See RESUME.md.
- Unverified on device; Kotlin changes are uncompiled here (CI compiles them).
- Changed: Famicom Disk System, Nintendo 64 and PS2 games are back to their box art, shown whole in a box-shaped case, because the drawn cartridge and disk shapes did not look right on device. FDS and N64 use a new plain Box mould (a rounded box, 312 x 262, the cover fitted whole); PS2 keeps its tall DVD case. These three no longer use LaunchBox cart or disc scans (box art from libretro Named_Boxarts, LaunchBox's box as the fallback, as before 3.0.12), and PS2 never turns into a round disc by itself. Scans are still used for the PlayStation, Saturn and Dreamcast discs (round disc when there is disc art, else the case); TurboGrafx-CD keeps its jewel case.
- A cart or disc scan that 3.0.12 saved as the label of an FDS, N64 or PS2 game is not drawn any more, and is replaced by the box art once, in the background, without Redo All Labels (a label you picked in Cart Studio is kept). Saved cart faces are drawn again for the new shapes (cache revision bumped). Cart Studio's Shape list offers Box (and still the old Cartridge / Disk card) for N64 and FDS.
- Neo Geo: the cartridge is now upstream slot.'s own AES cart (from Siham's kit and previews, the same art Baggio94's slot. for Android ships): a wide landscape cart with the label at the top (47% of the face's width, 43% of its height) and vents along the bottom, replacing our own drawing (`neogeo_*` assets copied from upstream, plus its silhouette and clear-shell opacity). Its label comes from slot.'s own art set (art.slot-android.app, NEOGEO.json, keyed by the game's set name: `mslug.neo`, `Title (set).neo`, a zipped set, a clone's parent, or the header title of a renamed `.neo`) first, then LaunchBox's cart scan, then libretro's box art. Labels 3.0.12 saved for Neo Geo games are dropped once and fetched again (a label picked in Cart Studio is kept); saved cart faces are drawn again (cache revision `hd6`). Unverified on device; the art set could not be reached from the build machine, so its index format is taken from upstream's code.
- Unchanged: the other systems' shapes, hex Band Colour and Previous Versions. Unverified on device.

## v3.0.12 — slot AJ (fork)

- Interface > Band Colour has a new last choice, Custom: a keypad (0-9, A-F, DEL, OK) takes a hex colour, `#RRGGBB`, with or without the # or as a 3-digit shorthand, in any case. A bad entry stays on the page with a message. The row shows the chosen hex and the console bars take it; it is remembered. Backing out of the first Custom entry (B) puts the previous colour back and redraws the bars. Settings files without it load as before and Default is unchanged. Unverified on device. See docs/band-colour-and-n64-cart.md.
- Art: N64, Neo Geo and Famicom Disk System games get their cartridge's own picture from LaunchBox ("Cart - Front") as the label, with the box as the fallback; PlayStation, PS2, Saturn and Dreamcast discs get LaunchBox's disc picture, with the box as the fallback. The art lists are the `launchbox-*.tsv` files of the art-index release (a fourth column carries the media art). A game that already has a box label keeps it (only games that found no label before are asked again, once, after a list with media art has been fetched); Library > Redo All Labels asks everything again. Crops are estimates until checked on real renders. See docs/art-sources.md.
- Neo Geo: games packed as `.zip` (MAME sets) show their title like `.neo` files do (from the set table).
- Shelf shapes: the N64, Neo Geo AES and PS2 DVD case moulds are redrawn to the real proportions, and TurboGrafx-CD gets its own jewel case instead of the PlayStation one (a TG-CD game with a shell colour picked in Cart Studio keeps the jewel case it was given). Saved cart faces are drawn again for the new shapes (cache revision bumped). Older builds ignore the new shape names. See docs/home-moulds-accuracy.md.
- Shelf: a game with disc art on a disc system (PlayStation, PS2, Saturn, Dreamcast) shows a round disc on the shelf; with a box label it keeps its case, and without art the box. Picking a label in Cart Studio over a disc face now drops the disc shape.
- Previous Versions (Settings > Interface): lists the latest release and older ones from 3.0.12 on, and installs the one you pick over the current one after backing up your settings and controls (copied to the app's files and the save folder's `backups`). The APKs are older releases re-stamped with a higher versionCode and signed with the same key by CI (the `rollbacks` release); nothing is installed without two confirmations. Going back lists only newer versions afterwards; a rolled-back app still gets update offers (the re-stamp of the latest release, or the release itself when the index is older; a failed index fetch reports "failed"). versionCode is now `3000000 + 1000 x CI run` for real releases, the 999 codes above it belong to rollbacks. See docs/previous-versions.md.
- The personal build (BIOS and wallpaper packed in) is no longer offered the public update in the background; Check for Updates still works when pressed, and installing the public build asks first because it has no BIOS or wallpaper of its own.

## v3.0.11 — slot AJ (fork)

- Neo Geo: the paused game's Shader row now saves your pick for that game (it was missing from the list of rows that do, so the choice was not kept). Unverified on device.

## v3.0.10 — slot AJ (fork) (reverted in 3.0.13; see v3.0.13)

- Controls: every identity of the handheld's own pad is now the built-in controls. Vendor controller modes (the Thor's Controller style, and similar modes on the Odin 3, Retroid Pocket Classic, RG Rotate and KONKR) re-list the same pad under a new descriptor, e.g. as an "Xbox controller"; slot. recognises it by its Android device id, which stays the same across the switch, and remembers every descriptor it has seen (kept across restarts). Port 1 no longer gets stuck on an "Xbox controller (off)" with "Turn on the controller first.", and a two-player game keeps Player 1 when the mode is switched mid-session. No per-model rules: a real Bluetooth Xbox pad stays a controller of its own. See docs/controls-port1.md.
- Controls: keys and face layout of the handheld's own pad are kept per controller mode. Set Face Buttons once in each mode and it is recalled when the mode comes back; a layout is never copied between modes (the mode changes which key each button sends).
- Controls: the handheld's own pad never gets the "New controller" face-button prompt. Android's key codes are trusted (its A confirms, whatever the controller mode says A is); Settings > Controls > Face Buttons stays as a per-mode override. External controllers are still asked once each.
- Controls: a port's page has a new row, Handheld's Own. Set it on an external controller that is really the handheld (a mode slot. has not seen yet) and it is the built-in controls from then on, with its set-up; set it to No on the built-in controls to make the mode in use a controller of its own again.
- Controls: saved controls from 3.0.9 and earlier move over by themselves. A port holding one of the handheld's descriptors holds the built-in controls; that descriptor's face set-up becomes its mode's; the old built-in set-up goes to the first mode seen without one.
- Controls: a Bluetooth controller chosen for Port 1 keeps Port 1 while it is off or not reconnected yet (no automatic switch back to the built-in controls on a controller-list change). The Controller row's arrows no longer stop on remembered controllers that are off (except the one on that port), and swapping with Port 1 never gives it an offline pad.
- Missing BIOS: when a Famicom Disk System or Neo Geo game cannot start because the BIOS folder lacks the file and this APK has no bundled BIOS, the error adds "this build has no bundled BIOS, install the personal APK".
- Debug Log: every controller push logs each controller's id, name, vendor/product id, isExternal, descriptor, whether it counted as built-in and whether a rule (rather than the id or a learned descriptor) said so.

## v3.0.9 — slot AJ (fork)

- Debug Log: slot. writes its diagnostics to `Android/data/fyi.slot.konkr/files/logs/slot-log.txt` (about 1 MB at most, one older file kept) and copies it to `logs/` in the chosen save folder whenever slot. goes to the background; Settings > Interface has Debug Log (on by default), Save Log (to the save folder, or the share menu) and Clear Log. No adb needed. See docs/debug-log.md.
- Errors say why: "Couldn't start Geolith." and the like now show the cause on a second line (missing BIOS file, core refused the game, ...), and a game that fails to start names the failing step.
- Fixed: N64 games (`.z64/.n64/.v64`) were filed on the Game Boy shelf by the library scan since 3.0.7, so the N64 shelf stayed empty and an N64 folder of its own lost all its games. Old library indexes are corrected on the next scan.
- Neo Geo: the shelf, Recents and Favorites show the game's title ("Garou: Mark of the Wolves") instead of its MAME set name (`garou.neo`). Official titles come from a built-in table of 279 set names (clones wear their parent's; `neogeo_titles.tsv`), else the `.neo` header's NAME field, else the file name. Saves, states and the registry stay on the file stem. See docs/neogeo-geolith.md. Unverified on device.

## v3.0.8 — slot AJ (fork)

- Saturn and Dreamcast launcher shelves: games open in YabaSanshiro 2 (Pro or free) and Flycast; own jewel-case moulds (tall Saturn, squarish Dreamcast), folder rules for `.chd/.cue/.iso/.bin/.mds/.ccd` (saturn, saturnjp, segasaturn) and `.chd/.gdi/.cdi/.cue/.iso/.bin` (dreamcast, segadreamcast, dc), cue/GDI tracks are not separate games, libretro and LaunchBox cover art. See docs/saturn-dreamcast-launchers.md.
- Art: PS2 discs get their game's cover by product code (SYSTEM.CNF BOOT2 read from the .iso or the CD/DVD CHD, looked up in Redump's PS2 DAT), so renamed, translated and hacked discs get the right box art like PlayStation ones; see docs/disc-serial-lookup.md. Unverified on device.
- Labels: Library > Redo All Labels now also retries discs that found no cover (their miss list was kept before); the PS2 change re-asks only PS2 discs that missed, not every disc.
- Famicom Disk System: own shelf (`.fds`, `.qd`; ES-DE `fds` folder), played by FCEUmm or Nestopia; needs `disksys.rom` in the BIOS folder (checked before launch); disk-card cart with a cover-sized window. see docs/fds-shelf.md. Unverified on device.

FDS Change Disk:
- Famicom Disk System games (FCEUmm or Nestopia): the game's Settings has Next Disk Side, and Switch Disk for two-disk games. slot. presses the core's disk buttons (L/R) for you over about a second while the game runs; L1/R1 stay slot.'s shortcuts. Run-Ahead and Preemptive Frames pause for that second. See docs/fds-change-disk.md. Unverified on a real core and on device.
- Nestopia FDS disk saves are now `Saves/Nestopia/<game>.sav` (written when the game closes), not named after the cache hash.

## v3.0.7 — slot AJ (fork)

- Interface: Band Colour recolours the console bar (9 colours plus default).
- Neo Geo: System (Auto/AES/MVS/Universe) and Region rows, aes.zip alone launches; .nv/.mcr saves sync with the chosen save folder; run-ahead off by default; no Cheats row; own shell swatches and chip blank; own bezel.
- N64: own cartridge mould.
- Neo Geo: MVS checks its region BIOS file (sp-u2.sp1 / japan-j3.bin / sp-s2.sp1) in neogeo.zip before launch (Auto falls back to AES); .nv/.mcr also written every 30 s and at each save, not only on unload.
- Saves: two ROMs with the same file stem whose saves would share a folder no longer share one save; the later one gets a short hash in its save name.
- Art: LaunchBox box-art fallback for N64 and PS2 (index files still to be published).
- Review fixes: Universe BIOS needs uni-bios_4_0.rom; irrmaze.zip linked; per-game profiles keep Neo Geo run-ahead off; eject unloads the core before exporting .nv/.mcr.

(3.0.6 was an unreviewed build from the same code; superseded.)

## v2.2.2 — 10 November 2026

- In game, Frame Blending, LCD Effect and Dither Blending are the game's own (per-game profile); Settings → Systems keeps the system's default.
- Dot Matrix Color for the Game Boy Color: Dot Matrix's dots, gaps, shadow and background, each dot in its pixel's colour. Dot Matrix gaps are anti-aliased by coverage (even at Original Ratio, unchanged at Integer).
- Simpletex's paper grain is sized to the screen, so it shows on dense screens (Retroid Pocket Classic).
- Cart Studio: SELECT cycles cartridge sizes, one step for every system, tiers by screen width; opens on the first system with carts, on its first cart.
- Home carts: original shell colours for NES and SNES carts released in other colours outside Japan (Tengen, Color Dreams, Camerica, Wisdom Tree, red Doom…).
- Refresh Library: SCANNING done/total top right without a bar, like the labels' indicator.

## v2.2.1 — 10 November 2026

- Simpletex on the GBA without its own GBA Color: Color Correction (mGBA/gpSP core option) works with it; players who used it get Color Correction ON once. "Grid V2 + GBA" unchanged. Simpletex GB/GBC/GBA share one GLSL function with Russ's settings and 2.2.0's grid.
- Refresh Library: the scan bar stays as wide as its caption, top right.

## v2.2.0 — 9 November 2026

- Native Cart Studio in slot. replaces the web Studio (WebView activity, WASM build and staging scripts removed; third_party/slot-cart-studio keeps dat.rs): X on a cart opens the editor (Label: Current, Real Label, Logo Only, slot. label, Search game…, Picture…; Background; Colour chart of real and fun shell colours; Finish: Original, Solid, Clear, Solid glitter, Clear glitter; Shape), START → Cart Studio opens the library page per system (L1/R1 system, L2/R2 letter, SELECT full grid, Y saves every edited cart, B asks before dropping edits), live label count.
- Labels from slot. for Android's own art set (art.slot-android.app, every system, rom hacks included) first, prefetched in parallel; the old art set and ScreenScraper only for carts it lacks. Harvester tools/home-art publishes the set to R2.
- Cheats: libretro-database's cheat files (CC BY-SA 4.0) built in for GB, GBC, GBA, NES, SNES and Mega Drive; Game menu → Cheats, A toggles, L1/R1 change the cheat file, kept per game in RetroArch .cht format.
- Shaders: LCD Effect (Matt Akins' Pixel Transparency and Sunlight Shimmer, with permission; Sunlight follows the accelerometer) for GB/GBC/GBA; Dot Matrix in the player's palette for GB; crt-easymode, crt-hyllian, SABR, Super Eagle and xBR-lv2 for NES/SNES/Mega Drive; Dither Blending (Sp00kyFox's GDAPT, with permission) for Mega Drive; Simpletex paper texture back.
- Status Bar: Clock & Battery and Icons TOP/BOTTOM, Wi-Fi & Bluetooth row, Apps ALL/RUNNING/OFF, Time Format; clock left, battery right; fresh installs show clock and battery at the top, nothing until the first scan.
- Screenshot hotkey (none by default): PNG in Pictures/Screenshots (#86).
- Library scan progress: bar and count on the first scan, SCANNING done/total top right on Refresh Library (#102).
- Settings → General is Interface; with the Shelf wallpaper, a Shelf row picks whose wallpaper Import and Delete act on.
- NES/Famicom, SNES and Mega Drive slot openings sized to their carts; the GBA bar on an empty shelf. Button bars and toasts fit every screen width.
- Fixed: Pokémon Gen III on mGBA no longer blocks Save & Eject after loading a state with an empty Flash; the save on disk is kept (#103). An older auto-state no longer resumes over a newer in-game save. A clear cart's lid no longer lifts with the board drawn on it. Mega Drive neutral shells take any colour. RetroAchievements sign-in fields no longer cut, B closes the keyboard first.

## v2.1.1 — 8 November 2026

- Game Boy / Game Boy Color labels: art.slot-cfw.fyi serves WebP (its index still names .png); the art proxy asks for <art>.webp first, then <art>.png, and converts to PNG for the automatic labels and Cart Studio.
- Settings → Controls: A, Up and Down can't be cleared or left keyless by a swap (slot.'s menus need them); a controller saved by 2.1.0 without one gets its own key back on load.
- Choosing a save or state folder copies slot.'s saves and RTCs, or auto-states and the manual slots mirroring the Polaroids (with their pictures), in RetroArch's layout; for files the folder holds differently the player keeps slot.'s (folder's kept as .before-transfer-<date>) or the folder's (slot.'s kept as .slot-<date>).
- Cart Studio: a fully opaque PNG picked as Custom logo is used as the Custom label.

## v2.1.0 — 6 November 2026

The repository is renamed slot-for-android: releases are tagged vX.Y.Z with slot-for-android-X.Y.Z-arm64.apk, and the updater asks slot-for-android directly (2.0 follows GitHub's redirect; 1.3 needs one manual install).

- Multiplayer over the Internet (WAN, beta) next to LAN: relay server (tools/slot-relay, one-command installer), four-digit room codes, Y Share, round-trip based input delay; Gambatte's Game Boy link stays on LAN. L1 / R1 switch LAN / WAN, shown by a house / globe slide switch.
- Settings → Controls: Port 1 / Port 2 controllers with their own bindings, player 2 on NES/SNES/Mega Drive through libretro port 2 (real, Run-Ahead and Preemptive frames); Hotkeys with SELECT, L3 or R3 as Hotkey Button, fixed fast-forward, rewind and Boktai sun; Reset to Default.
- Systems → [system] → Controls and the in-game Controls: console button layout per port, X / Y roles (GBA, GB, GBC, NES) and L1 / R1 roles (GB, GBC, NES), per system or per game.
- In-game Screen menu over the paused game with the slot rising (slot. v1.14 animations), Hotkey + Y to open and close it, live shader / color correction / palette / overlay, L1 / R1 screen size on every system; the other in-game pages are opaque. Color Correction has no default hotkey.
- Frame Blending per system: Off, Mix, Ghosting (mGBA, Gambatte and gpSP core options; slot.'s own blend for NES, SNES and Mega Drive).
- Game menu after 120 ms with a 100 ms fade; a double tap opens Save States without the menu showing first; B in Save States opened from the menu returns to it.
- Menus show six rows and scroll; settings labels give way to their values on narrow screens; Multiplayer keycaps tighten (then drop "Swap") when too wide.
- Shaders: Grid as slot. original with Pixel AA; LCD Grid V2 smear range in texels per screen pixel as upstream; AGB-001 / AGS-001 emulate upstream's 4x pass filtered to the screen.
- Settings order: General, Systems, Gameplay, Emulation, Controls, Status Bar. Systems pages titled with their system. No LABELS flash after an eject.

## v2.0.0 — 5 November 2026

Renamed slot. for Android; the installed app is called "slot.". Package name, signature, saves and settings unchanged.

- NES/Famicom, Super Nintendo and Mega Drive: scan (.nes .fc .unf .unif, .sfc .smc, .md .gen .smd .bin, ZIP), shelves, Recents/Favorites, home cart shells (Famicom, Japanese and EA Mega Drive moulds), console slot bars, ScreenScraper labels (automatic and Cart Studio), RetroAchievements (not on bsnes), RetroArch-style netplay (bsnes refused, use Snes9x).
- Cores built for arm64: FCEUmm, Nestopia, Snes9x, bsnes (0RGB1555 conversion), Genesis Plus GX, PicoDrive; default core per system.
- CRT shaders for the home consoles: zfast-crt (default), fakelottes, crt-aperture, CRT GDV Trinitron, CRT Geom Deluxe without curvature, crt-pi.
- Any screen: canvas 480 high with the panel's width (1:1 to 21:9) at native density; game laid out on the real panel off the 3:2 KONKR; bezels refitted per ratio; About sticker with slot.'s wordmark and the device name off the KONKR.
- First-install defaults per device: RESPONSIVE frame pacing except on the KONKR (panel 960x640 or model GT78-VN), Original Ratio, Watomsk overlays where the screen has room; Retroid Pocket Classic recognised by its model.
- Retroid centre key is the slot. button; SELECT+X taps it and SELECT+START saves and ejects on any handheld.
- Multiplayer screen: console-specific connectors (GB, GBC and GBA Link Cables, GBA Wireless Adapter, NES/SNES/Mega Drive controller ports 1 and 2) following the real session state.
- mGBA GBA Link with any BIOS: per-player BIOS exchange (same, built-in or file).
- mGBA Game Boy Link: direct cable between the two Game Boys (byte exchange on the master's internal-clock transfer) instead of thread lockstep; GB hooks only while two Game Boys are linked; interrupted transfers restarted on state load. Host build test in CI.
- Link desync detection every 120 frames (pair hash without the GB's screen colours) and resync from Host's pair state.
- Gambatte Link: exact two-byte TCP packet framing. Wi-Fi kept out of power save during a Link session. Live Wi-Fi interface chosen, VPN/stale IPv4 rejected.
- Share Saves renamed Share Core Saves; battery carried between mGBA and Gambatte (GB/GBC), FCEUmm and Nestopia, Snes9x and bsnes, Genesis Plus GX and PicoDrive (battery SRAM only, not EEPROM carts); mGBA/gpSP as before.
- Pixel AA in the LCD shaders (fewer taps, same picture); Simpletex LCD for GB/GBC and GBA; LCD3x default for GBA/GB/GBC; Watomsk overlays for every system.
- TWB64 028 Game.com Ver. palette, new Game Boy default on mGBA and Gambatte; SELECT+L2/R2 palettes only on Game Boy carts.
- Artwork at 3x from masters at panel density (shells, slot bars, bezels, wood wallpaper, button art); Dark, Light and Original console bars; Shelf wallpaper following the current shelf.
- Real shell colours: Classic NES Series, Famicom Mini, Donkey Kong Land, European Pokémon Pinball.
- Boktai: AUTO sun following the time of day.
- SELECT+Up/Down screen size, SELECT+Left/Right Run-Ahead; game menu Color Correction and GBC Shader rows fixed; no Color Correction row for the Game Boy.
- Save states kept in step with RetroArch both ways; Gambatte states converted between RetroArch core versions.
- Faster scan (ES-DE folders of other systems skipped) and label fetching.
- First Game Boy frame after the LCD turns on kept blank on mGBA; shelf kept drawn during a held letter jump; battery and clock 12 px from the edges on narrow screens; charging icon whenever plugged in.
- Updater accepts the slot-for-kpa and slot-for-android repositories, konkr-v and v tags, slot-for-konkr and slot-for-android APK names.

## v1.3.4 — 27 October 2026

- Analog stick: the first centred stick event reaches Android again, so its stick-to-D-pad conversion releases the direction (#68).
- Libretro sensor interface: accelerometer and gyroscope from Android, in RetroArch's Android units and rotation; MBC7 tilt axes inverted as mGBA expects (#67).
- Boktai 1/2/3: per-game Sun setting (0..8 / 0..10, one gauge bar per level; SENSOR with a light sensor), handed to mGBA through slot_mgba_set_sun so resumed games keep it; L3/R3 and SELECT+L2/R2 adjust it; starts at 0 so the game calibrates in the dark (#69).
- Sensor cartridges start on mGBA instead of gpSP; MBC7 cartridges on mGBA instead of Gambatte.
- Core options are available in retro_init: Gambatte now shows the GB/GBC boot ROM (#71). Gambatte rumble level 10.
- An empty save state is refused instead of crashing mGBA.

## v1.3.3 — 26 October 2026

- GB/GBC multiplayer over Wi-Fi (SELECT + HOME, Host/Join). mGBA: GB lockstep link, cartridge identity for GB/GBC, peer ROM .gb/.gbc, Pokémon Gold/Silver/Crystal clock kept during the link. Gambatte: Game Link (netlink) driven by HOST/JOIN, with reconnect, timeouts and a serial shift fix.
- In-app update: the Android installer starts in its own task, so "App installed" no longer gets stuck when the old slot. task is killed.

## v1.3.2 — 26 October 2026

- RetroAchievements on GBA: achievement RAM is exposed when Run-Ahead saves a state before the first frame (Super Mario Advance "Core does not expose achievement RAM").
- RetroAchievements: no "tracking interrupted" after activating a large achievement set (Pokémon Emerald); larger evaluator frame queue and logcat diagnostics.
- No "Couldn't import BIOS files" toast after a reboot with slot. as the home app; the silent startup restore retries quietly. Shorter "BIOS ready." toast.
- Controls no longer frozen for ~2 s after waking the console: Wi-Fi and Bluetooth status are read off the UI thread.

## v1.3.1 — 25 October 2026

- Fixed "Couldn't save" on Save and Eject for Pokémon Gen III games on mGBA that had not been saved in-game yet. The Flash guard now only refuses an image that would replace a complete save on disk.

## v1.3.0 — 24 October 2026

- **Gambatte** as a second core for Game Boy and Game Boy Color, picked on a drawn GB pak board; battery saves carried between mGBA and Gambatte.
- Settings → Systems: one page per system with a **Default Core** row; a cart's own core choice still wins.
- GB/GBC screen sizes on L1/R1: Integer, Original Ratio (10:9, sharp-bilinear when no shader is picked) and Stretch.
- Watomsk's Game Boy, Game Boy Pocket and Game Boy Color overlays (with permission), adapted to 3:2; a toast explains when a bezel cannot be shown.
- Live GB Palette row and button-art legends, as slot. 1.8.1.
- Visuals drawn at the KONKR's native 960x640 density; redrawn status bar icons.
- Controls: direct, unbuffered hat D-pad; quick taps kept between two core frames; NATIVE runs one core frame per swap as RetroArch; low-latency audio output and display priority for the emulator thread.
- Adaptive Link Cable input delay (mGBA Cable).
- Clearer messages and menu labels; Status Bar settings page.
- Faster launch after idling on the shelf; smooth first scroll after ejecting a game.
- New first-install defaults: Fast Forward 3x, Rewind 3x, X/Y Buttons A/B, GB Palette GBC Green, no GB/GBC bezel. Existing settings are kept.
- Removed: the original Linux Slot app, retired pacing modes and beta experiments (controlled EGL presenter, latch wait).

## v1.2.3 — 23 October 2026

- New **Native** Frame Pacing, the default: the display clocks the core as in RetroArch, with a 48 kHz windowed-sinc resampler, dynamic audio rate control and GPU hard sync. Measured on KONKR as smooth as RetroArch (2 late frames in 2 minutes) at lower latency.
- **Responsive** Frame Pacing for the lowest latency (VSync callback loop with automatic Frame Delay).
- All previous pacing modes (SYNC LAB, Standard, Display Sync and lab modes), global and per game, migrate to Native. Link keeps its own lockstep pacing.
- RetroArch-style Run-Ahead with a second instance and Preemptive Frames; Run-Ahead stays OFF by default.
- Game Boy / Game Boy Color audio played at its real 131072 Hz rate.
- Rewind speed 1x/2x/3x/5x, per ROM and core; 2x default as in original slot.
- Fast Forward can be set to Off (from original slot. 1.8.1).
- Save State Switcher asks before deleting a state (from original slot. 1.8.0).
- Durable settings, profiles, favorites and recents; battery saves written off the graphics thread with barriers before rewind, state restore, suspend, eject and Link.
- Event-driven RetroAchievements evaluation.
- Upstream mGBA MBC2 save RAM, FLASH1M bank and DMG palette fixes; gpSP serial session fix.
- Smoother game start and fewer per-frame allocations in audio and rendering.

## v1.2.2 — 20 October 2026

- **SYNC LAB** emulation pacing; new installs default to SYNC LAB with Run-Ahead OFF. Existing settings and per-game overrides remain unchanged.
- ZIP ROM loading for GBA/GB/GBC with bounded, read-only extraction, stable game identity and RetroArch saves/RetroAchievements compatibility.
- Retry logic for transient official cartridge label download failures, without overwriting user labels.
- Improved GB/GBC Cart Studio and shelf cartridge material matching, including ZIP ROMs.
- Targeted mGBA **Drill Dozer** Game Boy Player mode compatibility fix.
- SleepManager **0.7.3 Status API v1** support for the shelf indicator, read-only and queried off the graphics thread, with legacy fallback.
- Better audio startup, additional pacing/audio diagnostics and QA regression coverage; native JNI export validation in signed APK CI.
- Preserves single-real-frame SYNC LAB display cadence after an experimental double-frame recovery was rejected for its perceived control/visual regression.
- Run-Ahead audio optimization intentionally deferred to **v1.2.3**.

## v1.2.1 — 18 October 2026

- Optional saved **12-hour / 24-hour clock** setting in START → Settings → Interface, based on a contribution by [Its-TroyM](https://github.com/Its-TroyM) ([PR #2](https://github.com/Baggio94/slot-for-kpa/pull/2)).
- Improved About, Software Update and RetroAchievements spacing and alignment.
- More consistent white Wi-Fi, Bluetooth and app integration icons; transparent, automatically stacked background progress indicators.
- Automatic label scanning uses the validated v1.2.0 downloading logic, with clearer progress and diagnostics.
- All v1.2.0 features and in-place upgrade compatibility preserved.

## v1.2.0 — 18 October 2026

- Automatic official Cart Studio artwork downloads for missing cartridge labels.
- Better matching of translated, patched and regional ROMs.
- Low-priority ROM preloading to reduce launch time.
- Built-in software updater with optional automatic checks.
- Browsing, performance, navigation and stability improvements.

## v1.1.0 — 16 October 2026

- KONKR Pocket Advance-focused ARM64 port of original [slot.](https://slot-cfw.fyi/) v1.7.0.
- RetroAchievements with offline unlocks, native Cart Studio, and Android app launcher.
- Link Cable and Wireless RFU multiplayer for compatible games.
- RetroArch/Syncthing-oriented saves and save states.
- Screen customization, shaders, controller integration and performance improvements.

Older pre-release development milestones remain accessible through commit history and prior tags.

Original slot. by [Brandon Kowalski](https://github.com/BrandonKowalski/slot) and contributors. Unofficial Android port distributed under the GPL-3.0 license.
