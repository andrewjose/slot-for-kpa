# WP-13 notes (Server Library screen) for WP-12 and review

Files: `roms/ServerLibraryModel.kt` (pure, JVM-tested by `ServerLibraryModelTest`, 9 tests), `roms/android/ServerLibraryActivity.kt` (UI),
`roms/android/ServerLibraryDevice.kt` (SAF glue: ROM folder lookup, scan, hash, free space, conflict renames), manifest `<activity>`.
The Activity and the device glue are CI-unverified: they were only type-checked against hand-written Android stubs.

## Starting it (WP-12)
`Class.forName("fyi.slot.konkr.roms.android.ServerLibraryActivity")`, plain `startActivity(Intent(activity, cls))`. Public class, `exported=false`.

## What WP-12 should provide (all optional; defaults below)
`ServerLibraryHooks` (in `ServerLibraryActivity.kt`), each hook wins when set, otherwise the screen reads the `slot-roms` SharedPreferences file:
| Need | Hook | Default pref key |
|---|---|---|
| per-system mode | `modeOf(system) -> RomMode` | `mode_<system lower case>` = `auto` / `on-demand` / `off` (default on-demand) |
| device ignore rules | `deviceRules() -> String` | `device_rules` (text) |
| first-push answers | `pushAnswered()`, `setPushAnswered(set)` | `push_answered` (string set of lower-case system folders) |
| request check | `onOpened(ctx)` (background thread, on open and every 30 s) | none |
If `RomSyncPrefs` uses other key names, either rename them to these or set the hooks.

## Behaviour choices
- Data: cached `server-index.json` first, then `GET /roms/index.json?include_ignored=1&units=1` with If-None-Match (same query Clean Up uses). Markers come from the planner (`RomSyncPlan.plan`, run SYNC, every system treated as on-demand so Off systems still get markers); hashes are computed lazily by the planner (size match only).
- Marker priority (one tag per row): HIDDEN > CONFLICT > UPDATE > REMOVED HERE > PARTIAL > INCOMPLETE > ON DEVICE.
- Get = `RomSyncPlan.planGet`; Fetch Missing = planGet over units whose roll-up is MISSING or INCOMPLETE (always confirms); Sync This System = `RomSyncPlan.plan(SYNC)` with the 7.3 first-push question. Single selected unit, only GET/UPDATE actions, free space known, nothing removed-here to clear, no notes: starts at once; otherwise a confirmation; plan blocked by space: confirmation with Get disabled.
- Conflict renames (local copy renamed or moved into `<title> (from <device>)/`) use `DocumentsContract.renameDocument` / `moveDocument`; if one fails that file's download and upload are dropped (nothing overwritten).
- Wi-Fi-only on mobile data: asks "download anyway?" before queueing. Queue items are added with `RomRuntime.queue(ctx).add`, then `RomTransferService.start(ctx, manual = true)`.
- Targets are always SAF (`RomTargets.saf(tree, rel)`), also when All files access is granted (the SAF sink works for both); own system folder replaces the All Systems folders (RomFolders rule).
- The "Set up Cloud Saves first" state shows the message in the header; the button that opens the Cloud Saves page is WP-12's (action 57).
