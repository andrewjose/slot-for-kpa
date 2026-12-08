# Disc serial lookup (PlayStation and PlayStation 2 covers)

Status: implemented on branch `feature/neogeo-geolith`; Kotlin side not compiled in the cloud workspace and nothing verified on a device yet.

## 1. Plain language

Every PlayStation and PS2 disc carries its game's product code (like SLUS-00594). The shelf now reads that code from the disc file and uses it to find the game's real cover. So a game you renamed, a fan translation or a hack still gets the cover of the game it was made from, instead of a guess from its file name. It only works for discs that have a code; others fall back to the file-name guess as before. Covers are fetched online; the list of known games is refreshed at most once a week and the last copy is used offline.

## 2. Engineer level

- A disc image is a filesystem (ISO 9660) inside a container (.iso is the bare sectors; .bin is raw 2352-byte CD frames; CHD is a compressed container made of fixed-size "hunks").
- `crates/slot-android/src/disc_serial.rs` reads the PVD (sector 16), walks the root directory, reads `SYSTEM.CNF` and takes the `BOOT` (PS1) or `BOOT2` (PS2) line, e.g. `BOOT2 = cdrom0:\SLUS_200.01;1` -> `SLUS-20001`. Only a few sectors are read.
- A CHD stores either CD frames (2448 bytes: sector plus subcode; Mode 2 data starts at byte 24) or, for DVDs made with `chdman createdvd`, plain 2048-byte units. The header's unit size says which (`Layout::from_header`); sector arithmetic is in `Layout::locate` / `user_data`, which are pure functions with unit tests.
- Kotlin: `DiscId.serial` hands the file descriptor and extension to JNI. `DiscLabels.choose` looks the serial up in the Redump DAT (`ArtCatalogs.discNames`, matching any of the entry's serials ignoring punctuation), converts the official name to libretro-thumbnails' file naming, and picks the one the box art repo really has. Multi-disc sets pick the disc number in the file name. No match falls through to the old name guess, then LaunchBox.
- Trade-off: serial lookup trusts the disc's own code, so a hack that changes the code is not matched by it.

## 3. Deep technical

- BOOT matching: the first line whose trimmed, upper-cased text starts with `BOOT` (covers `BOOT`, `BOOT2`); value after `=`, last path component after `\`, `/` or `:`, text before `;`; non-alphanumerics dropped; needs 4 letters + 5 digits (`SLUS_200.01` -> `SLUS-20001`). `PSX.EXE` boots and cnf-less discs give None. Tests: `boot_lines`, `ps2_boot2_lines` (SLUS_200.01, SLES_523.37, SLPM_657.38, SCPS_150.12, `cdrom0:` and `cdrom:`, VER/VMODE lines, with and without CRLF).
- `Layout::from_header(unit_bytes, hunk_bytes)`: unit 2048 and hunk a multiple of 2048 -> Dvd (hunk/2048 sectors per hunk), including hunks that are also multiples of 2448; otherwise hunk multiple of 2448 -> Cd (unchanged from before); else the CHD is rejected. Sector `lba` is in hunk `lba / per_hunk` at byte `(lba % per_hunk) * unit`. Dvd user data is the 2048 bytes as stored; Cd data is at 16 for Mode 1 (byte 15 == 1) else 24. The `chd` crate (0.4, `std` feature only) cannot write images here, so no synthetic CHD test exists; the ignored `a_real_chd` test (`SLOT_TEST_CHD=a.chd|b.chd cargo test -p slot-android disc_serial -- --ignored`) is the way to try a real DVD CHD.
- Plain .iso of a PS2 DVD is 2048-byte sectors from LBA 0, PVD at 16, read through `Plain` (64-bit seek, so >4 GB is fine). CD-based PS2 games (raw .bin, CD CHD) use the CD paths.
- DAT: `ArtCatalogs.dats[Systems.PS2] = "redump/Sony - PlayStation 2.dat"` under libretro-database `metadat/` (checked 2026-12-08: HTTP 200, 4.2 MB, ~13.7k entries, version 2026.11.14; `MAX_BYTES` is 6 MB). Entries carry one `serial` each, and some serials have suffixes (`SLES-52046/P/GER`, `SLPM-65002-0`); `discNames` splits on `,`, space and `/` and compares alphanumerics only, so the suffix variants and the plain code both match.
- Cache: DAT in `cacheDir/slot-art-catalogs/PS2.dat`, fresh for 7 days, stale copy used offline. The miss list is `disc-labels-v3.json` (bumped from v2 so PS2 discs that missed before are tried again).
- Limits: discs without a SYSTEM.CNF serial (some homebrew, demos, TG-CD), serials missing from Redump, compressed formats other than CHD (cso, zso, gz) are not read, a multi-disc game whose later discs share a title relies on each disc's own serial, and nothing here has run on a device yet.
