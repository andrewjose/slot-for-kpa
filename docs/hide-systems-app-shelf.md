# Hide systems, and the APPS shelf (3.3.1-test2, not released)

Two separate features. Neither deletes a game.

## 1. Plain language

**Hide a system.** If you don't want to see, say, the NES shelf on this handheld, open START → Settings → Interface → Shelves and set NES to Hidden. The shelf is gone, and its games leave Recents and Favorites too. Nothing is deleted: your games, saves, stars and history stay. Set it to Shown and everything is back. The choice is for this device only. If you hide every system, the screen says so and tells you how to get back.

**Apps on the shelf.** Open Apps, select an app and press X. A small mark appears beside its name. Back on the shelf there is an APPS shelf (after Favorites) with each marked app's icon on a square case. A opens it. Press X in Apps again to take it off. An app you uninstall disappears from the shelf; if you install it again, it returns.

## 2. Engineer level

Terms: a **shelf** (rack) is one horizontal carousel; a **cart** is one item on it, drawn as a cartridge or disc case. L1 / R1 move between shelves and skip empty ones.

**Hiding** is a view filter and nothing more. The shelf list has a fixed number of slots, one per system, and saved positions refer to them by number, so a hidden system keeps its slot and is emptied. Its carts are held aside in memory. Recents and Favorites are not stored as lists of carts: they are rebuilt by matching saved file addresses against the system shelves, so hidden games drop out of them without the saved history or stars being edited. The library scan and ROM Sync never learn about the setting.

**Apps** are split across the two halves of the program. Android (Kotlin) owns the list of installed apps, their icons and the launch. The renderer (Rust) owns the shelf. They meet in a small JSON file: Kotlin writes it (atomically: temp file, then rename), sets a flag through JNI (the Java-to-native bridge), and the renderer reloads the shelf between games. Marks are kept in Android preferences, separate from the file, which holds only what can be launched now. To the renderer an app is an ordinary cart whose "file path" starts with `app://`, so drawing and scrolling needed no new code. Every game-only action checks that prefix and refuses.

Trade-offs: one APPS shelf rather than one per category; an app cart borrows the square disc-case shape instead of getting its own art; and a new or removed app shows up the next time slot. comes to the front, not the instant it changes.

## 3. Deep technical

### Racks
- `Platform::ALL` racks, then `RECENTS_RACK`, `FAVORITES_RACK`, `APPS_RACK = FAVORITES_RACK + 1` (19). No new `Platform` variant.
- `cart_render::RACKS` is `ALL.len() + 3`; wallpaper key `Apps` (`Apps.png`); `selection.rs` saves the APPS rack as sentinel 1000, so a later system added to `ALL` does not move it.

### Hidden systems
- Setting: `hidden_systems: Vec<String>` of `Platform::dir_name()` in `slot-konkr-settings.json`, compared without case, omitted while empty; unknown names are preserved. Reset to Fresh Install clears it with the other settings.
- `Engine::hidden_carts[system]` receives the rack's carts at startup and on toggle (`runtime/shelves.rs::set_system_hidden`). Then `rebuild_recents`, `rebuild_favorites`, `leave_empty_shelf`, `persist_settings`. The library version is not bumped.
- Page: `ShelfOverlay::Shelves { row }`, menu text 194, reached from Interface below Recents. It lists systems that have games here or are hidden.
- All hidden: `all_hidden()` draws "ALL SYSTEMS HIDDEN" instead of the first-run hint.
- Cart Studio's library page does not list hidden systems.

### Apps
- `AppShelf.kt`: prefs `slot-app-shelf`, key `components` (flattened `ComponentName`). `refresh` runs on a single worker from `onCreate` and `onResume`: launchable activities (MAIN/LAUNCHER, own package excluded) that are marked, sorted by label; icons drawn 576x576 on an opaque ground into `filesDir/AppIcons/<sha1>.png`; `filesDir/konkr-apps-shelf.json` as `[{"component","label","icon"}]`. Files are rewritten only when their bytes differ, and `nativeAppsChanged()` is called only then.
- `apps.rs`: tolerant loader (bad entry skipped, duplicates dropped, 500 at most). Cart: `rom = app://<component>`, platform `Saturn`, shell `slot_ui::app_shell()` (BoxSq), label = icon path.
- `nativeAppsChanged` sets the atomic `APPS_CHANGED`; the render loop consumes it when no game is loaded or being inserted. A flag rather than an input event, because `nativeResetInput` clears the input queue.
- Launch: A on an app queues the hand-off `APP\n<component>` with no insert animation and no Recents entry. `MainActivity` handles `APP` before the emulator chain, whose last branch opens PPSSPP. A failed launch shows "Couldn't open this app" and refreshes the shelf.
- Guards (`apps::is_app`): X (Cart Studio), Y (star), SELECT (core menu, and so rescrape and delete), warm-up of the selected game, ROM URI. The console slot drawn under an app is the GBA bar, and the "NO GAMES FOUND" status is not shown over an app.
- Startup: with no game library yet, the engine may stand on APPS only because it is the sole non-empty rack; that position is not saved over the last chosen game.

### Known limits
- The case is the Saturn square case; there is no app-specific art.
- With apps marked and no ROM library at all, the first-run hint is not shown.

### Tests
`runtime/shelf_feature_tests.rs`, the test in `apps.rs`, `selection.rs`, and `AppShelfTest.kt` (run by CI).

Recents keeps 10 entries in total: older entries of a hidden system can age out while you play other games. Hiding the shelf you are on moves you to another one, and unhiding does not move you back.
