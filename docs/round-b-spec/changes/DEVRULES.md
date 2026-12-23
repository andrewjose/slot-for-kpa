# DEVRULES: per-device ignore lists kept on the PC (3.3.0)

## Level 1: Plain

You can now tell the PC which games a particular handheld should skip, for example "no PS2 on the KPA". You make one small text file on the PC, once. Nothing has to be typed on the handheld, and **the server program on the PC does not need updating**.

**Do this once per handheld:**

1. On the handheld: **Library > ROM Sync > Sync Settings > Ignore Rules**. The first row says `PC list for <name>`. That `<name>` is what the folder must be called. Tap it to see the whole path.
2. On the PC, inside your ROM folder (the one the server was started with), create `_devices\<name>\.slotignore`. Make the folders if they are not there.
3. Put one rule per line. To skip PlayStation 2:

```
/ps2/
```

4. On the handheld, open Ignore Rules again (or press Check Now). The row changes to `1 rule(s) in effect`.

With Notepad: in Save As, set "Save as type" to **All files** and name it `.slotignore`. If Notepad names it `.slotignore.txt` anyway, that is read too.

Skipped games are not downloaded and not uploaded. **Nothing is deleted**, on the handheld or on the PC. Games already on the handheld stay and can still be played. Deleting the file brings everything back at the next check.

## Level 2: Engineer

- ROM Sync already had three ignore layers (built-in and app defaults, the shared `.slotignore` on the PC, the list typed on the device). This adds one between the shared list and the typed list: a file per device on the PC. Order matters as in `.gitignore` (the last matching rule wins), so a `!` line in a device's file brings back what the shared file skips, and the device's own list still has the last word.
- `_devices/` under the ROM folder is where each handheld already writes its status file. The server never lists it as content and refuses client writes to anything there but the status file, so the rules file is edited on the PC only, but any signed-in client can read it. The app reads it with a plain `GET`; the server at commit `538813ce` already answers that, which is why the PC needs no update.
- The app keeps the last good copy, like a cached config:

| What the read gives | Effect |
|---|---|
| the file | replaces the copy |
| 404 for both names | no extra rules (the copy is emptied) |
| offline, sign-in or server error | the copy stays |
| not text, or over 64 KB | the copy's rules stay; the page says why |
| error and there was never a copy | the check counts as failed, so nothing is planned yet |

- A line that cannot be parsed is skipped and listed on the page; the other lines apply.
- Downloads that were already queued when a rule appeared leave the queue at the next check, when the queue starts, or when the Ignore Rules page is opened. A running one is cancelled. Part files stay (swept after 7 days). Requests sent from the PC that lose files this way are not reported as failed. This also applies to the shared list and the typed list.
- A system whose server files are all skipped no longer causes a "no folder for ps2" style note.

**Limits.** The name is the Cloud Saves **DEVICE NAME** (by default the Android model name). Renaming a device means renaming the folder. The web page `/roms/` and the `slot-roms` command line tool do not show or apply these files. If the **shared** file skips a whole system and a device file brings it back, the handheld needs a folder for that system already: the app does not make one for a system the server marks as skipped.

## Level 3: Deep

- Path: `<roms-root>/_devices/<folder>/.slotignore`, then `.slotignore.txt`. `<folder>` = `RomPcRules.folderOf(deviceName)` = `RomSyncPlan.sanitizeDevice` (keeps `A-Z a-z 0-9 space . _ -`, max 24) with trailing dots and spaces cut, `device` if empty. It is the status file's folder except for a name ending in a dot, which the server refuses anyway.
- Request: `GET slot-roms/_devices/<folder>/.slotignore`, limit 65,536 bytes. `.slotignore` is not caught by the server's `.slot-*` refusal (no dash).
- Encodings: UTF-8 with or without BOM, UTF-16 LE/BE with BOM. A NUL after decoding means "not text".
- Copy: `filesDir/rom-sync/pc-rules.json` = `{"device","file","text","problem"}`, written atomically. `file: null` means a definite "the PC has none".
- Layers: `IgnoreRules.deviceLayered(server, device, pc)` -> built-in, device-default, server, `PC device`, device. A decision reads, for example, `ignored by PC device:1 /ps2/`.
- When it is read: after every successful listing in `RomSyncCore` (passes, requests, setup, Clean Up), after the Server Library's own listing request, at the start of a queue run, and when Ignore Rules opens. Planning uses the stored copy.
- Queue: `RomQueue.dropIgnored` removes every item that is not done or running; a running one gets its cancel flag (`RomCancelFlags`). `RomRequestTracker.skipped` lowers each request's expected count, or finishes it as `skipped by an ignore rule`.
- Server: no change. `test_roms_server.py` pins the behaviour; the same test passes against the `538813ce` server files.
- Code: `roms/RomPcRules.kt`; tests `roms/RomPcRulesTest.kt`, one case in `RomSyncPagesTest.kt`. The Android glue is compiled by CI only.

## Device checklist

Not yet tried on a device.

1. Ignore Rules shows `PC list for <name>` as its first row; before any file it says `No file on the PC`.
2. Create the file with `/ps2/`. Open Ignore Rules again: `1 rule(s) in effect`. Tap it: the path and the rule are shown.
3. Test a Path `ps2/x.iso`: skipped, by a `PC device rule`.
4. Check Now: no PS2 downloads. Server Library shows PS2 games as HIDDEN. PS2 games already on the handheld are still there.
5. Turn on airplane mode, reopen slot: the row still says the rule is in effect.
6. Queue some PS2 downloads first (delete the file, Get a PS2 game, pause it), then create the file and press Check Now: they leave Transfers.
7. Delete the file, Check Now: the row says `No file on the PC` and PS2 is offered again.
8. A second handheld without a file behaves as before.
