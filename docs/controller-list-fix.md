# Controller list kept across a library rescan (3.1.1)

Commit `f71412b4`, with the logging added in `609bd42f`.

## 1. Plain language

You are playing with a controller and it suddenly stops being Player 1, sometimes in the middle of a game. This happened after slot.
had re-read your game library in the background: it forgot which controllers were connected, took your pad's next button press for the
handheld's own buttons, and (with **Follow Menu Pad** on) handed Player 1 to the built-in controls.

slot. now remembers the controllers across a rescan. If your ports were already swapped this way, they are reset once after the
update: Player 1 goes back to the built-in controls, and the first menu button you press on your pad takes Player 1 again. Your button
mappings, hotkeys and known controllers are not touched. With Follow Menu Pad off, nothing is reset.

## 2. Engineer level

**Where the state lives.** The native "engine" object holds everything about the running screen, including the list of connected
controllers. Android sends that list only when it changes (a pad is plugged in or removed), like a subscription that emits on change
and has no "give me the current value" call at this layer.

**The bug.** A library rescan that changes the library throws the engine away and builds a new one. The new engine started with an
empty controller list and nothing refilled it, because nothing had changed on Android's side. A key from a device the engine does not
know is treated as coming from the built-in controls (correct for a handheld whose own buttons Android does not list, wrong here).
**Follow Menu Pad** gives Player 1 to whichever controller last pressed a menu button, so it moved Player 1 to "built-in", and the
save persisted that choice.

**The fix.** Copy the controller list from the old engine to the new one (the same hand-over already done for the window size and the
shelf position). Because the wrong assignment was saved to disk, a one-time migration repairs it: a version number in the saved
controls file says whether the repair has run, like a schema version.

**Trade-off.** The migration cannot tell a swapped port from a deliberate one, so with Follow Menu Pad on it resets both ports once.
That costs one button press. With Follow Menu Pad off the ports could not have moved, so they are left alone.

## 3. Deep technical

- `runtime/jni_exports.rs`, `draw_frame` (inside `nativeDrawFrame`): on a `LIBRARY.version` change with no game loaded, inserting or
  awaited (`may_apply_library_update`), `(pad_devices.clone(), builtin_seen)` is taken from the old `Engine` before it is dropped,
  restored after `Engine::new`, and `refresh_sticks()` re-derives `hotkeys.sticks` (L3 / R3 presence) from it. Logs
  `keys: library rebuild: keeping N controller(s)`.
- `controls.rs`: `Controls.ports_repaired: u8`, `#[serde(default = "never_repaired")]` (0 for files written before), current
  `PORTS_REPAIR_VERSION = 1`; `Default` starts at the current version so a fresh install is never "repaired". `sanitized()` sets the
  version and, when `follow_menu_pad`, sets `ports = [BUILTIN, ""]`. `pads`, `systems`, `games` and `hotkeys` are untouched.
- `runtime/controls_ui.rs`, `pad_key`: each time Follow Menu Pad moves Port 1 it logs
  `keys: Follow Menu Pad: device <id> (<fingerprint>) took Port 1; ports now [..]`.
- Unchanged: the unknown-device-is-built-in rule, `FOLLOW_COOLDOWN_MS` (3 s), MODE never following, no following while a game is
  loaded.
- Downgrade: an older build ignores `ports_repaired` and drops it when it next saves, so upgrading again repairs the ports once more.
- Test: `controls::tests::old_files_get_their_ports_repaired_once`. The engine rebuild hand-over has no host test.
- Not verified: the fix on a device (needs a pad connected while the library changes, with Follow Menu Pad on).
