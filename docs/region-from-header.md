# Region from the disc or cart header

## 1. Plain language

The home shelf draws each game in the case or cartridge it came in: a Japanese Saturn game in the square jewel case, a US one in the tall case; a Japanese N64 game in the portrait box, and so on. Until now slot. only knew a game's region from its file name, like "(Japan)". A Japanese Saturn disc called `RSG_EX_SAT.chd` has no tag, so it got the US case.

Now, when the name says nothing, slot. looks inside the disc or cartridge file, which records where it was made for, and picks the right case. If the name does say a region, the name still wins. Games are checked once, the first scan after updating; the answer is remembered.

## 2. Engineer level

Each shelf entry has a `home_region` ("J", "U", "E" or empty) in the library index. The Rust UI picks the mould from it (`home_pick`). Before, the scanner filled it from the file name, and for NES/SNES/Mega Drive from the ROM header; discs and N64 only from the name.

Discs are CD images in a container (CHD is a compressed disc image, like a zip of sectors). Sector 0 of a Saturn disc starts with a fixed text signature followed by a field of letters for the areas it may run in. PlayStation and PSP discs instead carry a product code ("SLUS-00594") whose first letters encode the region; slot. already reads that code (`disc_serial.rs`) to find cover art, so the region is a lookup on the same value. N64 carts have a fixed-layout header with a country byte, but dumps come in three byte orders, so the byte order is detected from the magic number first.

Precedence (in `home_pick`): file-name tag, then "fan translation means Japan", then the header region, then unknown. This is unchanged from before the header read and matches Kotlin's `HomeCartLabels.preferredRegion`, `CartGuess`, `LaunchBoxArt` and `NeoGeoArt` ("one region rule"). A header-first order was tried and reverted: Japanese Mega Drive carts often carry JU/JUE codes, so the header reads "U" and would undo a translation's Japan.

Migration: indexes written by older versions have empty regions that look the same as "read, none found". A new `home_region_v: 2` field marks entries read by this version; an unmarked entry with an empty region is read once on the next scan even when the rest of the entry is reused. Only games whose name has no region are opened; the scan stays fast otherwise. Dreamcast and TurboGrafx-CD have no regional mould and are not read.

## 3. Deep technical

Files: `crates/slot-android/src/disc_serial.rs` (`region`, JNI `Java_fyi_slot_konkr_DiscId_regionFromFd`), `android/.../DiscId.kt` (`region`, cue to first bin), `Systems.kt` (`n64Normalized`, `n64Region`, `n64Header`, `needsHeaderRegion`, `HOME_REGION_VERSION`), `RomLibrary.kt` (scan), `crates/slot-ui/src/home_art.rs` (`home_pick`).

**Sector user data.** Raw CD frame = 12 sync, 4 header (byte 15 = mode), then user data: Mode 1 at 16 (Saturn, 2048 bytes + EDC/ECC), Mode 2 Form 1 at 24 (PlayStation, 8-byte subheader). `Plain::sector` and `Layout::Cd::user_data` already chose by `frame[15] == 1`, so Mode 1 needed no change; PS1/PS2 tests still pass. A 2048-byte `.iso` is used as is; raw vs cooked is told by the sync pattern or `len % 2352 == 0 && len % 2048 != 0`. `pbp_serial` now seeks to 0 first (the fd is a dup and shares the offset).

**Saturn.** User data of LBA 0: `"SEGA SEGASATURN "` at 0, area codes at 0x40..0x50 (letters J, T, U, B, K, A, E, L; space padded). Rule: any U gives "U"; else any E gives "E"; else J or T gives "J"; else none (B, K, A, L only). So "JT" is J, "JTUBKAEL" is U, "JE" is E. Formats: chd (CD frames), cue (first bin), bin, iso.

**PS1/PS2** (via `serial()`): J: SLPS SLPM SCPS SCPM SIPS SLPN PAPX SCAJ; U: SLUS SCUS; E: SLES SCES SCED; others (SLKA, SCKA ...) none.

**PSP**: pbp: PARAM.SFO DISC_ID; iso/chd: root file `UMD_DATA.BIN` ("ULJM-05238|0000|..."). J: ULJM ULJS UCJS NPJH NPJG; U: ULUS UCUS NPUH NPUG; E: ULES UCES NPEH NPEG. CSO is not read.

**N64** (`Systems.n64Normalized`): magic by the first 4 bytes: `80 37 12 40` big-endian (.z64); `37 80 40 12` byte-swapped in pairs (.v64, index xor 1); `40 12 37 80` word-swapped (.n64, index reversed within each 4). Normalised to z64 order: title 20 bytes at 0x20, country at 0x3E (raw 0x3F in .v64, 0x3D in .n64). J: 'J'; U: 'E', 'N'; E: P D F I S U W X Y H; anything else (A, 7 ...) none.

**Scan.** `needsHeaderRegion(platform, ext, region, marked, zipped)`: true for PSX/PS2/PSP/SATURN discs (chd, iso, bin, cue, pbp only: the formats `disc_serial.rs` reads) and N64 carts when region is empty and the entry is unmarked. The block runs after the reuse/fresh branches and before `shelve`, skips the read when the thread is interrupted and then does not write `home_region_v` for that entry (so it retries on the next scan). An N64 file in a fresh read parses the header in `homeHeader`; the extra re-read only happens for reused entries. N64 is not in `HOME_PLATFORMS`, so the scan now writes `home_region`, `rom_ext` (a reused zipped N64 keeps its platform) and `home_region_v` for it explicitly. The index comparison (`IndexEntry`) includes `rom_ext`, `home_region` and `home_region_v`, so the first marked scan counts as a change and is saved. Entries are written with `home_region_v: 2` for home systems and N64.

**Dead ends / limits.** Dreamcast (GD-ROM high-density area) and TG-CD return none. Saturn discs whose IP.BIN is on a multi-session or non-standard layout are not found. Region-free discs ("JUBKAEL...") follow the U rule.

Tests: `disc_serial` (Saturn iso/Mode 1 bin, area strings, PS1 Mode 2 iso/bin, serial prefixes, PBP and UMD ISO), `home.rs` (`disc_and_cart_header_regions_pick_the_japanese_boxes`), Kotlin `N64HeaderTest`, `HeaderRegionScanTest`.

CD CHDs: a frame with the CD sync pattern uses its mode byte (Mode 1 data at 16, Mode 2 at 24); a frame without sync is a cooked ISO/MODE1-2048 sector and its user bytes are at 0. Same rule for raw `.bin`. PS1 Japan `PBPX`/`PCPX` prefixes read as J; Asian codes (SLAJ, ULAS, UCAS) stay unknown.


## Addendum 2026-12-16: real CHDs and the zeroed sync

koko2's first device run showed no regions for the Saturn CHDs. Cause: the `chd` crate
returns CD frames with the 12-byte sync ZEROED (MAME's own reader regenerates it). The
review fix for cooked frames treated "no sync" as cooked and read the user data at 0, so
every real CD CHD failed (this also broke PS1 CHD product codes for disc labels in koko2).
`cd_user_data` now also treats twelve zero bytes followed by mode byte 1 or 2 as a raw
frame. Verified on Andrew's files: RSG_EX_SAT.chd -> J, Castlevania SotN (Ultimate
v1.1b)[PS1 Script].chd -> J, Strider 1 (Restorations).chd -> SLUS-01142 / U, Shin Megami
Tensei (English v1.1).chd -> SLPS-03170 / J. The scan now logs
`Header region <SYSTEM> <file>: <J|U|E|none>` for each disc or N64 cart it reads.
