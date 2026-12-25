# Debug Log (slot AJ 3.0.9)

## 1. Plain language

slot. now keeps a diary of what it does: which game it started, with which emulator, which BIOS files it found, and the real reason when something fails. Before, that reason went to a developer tool (adb), so "Couldn't start Geolith." was all you saw.

- Where it is: `Android/data/fyi.slot.konkr/files/logs/slot-log.txt` on the device (plus `slot-log.1.txt`, the older half). Every time you leave slot. (Home button, sleep), a copy also goes into a `logs` folder inside your chosen save folder, so it shows up on your PC with your saves (Syncthing or USB).
- Settings > Interface: **Debug Log** ON/OFF (on by default, it stays under about 1 MB), **Save Log** (copies it to the save folder now, or opens Android's share menu when there is no save folder), **Clear Log**.
- Error messages now have a second line saying why: for example "Couldn't start Geolith." then "Neo Geo MVS needs sp-u2.sp1 inside neogeo.zip (not found); add it or pick another Region or System". If the reason is too long, the message says it is in the Debug Log.
- It never writes your account names or full folder addresses, only file names.

### Asking for the log from the PC (3.3.0)

Library > ROM Sync > Sync Settings > **Answer Debug Requests** (Off until you turn it on, on each device by itself). With it on, `python slot_roms.py report <device>` on the PC asks the device for its status and Debug Log, waits for them and saves them in a folder.

- The device answers while slot. is open on the shelf (it looks once a minute), when it starts, when you come back to it or eject a game, and in its check every few hours. Never during a game, and not with Cloud Saves Off. Wi-Fi Only does not hold it back: it is about 1 MB at most.
- It goes to your own server only, into `slot-saves/_logs/<device>/`, and each answer replaces the last one. slot. then says "Debug report sent to your server".
- The password, your user name, the server's name, network addresses and Tailscale names are masked. **Names of games and files are not**, and anyone with a login on your server can read the report.
- A password you no longer use can only be masked in lines that were written while it was the current one. Clear Log removes old lines.

## 2. Engineer level

The app is a Kotlin Android shell around a Rust library (JNI). Diagnostics used to go to logcat only: Rust through `game::log_launch_timing` (tag `SlotKONKR`) and Kotlin through `android.util.Log`. On-screen errors (`runtime::set_error_message(message, detail)`) showed `message` and logged `detail`.

Design:

- **One writer, in Rust** (`crates/slot-android/src/debug_log.rs`). Callers format a line and `try_send` it on a bounded channel (2048 lines) to a dedicated thread; a full channel drops the line. The render/emulation thread never waits on disk I/O or a lock (the sender is behind `try_lock`). The writer buffers (16 KiB `BufWriter`) and flushes on an ERROR line, every 2 s when idle, and on `flush()` (Android `onPause`).
- **Ring**: `slot-log.txt` up to 512 KiB, then renamed to `slot-log.1.txt` (replacing the older one) and a new file starts. Size survives restarts (the writer reads the current length on open).
- **Format**: `YYYY-MM-DD HH:MM:SS.mmm LEVEL tag message`, local time via `localtime_r`, one line per entry (newlines become ` | `), messages capped at 4 KiB.
- **Kotlin** logs through `SlotLog` (`android/app/.../SlotLog.kt`), which has `android.util.Log`'s `d/i/w/e` signatures; the files that matter import it as `Log`, so call sites did not change. Each call still goes to logcat and, once the native library is loaded, to the file (`nativeLog`).
- **Where** (the trade-off): Rust cannot write through Android's Storage Access Framework (SAF, the permission model for user-picked folders), and writing every line through SAF would be slow. So the live file is in the app's external files folder (`getExternalFilesDir`, no permission, visible over USB/MTP; some Android 11+ file managers hide `Android/data`), falling back to the private files folder. Visibility on the PC comes from a **mirror**: on every pause, and on Save Log, Kotlin copies both files into `logs/` of the chosen save folder through SAF. Save Log falls back to the share sheet (`FileProvider`, authority `<package>.updates`, paths in `res/xml/slot_update_paths.xml`).
- **Session header** (`nativeLogStart`): version name, manufacturer + model, API level, and the BIOS folder's file names and sizes.
- **What gets logged now**: every `log_launch_timing` line; every `set_error_message` cause (ERROR); a `Launch:` line per game (system, `stem.ext`, core); for Neo Geo and FDS the BIOS files seen and the Neo Geo System/Region and what the BIOS ZIP holds; bundled-BIOS seeding (what the APK carries, why a file is skipped) and BIOS folder imports; each library scan (roots by short name, games per shelf); menu key presses (device, Android code, slot. code, whether Swap Menu A/B swapped it, or "no controller, as is").
- **Privacy**: `debug_log::redact` cuts any `content://` URI to its last path part; tags and messages from Kotlin pass through the same function.
- **Errors on screen**: `error_text` puts the cause on a second line when it is at most 140 characters, else "Details in the Debug Log". `GameSession::open` now names the failing step: core file missing vs ROM cache missing, "<core> core didn't open", and "<core> couldn't load the game (core refused <file>)" with a per-system hint (`load_error`).
- **Setting**: `Settings.debug_log` (serde default `true`, so older settings load with it on); MENU_TEXT rows 161-163; value key 110 (ON/OFF faces).

### The debug report

The PC cannot reach the device (it has no open port), so this uses the mailbox ROM Sync already has: the PC appends `{"op":"report"}` to `slot-roms/_requests/<device>.json`, the device polls that file with a conditional GET (a 304 costs next to nothing), and answers with ordinary files on the same server. `status.json` is written last and carries the request's id, so the PC knows when the answer is complete. The names are fixed because the client can never delete anything on the server: a new name for each report would pile up.

`status.json` says what the screen cannot: which rule decided the cloud icon (`cloud.why`), what waits and why, the ROM queue with its errors, and each system's mode. The icon and its reason come from one function (`CloudStatusMachine.rule`), so they cannot disagree.

Masking happens a second time at the upload, whatever was masked when a line was written: the Debug Log may hold lines from before the account was set. Values are masked first and written as JSON afterwards, since escaping could hide a password from the search. If the log cannot be masked, it is not sent; if the status cannot be, nothing is.

## 3. Deep technical

Files: `crates/slot-android/src/debug_log.rs` (module, tests), `game.rs` (`log_launch_timing` tee, `load_error`, step messages, Neo Geo/FDS BIOS lines, `host_core_launch_tests`), `runtime.rs` (`set_error_message`, `error_text`, `ERROR_DETAIL_MAX = 140`, MENU_TEXT 161 "Debug Log" / 162 "Save Log" / 163 "Clear Log", `DEBUG_LOG_KEY = 110`, `SAVE_LOG_ACTION = 53`, `general_rows`, `cycle_general_row`, launch line in `prepare_game_core`), `runtime/jni_exports.rs` (`SlotLog.nativeLog(int,String,String)`, `nativeLogStart(String dir, String version, String model, int api)`, `nativeLogFlush()`, `nativeLogEnabled(): boolean`; raw `nativeKey` logs "no controller"), `runtime/controls_ui.rs` (`pad_key` logs menu keys), `settings.rs` (`debug_log`).

Kotlin: `SlotLog.kt`; `MainActivity.kt` (`SlotLog.start` after `nativeConfigure`; UI action 53 `saveDebugLog`; `onPause` mirror on `screenshotWorker`; scan line in `scanLibrary`); `BiosLibrary.kt` (seed/import lines); `RomFolders.countsByPlatform`; `res/xml/slot_update_paths.xml` (`external-files-path logs/`, `files-path logs/`).

Writer protocol: `Msg::{Line{text,flush}, Dir(PathBuf), Flush, Clear}`. Lines before `Dir` are held (512 max) and written first once the folder is known. `Clear` deletes both files; the next line reopens. JNI `nativeLog` returns at once when the setting is off.

Levels: Rust `Debug/Info/Warn/Error`; Android priorities map `<=3 DEBUG, 4 INFO, 5 WARN, >=6 ERROR`.

### Debug report

- Files: `roms/RomRequests.kt` (`answerReports`), `roms/RemoteReport.kt` (JSON, `RemoteScrub`, upload; pure), `roms/android/RemoteReportSender.kt` (collects; `SlotLog.flush()`, 200 ms, `SlotLog.files()`), `roms/android/RomSyncCore.kt` (`report`), `roms/android/RomUi.kt` (60 s timer, 5 min after a failure, stopped in `onBackground`), `saves/cloud/CloudStatus.kt` (`rule`, `why`, `explain`, `CloudStatusHub.report`), `CloudUi.debugReport`. Tests: `RemoteReportTest`, `RomRequestsTest`, `CloudStatusTest`, `RomSyncPagesTest`.
- Setting: `remote_report` in the preferences file `slot-roms`, default false, not in Settings Backup.
- Request states: off = FAILED "debug requests are off on this device"; sent = DONE; no answer, 5xx or a second 412 = WAITING, tried again at the next read; 401, 403, 413 and client refusals = FAILED. Of several open reports the newest is answered; the others become DONE "answered by a newer request" once it is through.
- Upload: `mkdirs`, then for each file PROPFIND depth 0 and PUT with `If-Match`, or `If-None-Match: *` when it is absent; on 412 once more. Order: `slot-log.txt`, `slot-log.1.txt`, `status.json`.
- `status.json` version 1: `version, request_id, device, generated` (UTC)`, utc_offset_min, app_version, model, android_api, cloud{}, roms{}, requests[], logs[{name,bytes}]`. Limits: 50 open and 20 failed queue items, 100 `needs_you`, 100 `waiting`. `cloud.known` is false in a cold process (the job): only the stored lines are given then. No server address, no account, no folder URI (a queue item's target is left out). `free_bytes` -1 is unknown.
- Masked in every log line and every JSON string but `request_id`: `Redact.logLine` with `CloudPrefs.logSecrets()` (password, also URL-encoded, and host, in any case; IP addresses; login headers), user name and host as whole words, `*.ts.net`, bare IPv6, `content://` URIs. An unfinished last log line is dropped: half a name would not be recognised.
- The request processor is made again when the account or the device name changes, so a request read from one server never sends a report to another.

### Host launch check (Neo Geo / FDS)

`game::host_core_launch_tests` open real host-built cores through `GameSession::open` exactly as the runtime does (BIOS folder, `CoreLinks/geolith-system` links, `RomNames` alias, init options). They are skipped unless `SLOT_HOST_CORES` names a folder holding `libgeolith_libretro.so` (Geolith f91bfde, `make -C libretro`), `libfceumm_libretro.so` (FCEUmm ac0d00a, `make -f Makefile.libretro`), `neogeo.zip`, `disksys.rom`, `game.neo`, `game.fds`. Run with `--test-threads=1` (one libretro core may be open per process). Result on 2026-12-08: both start (Geolith picks `uni` with a ZIP naming uni-bios_4_0.rom, sfix.sfix, sm1.sm1, 000-lo.lo; FCEUmm loads a real .fds with an 8 KiB disksys.rom). So the Rust launch path itself is sound when the BIOS is in `files/BIOS/`.

### Known limits

- Kotlin is not compiled in the cloud workspace; CI compiles it.
- The pause mirror copies up to about 1 MiB through SAF each time slot. leaves the foreground (on a background executor).
- A process killed between flushes loses at most the last 2 s of lines (errors are flushed at once).
- Not verified on a device: file manager visibility of `Android/data`, the SAF mirror, the share sheet.
