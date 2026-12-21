# Work package L (round A): labels

## Changelog lines
- Neo Geo Pocket / WonderSwan: old box art no longer lingers on a cart. It is cleared from the shelf at once, stays cleared after a restart, and R1 (Rescrape label) no longer puts it back.

- A ROM that is moved, or whose folder is removed and added again, keeps its label (your own picks included) without downloading it again.

## 1. NGP/NGPC (and WS) carts could still show old box art

### Plain
Pocket carts with no label scan are meant to show a text label. Some kept the old box picture. Five separate paths could leave it there; all five are closed. A label you picked yourself is never removed or replaced.

### Engineer
The automatic label is a PNG per cart. The pass also keeps a copy per ROM checksum, and "the label equals that copy and has no `.picked` marker" is how it knows a label is its own and may go.

| Cause | Fix |
|---|---|
| A. Deleting a label did not tell the shelf | The delete now publishes the cart like a save does |
| B. The drawn-face disk cache could store a box-art face under the "no label" key if the file changed mid-draw | The key is taken before and after the draw; a face is stored only when both match. Pocket faces are redrawn once |
| C. Rescrape set the label aside, found nothing, put it back | For a pocket cart with a definite "nothing found", an automatic label is dropped instead. Toast: "No label found; the old box art was removed." |
| D. One flag per label bundle: a cart not listed at that moment was never looked at | Each cart's records carry the bundle key, so every pocket cart is looked at once whenever it first appears |
| E. Two carts of one dump: the first replacement overwrote the shared copy, so the second looked "picked" | The previous copy is kept as `<crc>.auto0.png` and counts too |

A pocket cart that keeps a label writes `POCKET_LABEL kept reason=picked|differs|no-real-copy|unreadable [platform] title` to the Debug Log.

Which cause the owner's carts hit is not known (no log of them exists).

### Deep
- `home-real-labels/done.json`: the value for a pocket cart is now `PersonalLabels.resetKey(version)` (was `true`). `home-labels-v1.json` miss records of pocket carts gain `"pocket": <resetKey>`. `PersonalLabels.needsPocketLook(hasLabel, done, miss, key)` is the whole rule. `pocketQueue` and its flag are unchanged.
- One extra look per pocket cart after the update (and per new bundle). Keyed builds ask ScreenScraper again for those without a bundled scan.
- `PersonalLabels.keepReason` is the single "may this label go" test; `isUnchangedAuto` is `keepReason == null` for an existing file.
- `cart_render::cached_or_drawn` returns the store key; `DiskCache` pocket tag `:pocket-label-v2`.
- `LabelRescrape.settle(filesDir, uri, dropOld)` never drops a stash holding `.picked`. `dropOld` needs `HomeCartLabels.takePocketMiss(uri)` (the pass ended NOT_FOUND) and an unchanged automatic label, so an interrupted or failed pass still restores.
- Known limit, unchanged since 3.1.0: a Cart Studio pick made before the `.picked` marker existed (fork.36) and equal to the automatic copy cannot be told from an automatic label.

### On the device
NGP carts with box art, after one launch and one restart: scan or text. R1 on a text cart stays text. No `reason=differs` for carts never picked. A picked label stays.

## 4. Path-independent label cache (D5: exact identity)

### Plain
Move a game, or remove its folder and add it again, and its label comes along at once, offline. A renamed file counts as a different game. A label you removed stays removed, and a cart that already has a label is never written over.

### Engineer
The shelf still reads only `Labels/<hash of the ROM's URI>.png`. A small index, `Labels/index-v1.tsv` (`identity, key, uri`), remembers which game each label is; identity is platform + file name (case-folded) + size. On the label worker, before the passes (and again after them, to record new labels):

- a cart with no label that the index has never seen takes the label of the same identity: renamed if no listed cart wears it, else copied. Of several, a picked one wins, then the newest.
- the passes' "already looked up" records move with it, so nothing is fetched again.
- on the very first run, labels orphaned earlier are matched by file name, only when exactly one cart without a label has it (and the size matches, where recorded).

Trade-off: two different files with the same platform, name and size would share a label. No Rust change for this item.

### Deep
- `LabelAdopt` (pure Kotlin): `salvage`, `plan`, `record`, `run`. Sidecars `.title .kind .picked` and `disc-covers/<key>.png` travel with the png; sidecars are copied first and the source is removed last, so a cut-off run repeats cleanly.
- "Removed stays removed": `record` keeps the line of a listed cart whose label file is gone, and `plan` skips every key the index already holds. This also stops a twin copying back box art that item 1 just dropped.
- A torn line is rejected because the key must equal `FNV-1a(uri)`.
- `HomeCartLabels.adopt` carries `home-labels-v1.json` and `done.json`; `DiscLabels.adopt` carries `disc-labels-v3.json`. The GB/GBA pass keeps no per-URI state on disk.
- Salvage sources: `home-real-labels/done.json` and `cart-studio-crc-cache-v1.json` (miss records have no label to salvage).
- Redo All Labels clears the index, except lines of kept picks (slight extension of the spec, so kept picks still follow their game).
- Differences from the spec text: a picked label outranks a newer automatic one; the index is written with tmp + rename in `LabelAdopt` (not `AtomicFile`, to keep it JVM-testable).
- Not carried (as before): per-game core and emulation settings, Cart Studio shells, favourites, recents.

### On the device
Label a PS1 disc and pick a Cart Studio label for an N64 game, move both (and separately remove and re-add the ROM folder), Refresh Library: both labels are there with no art fetch lines in the Debug Log; `LABEL_ADOPTED count=N` appears.
