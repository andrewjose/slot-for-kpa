slot AJ 3.3.0: andrewjose's fork of slot. 2.2.2.

`slot-aj-3.3.0-arm64.apk` and `slot-for-android-3.3.0-arm64.apk` are the same file. Install it over 3.2.0: games, saves and settings are kept. Checksums are in `SHA256SUMS.txt`.

The owner playtested and approved this release. The items below were not each checked separately on a device.

## Before you update
- Take a server backup, and update every device. A 3.2.0 device still syncs, but does not know the Polaroid slots.
- **Every system you never set now starts Off** in ROM Sync. Turn on what you want synced. Systems you set keep their setting.
- If a game is in two All Systems folders, read "Save names and copies" in the [changelog](https://github.com/andrewjose/slot-for-kpa/blob/v3.3.0/CHANGELOG.md).
- If you run the save server, update `tools/save-server` too (needed for Debug requests).

## Changed since 3.2.0
**Saves**
- A game's save and states go by its ROM's file name, wherever the file is. The same game in two folders shows once when the files are identical.
- Each of the ten Polaroid slots is the same on every device. A slot changed on two devices is asked about.
- Fixed: games in two All Systems folders never reached the save folder or the cloud.
- Fixed: zipped GB, GBC, GBA, Neo Geo and Disk System games now sync saves and states.
- Fixed: Neo Geo and Neo Geo Pocket saves come down from the cloud; several cases where a newer save could be replaced without a question.
- A Didn't Sync list gives the reason for each item that could not sync.

**Sync**
- Sync Now is the second row of the MENU and syncs saves, states, then ROMs. Its DETAILS row shows what is running or waiting.
- Keep Screen On for long syncs and downloads.
- Fewer requests and less file reading in a state sync. No speed-up has been measured.

**ROM Sync**
- A ROM you changed on the device is never renamed or replaced unasked; it is listed under Needs You.
- Per-device ignore rules; other emulators' save, state, cheat and patch files are not synced as ROMs.
- Debug requests from your PC (off by default).
- The Server Library fits small square screens.

**Elsewhere**
- Set Up From Server: a new device from server address to playing.
- Delete a game from this device (SELECT, then L1). Clean Up ROMs has Select all.
- Labels: an interrupted or offline download is no longer recorded as "no label", and retries are quicker.
- Fast Forward sound at normal pitch where Android refuses to stretch it.

## Known issues
- **Fast Forward sound can be silent** although it shows On. Cause unknown; turning the row Off and On fixed it the one time it was looked at.
- A ROM renamed on the PC starts with an empty save (rename it back to get the save).
- The same file name on GB and GBA (or NES and Disk System) is one save until one of them is started.
- A save state much smaller than an unfinished one on the server does not replace it.
- Questions about two saves do not always name the other device.
- ROM Sync's Needs You has no "leave it like this".
- A label already marked "no label" stays so until Rescrape label or Redo All Labels.
- Set Up From Server: B on a finished ROM Folder page goes back to the server form.

Full list: [CHANGELOG](https://github.com/andrewjose/slot-for-kpa/blob/v3.3.0/CHANGELOG.md). Overview: [docs/release-3.3.0.md](https://github.com/andrewjose/slot-for-kpa/blob/v3.3.0/docs/release-3.3.0.md).
