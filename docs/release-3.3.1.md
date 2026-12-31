# slot AJ 3.3.1

The changes since 3.3.0 at three levels. The owner approved the release. Six-button pads passed the owner's check on a
Retroid Pocket Classic; hiding systems and the APPS shelf were not checked separately on a device. "Not released" or
"not tried" lines in older sections of the linked documents date from when those parts were written.
Full list: [CHANGELOG](../CHANGELOG.md). Release text: [release-notes-3.3.1.md](release-notes-3.3.1.md).

## 1. Plain language

- **Pads with six buttons just work.** Mega Drive games use all six. On Super Nintendo, Game Boy Advance and
  PlayStation, C and Z are extra shoulder buttons for the heavy attacks. With the handheld's own buttons, press C or Z
  once before the Mega Drive layout changes.
- **Hide the shelves you don't want:** Settings > Interface > Shelves. Nothing is deleted.
- **Put apps on the shelf:** in Apps, press X on an app. It appears on the APPS shelf, after Favorites. A opens it.
- **Small annoyances:** with every system hidden, Cart Studio says "No games yet"; a folder warning may cover part of
  an app's case; zipped games must be .zip, not .7z.

## 2. For software engineers

- **Button defaults are computed, not saved.** They are worked out when a layout is resolved, so anything set on a
  Controls page wins. Android may report buttons a pad does not have, so the Mega Drive default on the built-in pad
  waits until C or Z has really been sent once.
- **Hiding is a view filter.** Each system keeps its slot in the shelf list, so saved positions stay valid; its items
  are held aside in memory. The library scan and ROM Sync do not know about the setting.
- **The APPS shelf crosses the two halves of the program.** Kotlin owns the installed apps, icons and launching; Rust
  draws the shelf. They share a small JSON file, written atomically, and a flag says when to reload it. An app is an
  ordinary cart whose path starts with `app://`; game-only actions refuse that prefix.
- **Trade-offs:** one APPS shelf, not one per category; app cases borrow the square disc case; icons are rendered again
  on every return to the front (files are rewritten only when their bytes differ).

## 3. Deep technical

| Area | Document (deep section) | Main code |
|---|---|---|
| Six-button defaults | [controls.md](controls.md), "3.3.1: six-button pads" | `crates/slot-android/src/controls.rs` (`default_bind`, `six`, `builtin_cz`, `ShoulderRole::Triggers`), `Engine::refresh_six`, `Engine::port_mask` |
| Hidden systems | [hide-systems-app-shelf.md](hide-systems-app-shelf.md) | `runtime/shelves.rs`, `settings.rs` (`hidden_systems`) |
| APPS shelf | [hide-systems-app-shelf.md](hide-systems-app-shelf.md) | `apps.rs`, `selection.rs`, `AppShelf.kt`, `AppsActivity.kt`, `MainActivity.kt` |

- **Racks:** `APPS_RACK = FAVORITES_RACK + 1`; no new `Platform` variant; the saved focus uses the sentinel 1000.
- **PlayStation C/Z:** slot's C and Z bits are L3/R3 there, so keys 101 and 98 are turned into R1 and R2 as they
  arrive. R1/R2 remaps move Z/C too, and releasing Z while the real R1 is held releases R1.
- **Version:** `versionName` 3.3.1 in `android/app/build.gradle.kts`; `versionCode` is `3000000 + 1000 x CI run number`.
- **Release:** a push to `build/test-apk-v2.2.2` runs `.github/workflows/test-apk.yml`, which tests, builds, refuses an
  APK holding BIOS, personal or koko files, publishes `v<versionName>` and then the rollback re-stamps.
