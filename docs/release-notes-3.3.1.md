slot AJ 3.3.1: andrewjose's fork of slot. 2.2.2.

`slot-aj-3.3.1-arm64.apk` and `slot-for-android-3.3.1-arm64.apk` are the same file. Install it over 3.3.0: games, saves and settings are kept. Checksums are in `SHA256SUMS.txt`.

The owner approved this release. Six-button pads passed the owner's check on a Retroid Pocket Classic; hiding systems and the APPS shelf were not checked separately on a device.

## Changed since 3.3.0
**Six-button pads (C and Z)**
- Mega Drive games use the pad's own A, B, C, X, Y and Z. On the handheld's own controls this starts once C or Z has been pressed one time.
- SNES, GBA and PlayStation: Z is the heavy punch shoulder (L, L, R1), C the heavy kick shoulder (R, R, R2). Change or turn off in the C / Z row in Controls.
- Choices you already made in Controls are kept.

**Shelf**
- Hide a system's shelf: Settings > Interface > Shelves. Its games also leave Recents and Favorites on this device. No file is touched.
- APPS shelf: press X on an app in Apps. Marked apps sit on one shelf after Favorites; A opens one.

## Known issues
- APPS shelf icons are drawn again each time slot. comes back to the front.
- With every system hidden, Cart Studio says "No games yet".
- The "access expired" folder message may overlap an app case.
- PlayStation L3 and R3 are dropped by the Controls layouts (older than this version).
- PlayStation: releasing Z while the real R1 is held also releases R1.
- Archived games are read from .zip only; .7z is not read.

Full list: [CHANGELOG](https://github.com/andrewjose/slot-for-kpa/blob/v3.3.1/CHANGELOG.md). Overview: [docs/release-3.3.1.md](https://github.com/andrewjose/slot-for-kpa/blob/v3.3.1/docs/release-3.3.1.md).
