# slot AJ next round: review and implementation spec

Written 2026-12-21 on `spec/next-round` (base f71412b4: 3.1.0 + pocket title match + controller fix). No code is changed by this document. Scope is the ten items the owner named; nothing else.

Conventions
- `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `KT/` = `android/app/src/test/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`.
- "Verified" = read in the code at this commit. "Hypothesis" = consistent with the code but not observed.
- Tests without a device: Rust `cargo +stable test -p slot-android --lib --offline`; Python `python3 -m unittest` in `tools/save-server`; Kotlin pure-JVM tests only (compiled and run by the CI Checks workflow, never locally).
- Model: haiku = mechanical, sonnet = normal, opus = hard or high-risk. Every package gets a separate Opus review before it is reported done (subagent standard).

---

## 1. NGP/NGPC carts can still show old box art

### Current behaviour (3.1.0 + title match)
- A pocket cart (WS/NGP) is looked at once per label bundle: `pocketQueue` clears its `real`/`state` entries and sets one flag (`K/HomeCartLabels.kt:379-393`). The pass then either replaces the old automatic label with a bundled scan (`:928-934`) or, on NOT_FOUND, deletes it (`:959-972`). Both only act when the label's bytes equal `home-real-labels/<crc>.png` (`K/PersonalLabels.kt:91-99`).
- The shelf reads `Labels/<fnv(uri)>.png` (`R/runtime.rs:1980-1983`) and caches the drawn face on disk under a key that hashes the cart plus the label file's size and mtime (`R/cart_disk_cache.rs:34-67`).

### Root cause
The exact path on the owner's device is **not proven** (no log of the NGP carts' outcomes exists). The code has five defects that each leave the old box art on screen; all are verified by reading, which one fired is a hypothesis. NGP and WS share every line of this code, so the NGP-only sighting is most likely chance (8 NGP carts, few or none with a bundled scan, so all took the delete path; WS carts with a scan took the replace path, which does notify the shelf).

| # | Defect | Evidence | Lasts |
|---|---|---|---|
| A | The delete path never tells the shelf. `onSaved(uri)` is called only after a write (`K/HomeCartLabels.kt:952`), not after `label.delete()` (`:968`). A face already drawn keeps the box art. | verified | until the app restarts |
| B | The face disk cache computes its key **before** it draws (`R/cart_render.rs:107` key, `:113` draw reads the label). If a label lands between the two, a box-art face is stored under the "no label" key. After the label is deleted the cart has exactly that key again, and the box-art face comes back from disk at every start. | verified ordering; that it happened is a hypothesis | forever (until the cache revision changes or a label is picked, which matches "a Cart Studio pick replaces it") |
| C | Per-game rescrape (R1) puts the old label back: `stash` moves it aside (`K/LabelRescrape.kt:63`), the pocket pass finds nothing, `settle`/`restore` renames it back (`:80-89`, `:118`; `K/AutoCartLabels.kt:492-505`). | verified | forever |
| D | `pocketQueue` is one-shot and trusts `games()`. If the library cache is missing, unreadable or does not yet list a cart at that moment (`K/HomeCartLabels.kt:286-289` returns an empty list), the flag is still set (`:391`) and that cart is never looked at again. | verified | forever |
| E | Two carts with the same dump: the first replacement overwrites `home-real-labels/<crc>.png` with the scan (`:933`), so the second cart's old label no longer equals the copy and is kept as "EXISTS" (`:935`). Same when a ROM read fails four times (outcome NETWORK_ERROR, label untouched). | verified | forever |

### Design
1. **Notify on delete (A).** In the NOT_FOUND branch, after a successful `label.delete()`, call `onSaved(rom.uri)` (rename the parameter to `onChanged` in `fill` only if it stays source-compatible with the two other passes; otherwise leave the name). `nativeLabelChanged` already handles "label gone" (`R/runtime.rs:5222-5245` marks the face stale; the redraw finds no file).
2. **Face cache key check (B).** In the render worker compute the key, draw, compute the key again; store the face on disk only when both keys are equal (the face is still sent to the GL thread either way; the pending `nativeLabelChanged` redraw corrects it). Bump the pocket tag in `DiskCache::key` from `:pocket-label-v1` to `:pocket-label-v2` so any poisoned WS/NGP face is dropped (other systems keep their faces).
3. **Rescrape (C).** In `AutoCartLabels.runRescrapes`, for a platform with `PersonalLabels.folder(platform) != null`: after the pass, when nothing new was saved and the stashed label is not picked and `isUnchangedAuto`, drop the stash instead of restoring it. Put the rule in `LabelRescrape.settle(filesDir, uri, dropOld: Boolean)` so it is JVM-testable.
4. **Per-cart reset instead of one flag (D).** Keep `_pocket_labels_<version>_<LOGIC>` as it is for carts listed now, and add: `known(state, rom)` returns false for a pocket cart whose state entry lacks `"pocket": <resetKey>`; the NOT_FOUND branch writes that field. A pocket cart that already has a label and `real` entry but no `"pocket"` field in `home-real-labels/done.json` (value `true` today; store the reset key string instead) is treated as missing once. Net effect: every pocket cart is looked at once per bundle version whenever it first appears.
5. **Shared dump (E).** Before `:933` overwrites an existing, different `<crc>.png`, keep the old bytes as `<crc>.auto0.png` (one generation). `isUnchangedAuto` accepts either file. `CartLabelReset` already deletes the whole folder.
6. **One log line** per pocket cart that keeps a label: `POCKET_LABEL kept reason=picked|differs|no-real-copy|unreadable [platform] title` (Debug Log), so the next sighting names its cause.

### Files
`K/HomeCartLabels.kt`, `K/PersonalLabels.kt`, `K/LabelRescrape.kt`, `K/AutoCartLabels.kt` (runRescrapes only), `R/cart_render.rs`, `R/cart_disk_cache.rs`, `docs/ws-ngp.md`, `CHANGELOG.md`.

### Tests (no device)
- JVM `PersonalLabelsTest`: `isUnchangedAuto` with `.auto0.png`; per-cart reset decision as a pure function (`needsPocketLook(entry, key)`).
- JVM `LabelRescrapeTest`: settle with `dropOld` drops an unchanged auto label, keeps a picked one, keeps one that differs.
- Rust `cart_disk_cache`: key changes when the label file disappears; new test in `cart_render`: a label written between key and draw is not persisted (inject the draw through the existing test seam or split `render_one(cache, cart, draw: impl Fn)`), and `pocket_faces_cached_before...` updated for `v2`.

### On-device checks
Personal build over 3.1.0 with NGP carts that show box art: after one launch plus one restart they show a scan or text; R1 on a text cart stays text; Debug Log has no `POCKET_LABEL kept reason=differs` for carts the owner never picked. A picked label stays.

### Risk and migration
Low. Bumping the pocket tag redraws WS/NGP faces once (about 60 carts). The `"pocket"` field causes one more look at each pocket cart (no network in the public build: `guessBundled` returns null without a bundle). No file is deleted that the 3.1.0 rule would not already delete.

### Model
sonnet (Kotlin + small Rust), Opus review. Size: small (about 150 lines + tests).
