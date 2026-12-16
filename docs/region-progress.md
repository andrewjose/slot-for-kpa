# Region from header: progress

Branch `region-hdr` (base f17d96b). Not pushed.

- [x] 1. Rust `disc_serial::region` + JNI `regionFromFd` (tests: `RUSTFLAGS="-L /tmp/egllib" CARGO_TARGET_DIR=/tmp/reghdr-target cargo +stable test -p slot-android --offline --lib disc_serial`)
- [x] 2. Kotlin DiscId.region
- [x] 3. Kotlin N64 header
- [x] 4. Kotlin scan + migration marker
- [x] 5. home_pick precedence + tests
- [x] 6. CHANGELOG + docs/region-from-header.md

Next: nothing; merge. Test commands:
- `CARGO_TARGET_DIR=/tmp/reghdr-target cargo +stable test -p slot-ui --offline` (pre-existing failure: toast::every_toast_is_set_at_full_size)
- `RUSTFLAGS="-L /tmp/egllib" CARGO_TARGET_DIR=/tmp/reghdr-target cargo +stable test -p slot-android --offline --lib`
- Kotlin (CI only): N64HeaderTest, HeaderRegionScanTest.

## Review fixes (on shader-koko, after b048a63)
- [x] 1. Marker persisted: IndexEntry/indexEntries include rom_ext, home_region_v (and home_region was already there); needsHeaderRegion limited to chd/iso/bin/cue/pbp; HeaderRegionScanTest extended
- [x] 2. home_pick precedence reverted (name tag, translation => J, header); 3 assertions and test name restored; docs/CHANGELOG fixed
- [x] 3. Cooked Mode 1 CD frames (no sync => data at 0), CHD and raw .bin; test added
- [x] 4. rom_ext written for n64 entries
- [x] 5. Interrupted read does not write home_region_v
- [x] 6. DREAMCAST_GROW uses 308
- [x] 7. PBPX, PCPX => J
Tests: slot-android lib 471 passed 0 failed; slot-ui failures are only the known pre-existing ones. Kotlin not compiled locally (CI).
