# Region from header: progress

Branch `region-hdr` (base f17d96b). Not pushed.

- [x] 1. Rust `disc_serial::region` + JNI `regionFromFd` (tests: `RUSTFLAGS="-L /tmp/egllib" CARGO_TARGET_DIR=/tmp/reghdr-target cargo +stable test -p slot-android --offline --lib disc_serial`)
- [ ] 2. Kotlin DiscId.region
- [ ] 3. Kotlin N64 header
- [ ] 4. Kotlin scan + migration marker
- [ ] 5. home_pick precedence + tests
- [ ] 6. CHANGELOG + docs/region-from-header.md
