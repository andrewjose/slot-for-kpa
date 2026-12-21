# UP: three ports from upstream (review rows U3, U4, U5, U6)

## Plain language
- If slot. hits an internal error while drawing a frame, it now writes your in-game save before closing.
- If Save and Eject can't write your save (full or pulled SD card), a SAVE FAILED menu offers **Retry**, **Cancel** (back to the game menu) or **Eject Without Saving**. Nothing is thrown away unless you pick the last one.
- With changed hotkeys, SELECT or the Hotkey Button no longer stays "held" after a menu or an eject.
- The Hotkey Button can be any of B, C, X, Y, Z, L1, R1, L3, R3, SELECT, START: Settings > Controls > Hotkeys > Hotkey Button, press A, then the button.
- Six-button pads: C and Z can be mapped (for example to the Mega Drive's C and Z), and a connected six-button pad adds a C / Z shortcut row to other systems' Controls (not PlayStation).

## Engineer level
- **Panic guard.** A Rust panic that reaches an `extern "system"` JNI function aborts the process with the game unsaved. `nativeDrawFrame` now runs the frame inside `catch_unwind` (`frame_guard.rs`); on a panic it logs, saves battery/RTC (no resume state: the core may be mid-step) inside a second `catch_unwind`, waits up to 1 s for the log writer, then aborts. No build profile sets `panic = "abort"`, so unwinding works. Not covered: panics inside libretro callbacks (they cannot unwind through C) and other threads.
- **SAVE FAILED.** A new `ShelfOverlay::EjectFailed` menu over the paused game. Discard sets a one-shot flag and re-runs the normal eject path, which skips writing and publishes no sync event. One thing is still written: the "battery newer than the auto-state" guard, so an old resume state cannot roll back an in-game save that did reach disk. When the save on disk is still the one the session opened with, the guard is not written and the resume state stays usable.
- **Held keys (#138, #139).** Both bugs existed here; the tests failed before the fix. Releases are now recorded before the custom-hotkey dispatcher consumes them, and Save and Eject / Android pause clear held hotkey state. Upstream has no dedicated #138 test, so one was written.
- **Remap and C/Z.** Controls saved earlier load unchanged. New data is appended only: `C` and `Z` at the end of the button list, `cz` at the end of a port layout. A pad that had mapped its C or Z key to another button keeps it there.

## Deep technical
- Files: `frame_guard.rs` (new), `debug_log::flush_wait`, `runtime/jni_exports.rs` (`draw_frame`, `save_after_panic`); `runtime.rs` (`EjectFailed`, `eject_failed_key`, `MENU_TEXT` 178-181, cursor kind 43); `game.rs` (`discard_unsaved`, `cz_role`); `controls.rs`, `runtime/controls_ui.rs`, `MainActivity.kt` (controller JSON `cz`).
- Upstream sources: 3.3.0 frame guard, `1662f89c`, `14e9a9e9`, `63c38b7f`, `587f8b07`.
- Differences from upstream: upstream puts C/Z in joypad bits 12/13, which are PlayStation L2/R2 here. All 16 `ButtonMask` bits are used, so C/Z share bits 14/15 with L3/R3, which only a PlayStation game receives. Therefore PlayStation gets no C / Z row and C/Z play nothing there (`disc_controls`), and a session without layouts strips the bits on other systems. The C / Z row omits "Rewind / Fast Forward" (the hotkey model only has L1/R1 for it).
- Known edge: L1 or R1 as the Hotkey Button takes that key away from an L1/R1 role (including Rewind / Fast Forward).
- Downgrade: an older build ignores `cz`, `C`, `Z`, and reads a remapped Hotkey Button outside SELECT/L3/R3 as SELECT.
- Tests: `frame_guard::tests` (injected panic), `controls::tests` (plain `--lib`); `runtime/eject_hotkey_tests.rs` (`--features runtime-tests`, needs `RUSTFLAGS="-L <dir with libEGL.so>"`; a real session on the fixture core with an unwritable save).
- Not verified on a device: all Android behaviour, the Kotlin change (CI compiles it), a real six-button pad.
