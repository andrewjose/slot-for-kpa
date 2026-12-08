# Port 1 and the handheld's controller identities (v3.0.10)

## Plain

Many handhelds (AYN Thor and Odin 3, Retroid Pocket Classic, RG Rotate, KONKR) have a controller mode switch, such as the Thor's "Controller style" tile in Quick Settings. Switching it makes Android show the handheld's own buttons as a different controller, for example an "Xbox controller". Older slot. versions then thought a second controller had appeared. Port 1 could get stuck on an "Xbox controller (off)" with "Turn on the controller first.", the confirm button could flip, and slot. asked to set up a "New controller" that was really the same buttons.

Now slot. knows that all of these are the handheld's own controls:

- It recognises the pad across a mode switch and remembers each mode it has seen, also after a restart.
- Each mode keeps its own button set-up. Set Face Buttons once in a mode and slot. uses it whenever that mode is back.
- The handheld's own buttons are never asked about. The button Android calls A confirms, which is what the mode switch says.
- A real Bluetooth controller is still a separate controller. If you choose it for Port 1, it keeps Port 1 while it is off or reconnecting.
- If slot. ever takes the handheld for a separate controller (a mode it has never seen, started cold), open that controller's port page in Settings > Controls and set **Handheld's Own** to Yes. Setting it to No on the built-in controls undoes it for the mode in use.

Your saved controls move over by themselves the first time each mode shows up.

Missing BIOS: if a Disk System or Neo Geo game won't start because the BIOS file is missing and your APK is the public one (no bundled BIOS), the error now says to install the personal APK.

## Engineer

**Identity vs. variant.** slot. keys controllers by a fingerprint (`fp`): the string `"builtin"` for the handheld, otherwise Android's `InputDevice.descriptor`. A descriptor is a stable hash Android derives from vendor/product/name/location. A vendor controller mode re-describes the same input device in place, which means a new descriptor, a new name and new key codes. The device *id* does not change (seen in the device log: id 10 throughout). So there are now two keys:

- **fp**: who the controller is. All handheld identities share `"builtin"`. Ports, Port 1 reclaiming, "is it connected" and the disconnect pause all use it, so a mode switch never changes who is on Port 1.
- **variant**: which mode the handheld is in (its current descriptor). Keys and face layout live in `pads["builtin#<variant>"]`. This is like per-keyboard-layout settings: the same physical keyboard, but a different code for each key in each layout, so settings are never copied between layouts.

**Who decides "builtin".** MainActivity (Kotlin) classifies each device at every controller push. A device counts as builtin if any of these holds:

1. the old rules match (not `isExternal`, 045e:028e, or a Retroid/AYANEO/AYN/Odin/Thor name);
2. its id was builtin before in this process (id continuity);
3. its descriptor was learned before (a persisted `SharedPreferences` set).

When an id that is builtin shows up with a new descriptor, Kotlin learns that descriptor. It also learns the descriptor the id had before. The Rust side repeats the same id-continuity check on its own list and keeps its own learned set (`Controls.own`, saved in the controls JSON). Either side alone is enough. There is no vendor-wide rule: a Bluetooth Xbox pad has its own id and was never builtin, so nothing ever learns it.

**Manual override.** The Handheld's Own row writes `Controls.own` / `Controls.not_own`. Rust reclassifies its current list immediately. Kotlin reads both lists back through `nativeOwnControllers()` at the start of every push and persists them, so its own classification agrees from then on. `not_own` beats every rule, including id continuity.

**Migration** (pure, idempotent, saved once):

- A port holding a learned descriptor holds `"builtin"`.
- `pads[descriptor]` is renamed to `pads["builtin#descriptor"]`.
- The old `pads["builtin"]` goes to the connected variant(s) that have no entry yet.

**Fresh install.** No face-button prompt for the handheld. The uncalibrated layout already "trusts Android": 96 (`KEYCODE_BUTTON_A`) confirms, so the system-wide mode switch defines A. A per-model default would be wrong in at least one mode. External pads are still prompted once each, because Nintendo-labelled positional pads need it.

**Trade-offs and what was dropped.**

- The branch's first attempt parked Port 1 on the built-in controls whenever its pad was not listed. That broke real Bluetooth pads: they reconnect seconds after the first controller push, and they lost Port 1 on every cold start. Parking now happens only inside the Controller row's swap (`cycle`).
- The first ever cold start in a mode no rule knows, before anything is learned, still shows that mode as a separate controller. The existing "first pad pressed takes Port 1" path covers play, the next mode switch teaches slot. the descriptor, and Handheld's Own fixes it by hand.

