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
