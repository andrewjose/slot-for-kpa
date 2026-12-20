# WP-12 notes (ROM Sync UI wiring) for review and merge

Files: Rust `runtime.rs` rows 175-177 / actions 61-63; `roms/RomUiText.kt`, `RomStatusHub.kt`, `RomSyncPrefs.kt` (pure, `RomUiTextTest` 5 tests);
`roms/android/RomUi.kt` (hooks, planning glue, enqueue, requests, first-push question), `RomSettingsPage.kt` (ROM Sync page and sub-pages),
`RomLocal.kt` (SAF/File scan, move, delete); `SlotStatusIndicators.kt` (`roms` glyph + `ROM_*` glyphs); `MainActivity.kt` (three action lines, lazy `romUi`, `RomTransferGate.playing` in the pulse, `romUi.start()` posted after the status bar is built).
Android classes are CI-unverified (no Android SDK locally).

## Merge notes
- Pref keys follow WP-13: `mode_<dir>` = auto | on-demand | off, `device_rules`, `push_answered` (string set), `wifi_only`, `charging_only`.
- Server Library: `Class.forName("fyi.slot.konkr.roms.android.ServerLibraryActivity")`; RomUi does not reference `ServerLibraryHooks`. After merging WP-13 add one line in `RomUi.start()`:
  `ServerLibraryHooks.onOpened = { onServerLibraryOpened() }` (method exists).
- `RomCleanUpPage.deleteLocal` now calls `RomLocal.delete` (the index stores target strings, `tree\nrel`, which `Uri.parse` could not delete).
- Background passes never ask the first-push question; Check Now asks it. A system waiting for the answer simply does not push.
- Download folder for a system: its own ROM folder, else an existing matching sub-folder of an All Systems folder (any case), else lower-case name under the first All Systems folder. File form only when All files access is granted and the tree is a real path.