**Missing BIOS.** MainActivity calls `nativeSetBundledBios(BiosLibrary.hasBundled())` after seeding the bundled BIOS. When the APK has none, the Disk System and Neo Geo "needs … in the BIOS folder" launch errors get "; this build has no bundled BIOS, install the personal APK" appended. When the flag is not known yet, the text is unchanged.

## Deep

- **JSON from Kotlin** (`nativeControllers`): `[{"id","name","fp","sticks","variant"?,"own"?}]`. `variant` is the device's descriptor, and `own` is every learned descriptor. Both are sent on builtin devices only. Rust `Device` has `#[serde(default)] variant: String, own: Vec<String>`, so an older or absent field is empty.
- **Kotlin** (`MainActivity.pushControllers`):
  - `ownIds: HashSet<Int>` lives for the process.
  - `lastDescriptor: HashMap<Int,String>` holds each id's descriptor at the last push.
  - `ownDescriptors` / `notOwnDescriptors` are persisted in prefs `slot_konkr_library` under keys `own_controller_descriptors` / `not_own_controller_descriptors`.
  - `builtIn = descriptor !in notOwn && (isBuiltIn(device) || id in ownIds || descriptor in ownDescriptors)`.
  - The log line `Controller id= name= vendor= product= isExternal= descriptor= builtIn= rule=` is written at info level.
- **Rust `controls.rs`:**
  - `Device::pad_key()` gives `builtin#<variant>` when fp is builtin and the variant is known, else fp. `variant_key()` builds the key.
  - `Controls::adopt_devices(previous, devices) -> (devices, changed)`:
    1. learns from builtin devices' variant and `own`;
    2. applies id continuity in both directions against `previous`;
    3. `classify()`: a device whose fp is in `own` becomes builtin with variant = fp, and a builtin device whose variant is in `not_own` becomes fp = variant;
    4. `migrate_own()`.
  - `Controls::set_own(fp, yes, devices)` is the Handheld's Own row. When set to No it moves `builtin#fp` back to `fp`, and the controller takes Port 1 if the built-in controls held it and no other builtin device is listed.
  - New saved fields are `own` and `not_own` (`serde(default)`, so older files load).
  - `park_port1` is now called from `cycle()` only.
  - `PortRow::Own` has been added, so a port page has 21 rows.
- **Rust `runtime/controls_ui.rs`:**
  - `controllers_changed` runs `adopt_devices` before anything else and saves when it changed something. The `park_port1` hunk is reverted.
  - `device_key(id)` is used for `slot_code`, `menu_code`, Map / Face / Console / Hotkey listening and the hotkey release.
  - `port_key(fp)` is used by the Port page. For builtin it gives the variant of the builtin device pressed last (`Engine.builtin_pressed`), else the first listed builtin device with a variant.
  - `menu_key` (Android UI thread) stores `(id, pad_key)`.
  - The auto face prompt is skipped when `fp == "builtin"`.
  - `OWN_CONTROLLERS` is published with the menu keys, and the JNI export `nativeOwnControllers` reads it.
- **`game.rs`:** `BUNDLED_BIOS` (0 unknown, 1 none, 2 yes) is set by `set_bundled_bios()` through the JNI export `nativeSetBundledBios`. `missing_bios_hint()` is applied to the `neogeo_system` and `check_fds_bios` errors at launch. The texts of `check_fds_bios` and `neogeo_system` are unchanged, and the hint keeps them within the 140-character inline error.
- **Tests** (`controls::tests`):
  - `face_layout_is_kept_per_controller_style_and_never_copied`
  - `a_style_switch_keeps_the_same_device_on_port_one`, which covers the sticky `builtin_seen` / two-player hole
  - `saved_controls_move_to_the_handhelds_styles`, which covers migration, idempotence and a learned descriptor that is off
  - `old_files_and_old_builds_still_load`
  - `a_real_bluetooth_pad_is_never_taken_for_the_handheld`
  - `a_real_pad_that_is_off_keeps_port_one_across_a_push`
  - `handhelds_own_can_be_set_by_hand_and_undone`
  - In `game.rs`, the FDS BIOS test covers the hint.
- **Known gaps:**
  - The Kotlin side is not compiled or run here; CI builds it.
  - The behaviour on real hardware across a style switch is unverified until a device log shows `builtIn=true rule=false` for the second style.
  - On a handheld that lists several built-in input devices with different descriptors, each device keeps its own variant entry. The old `builtin` entry is copied to every one of them that is connected at migration.
  - Handheld's Own: No on a pad the rules call built-in (e.g. the KONKR's) makes it a separate controller until set back on its page.
