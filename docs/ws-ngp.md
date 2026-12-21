# WonderSwan and Neo Geo Pocket (slot AJ 3.0.15)

Three levels: plain language, engineer, deep technical. They describe the same change. Status: unverified on a device; the Kotlin is compiled and unit-tested in the GitHub Checks run 48372579946 (still unverified on device). An independent Opus review found no blockers; its findings are fixed in the commit after 3.0.15's first push.

## 1. Plain language

slot. now has shelves for four more handhelds: the WonderSwan, WonderSwan Color, Neo Geo Pocket and Neo Geo Pocket Color. Put your `.ws`, `.wsc`, `.ngp` or `.ngc` games in their folders (wonderswan, wonderswancolor, ngp, ngpc, or one All Systems folder) and they show up as little cartridges, each in the right colour, with the WonderSwan Color one in clear plastic.

- The Neo Geo Pocket has two emulators: Beetle NeoPop (the default) and RACE. Pick one for the whole system in Settings > Systems, or per game by opening the cartridge on the shelf with X (Cart Studio) or SELECT (the board/menu) and choosing a chip. The WonderSwan has one, Beetle WonderSwan, and its cartridge opens the same way; inside the board X toggles the file-name band, like on the other systems.
- Games that were made to be held upright on a WonderSwan are turned for you; sideways games stay as they are.
- Saves are kept in the same folders as for other systems. The Neo Geo Pocket's saves have their own file types (`.flash` for NeoPop, `.ngf` for RACE), and they are copied to your saves folder like the Neo Geo's.
- Each system has its own Shader, Blending, and LCD Effect settings, plus Language (and Palette and Audio Filter for the WonderSwan). Each also has its own frame around the picture (a bezel), picked automatically for a 4:3, 16:9 or 3:2 screen.
- Not included: cheats, RetroAchievements and wallpapers for these systems.

## 2. Engineer level

Concepts, by analogy:

- A libretro core is a plugin (a shared library) with a fixed C ABI: the host calls `retro_run` once per frame and answers the core's `environment` callback (a feature-negotiation call, like a plugin host's `get_capability`). The fork bundles each core into the APK and loads it by name.
- A ROM header is a few bytes at a known offset. Neo Geo Pocket carts say "colour" at 0x23; a WonderSwan ROM keeps a 10-byte footer at its end with the console it needs and a flags byte whose bit 0 means "held upright". We read those directly instead of trusting the file extension (a `.ws` file can be a colour game). Exception: the shelf's clear WonderSwan Color cart is still chosen by file extension (see section 3).
- "Save RAM" on these systems is flash memory, so the core writes a different file: `<game>.flash` (NeoPop) or `<game>.ngf` (RACE). The storage layer (RetroArchStorage.kt) mirrors saves between the app's private folder and a folder the user picked through Android's document picker. It already knew a list of "extra" file extensions per core (Geolith's `.nv`, `.mcr`); this change adds two entries to that list and nothing else.
- Platform and core lists are enums that are stored by index in saved files and shared with Kotlin by name. The rule is append-only: new values go at the end, so existing saves and settings keep their meaning. Every new settings field has a serde default so an old settings file still loads.
- Rotation: a core can ask the host to turn the picture ("SET_ROTATION, N quarter turns"). Cygne draws an upright game sideways and expects the host to turn it, so the libretro layer now keeps both buffers and rotates the pixels before they reach the screen, swapping width and height.
- A state-generation record guards against loading a stale save state. Its key is `<id>.<core>.gen-<digits>`; the old parser rejected `_` in its allowed-character check, so core names like `mednafen_wswan` failed (upstream issue #133). It now strips the known prefix and checks the rest is digits.
- Cart art: carts are PNG moulds with a label well, two "chip footprints" where cores plug in, and a title chip. The WonderSwan mould is marked `single_core`: its board prints no sockets. It still opens, like PS1 (whose two cores are the same one).
- Overlays: upstream's own bezel code is ported for these two systems (`own_overlay.rs`), alongside the fork's Watomsk bezels; the picture shapes it fits are in the video-mode layer.

Trade-offs: the extra-save size cap stays 2 MiB because the code that reads existing folder files uses that cap, so a bigger flash file would be written once and then fail to read back. No cheats or achievements, to keep the port small.

## 3. Deep technical

Platforms and cores (append-only)
- `Platform::ALL` is 17 (Ngp, Ws appended after Dreamcast; dirs NGP, WS; extensions ngp ngc ngpc / ws wsc). `Core::ALL` is 20 (Neopop `mednafen_ngp`, Race `race`, BeetleCygne `mednafen_wswan`); Neopop is `primary_for(Ngp)`, Race `alternate_for(Ngp)`; Ws has the same core in both slots (`Core::single`). Kotlin folder names: "Beetle NeoPop", "RACE", "Beetle WonderSwan" (Systems.kt CORE_FOLDERS).
- Cores are built by scripts/build-home-core-android.sh at pinned revisions (beetle-ngp a50d5ac, RACE c660d9a, beetle-wswan 4b01295); the CI workflows build, unzip-check and revision-check them.

Settings (crates/slot-android/src/settings.rs; all `#[serde(default)]`)
- Keys: 111 core_ngp, 112 shader_ngp, 113 shader_ws, 114 blending_ngp, 115 blending_ws, 116 lcd_effect_ngp, 117 lcd_effect_ws, 118 ngp_language, 119 ws_palette, 120 ws_language, 121 ws_audio_filter, 122 bezel_ngp, 123 bezel_ws. Defaults: shaders LCD3x; blending Mix for the WonderSwan.
- `bfi_systems` widened from u16 to u32 (one bit per `Platform as u32 & 31`; a 17-platform ALL overflows 16 bits); old files with `"bfi_systems":2` still load (test).
- Core options written at start: `wswan_mono_palette` from WS_PALETTES = ["default", "wonderswan", "wondeswan_color", "swancrystal"] (the third is the core's own spelling), `wswan_language`, `wswan_sound_low_pass`; for WonderSwan games also `wswan_rotate_display` = portrait|landscape from `ws_upright`, `wswan_rotate_keymap` = auto, `wswan_60hz_mode` from `handheld_core_60hz(75.47)`; for RACE `race_audio_samplerate` = 48000.

Runtime strings and values (runtime.rs)
- Strings 165 "Neo Geo Pocket", 166 "WonderSwan" (Settings > Systems titles), 167 Language, 168 Palette, 169 Audio Filter. Fork precedent ended at 164; SYSTEM_TITLES grows to 11 entries.
- Values 180-182 core names (Neopop, Race, BeetleCygne), 183 Language list, 185 WonderSwan Palette (WS_PALETTES order), 189 start of OWN_BEZEL_VALUES (slot.'s own bezels) through 192.

Header probes (crates/slot-android/src/game.rs)
- `colour_cart(Ngp)`: byte 0x23 == 0x10. `colour_cart(Ws)`: ROM[len-9] & 1 (footer's console byte). `ws_upright`: ROM[len-10 + 6] & 1 (footer flags byte). Used for the cart shape, the options above and `upright`/`colour` accessors. library.rs `colour_swan` decides the shelf's clear cart by extension (`.wsc`, or the ZIP's inner `rom_ext`), not by these bytes: the library scan has no footer bytes, and passing a footer flag through Kotlin's cache and RomEntry was not done. A colour game named `.ws` therefore gets the black cart on the shelf but the Color bezel in game (the bezel reads the footer). Follow-up: carry a footer colour flag from the Kotlin scan (as `wsBattery` does) into RomEntry.
- Save names: `named_rom` list includes Neopop and Race so `Saves/<core folder>/<stem>.flash|.ngf` are used like Bsnes and Geolith's.
- #133: `active_state_generation` requires the key to start with `<id>.<core>.gen-` followed by non-empty digits only (`valid_nonce`), and total length <= 180.

Rotation (crates/slot-retro/src/libretro.rs, ffi.rs)
- `SET_ROTATION = 1`: `h.rotation` is the core's step count; `turn_frame(h, cols, rows)` swaps `video` with `unturned`, then for rotation 1 maps (x, y) -> (y, cols-1-x), 2 -> (cols-1-x, rows-1-y), 3 -> (rows-1-y, x), and sets `h.frame` to (rows, cols) for odd rotations. Test: Beetle Cygne portrait, 224x144 drawn, SET_ROTATION 1 gives a 144x224 frame. Finding: with `wswan_rotate_display` = portrait the core draws the frame in landscape layout and relies on the host to turn it (SET_ROTATION); the host had to implement the turn, counter-clockwise like RetroArch, or upright games would be drawn on their side.

UI and layout
- Console slot-bar families 7 (Neo Geo Pocket), 8 (WonderSwan), 9 (WonderSwan Color) in `slot_ui::bitmaps` (bitmaps.rs; these are the console bars, not Controls pages) (`CONSOLE_SLOTS` 7 -> 10; slot_{front,back}_{ngp,ws,wsc}{,_dark,_light}.png); family 9's pearl-blue bar takes white ink (`!matches!(family, 3 | 6 | 9)`). controls.rs gets NGP, WS and WS_UPRIGHT tables ("ngp", "ws", "wsv"), SYSTEMS 9 -> 12.
- Picture shapes (video_mode.rs `own_shapes`): NGP 160x152; WS 224x144 and 144x224; the shapes count as "handheld" for fitting. Bezels: Bezel::NGP = [None, NgpAuto, Ngp, NgpColor] and Bezel::WS = [None, WsAuto, Ws, WsColor] (AUTO picks the Color or the plain logo by colour cart on both systems; the screen's shape (4:3, 16:9, 3:2) only decides side bars versus a band); assets/overlays-3.0/{wonderswan,wonderswan-color,neo-geo-pocket,neo-geo-pocket-color}.png.
- Art: home moulds NeoGeoPocket (280 tall, footprints 98x64), WonderSwan and WonderSwanColor (188 tall, clear plastic with an opacity map), `MouldArt.single_core`. `board.rs` prints no sockets for a single-core board; since this release the cart opens (SELECT, runtime.rs key 109, opens the board/menu; X on the shelf opens Cart Studio; X inside the board toggles the name band) with the core picker showing its one core, and Ngp/Ws have their own blank chip textures (`home_chip_blanks[4..6]`). `slot_ui::cart_opens` and its shake refusal were removed.

Kotlin
- Systems.kt constants and extensions; RomLibrary/RomFolders folders ngp, ngpc, wonderswan, wonderswancolor; HomeCartLabels, CartArt shelves; RetroArchStorage: `extraSaveNames("Beetle NeoPop") = [flash]`, `("RACE") = [ngf]`, `transferKind` accepts `.flash` and `.ngf`, `MAX_EXTRA_SAVE = MAX_SAVE` (2 MiB; 4 MiB rejected: writeSaf, planTransfer and the transfer limit read existing files with MAX_SAVE). The extras are staged in, mirrored out and transferred wherever Geolith's `.nv`/`.mcr` are (`extraLocals`); this fork has no SaveDeletes or SlotFolder classes.

Known issues and not done
- Rollback hazard: if WonderSwan BFI (bit 16 of `bfi_systems`, now u32) is enabled, a Previous Versions downgrade to 3.0.14 cannot parse Settings.json.
- Sideways WonderSwan games get no overlay on the 3:2 KONKR screen (upright ones do).
- Settings > Systems > WonderSwan > Controls edits only the sideways `ws` layout; the upright `wsv` layout is edited in game only.
- No cheats, no RetroAchievements, no wallpapers. Everything unverified on device; Kotlin and the three core builds are only checked by CI (run 48372579946).

## Labels (slot AJ 3.1.0)

**Plain language.** A WonderSwan or Neo Geo Pocket cart now shows a plain text label unless a real label scan of that game is available. The box art that 3.0.22 put on these carts looked like the wrong picture, so it is gone. My own personal build carries scans downloaded ahead of time; the public app has none.

**Engineer level.** The label code asks, in order: a bundled scan (a file named by the game's CRC32 checksum inside the APK), slot.'s art set, then nothing: for these two systems the fuzzy name-matching guess is switched off (`guessLabel` returns null for `ArtCatalogs.cartThumbRepos` platforms), which the app records as a final miss until the file changes. The first start after an update runs a one-time pass per bundle version (`pocketQueue`) that clears the pocket carts' "done" state so they are looked at again; a label the app saved earlier is replaced or deleted only when its bytes equal the app's own cached copy (so a label made by hand is never touched, and neither is one Cart Studio marks as picked).

**Deep technical.** Bundle layout: `assets/personal/labels/<ws|ngp>/<CRC32 upper>.webp` (WS covers WSC, NGP covers NGPC; lossy WebP, longest side 640) plus `version.txt` (12 hex of a hash over the packed set). `PersonalLabels.find` is called first in `HomeCartLabels.ownLabel` (so the shelf pass, the prefetch workers and Cart Studio agree) and returns media type `support-texture`, region `personal`, which `labelPng` scales to `LABEL_MAX` without a window cut; the shelf's letterbox rule (`label_fits` / `fit_label_contain_rgba`) still applies for shapes off the strip. `fill()`: `replaces` (target exists, no `.picked` marker, `PersonalLabels.isUnchangedAuto` against `home-real-labels/<crc>.png`) is computed before the real-copy write; the NOT_FOUND branch deletes an unchanged auto label (the shared real copy stays, another cart of the same dump may compare against it). State key `_pocket_labels_<version|none>` in `home-labels-v1.json`. Packer: `tools/fork-dev/personal-apk/add_labels.py` (`add_bios.py --labels DIR`, personal APK only; the scans come from the pre-scrape tool in `tooling/label-prescrape`). Known issue: NGP carts that held an earlier box art can keep it (cause not found).

## Labels (slot AJ 3.0.22, replaced by the above in 3.1.0)

**Plain language.** WonderSwan and Neo Geo Pocket carts used to stay label-less, and the app kept retrying them as if the internet were down. It now works out which game a cart is from its file name, and uses that game's box art (or its title screen) as the cart's label. A cart it cannot place is left alone instead of being retried forever.

**Engineer level.** Labels normally come from slot.'s own art set, keyed by a ROM's CRC, with ScreenScraper as the next source (only in builds that hold its keys). These two systems are in neither: the art set has no index for them, and public builds have no ScreenScraper keys. The only source left is a fuzzy match of the file name against the official game list (a No-Intro DAT from libretro-database), then a picture for the matched name from the libretro-thumbnails repositories. The Color list is searched together with its mono sibling (like Game Boy / Game Boy Color), because a hack or translation may carry either. A system with no list at all used to be reported like a network failure, which is retried at every launch; that is now a final miss, stored until the file changes.

**Deep technical.** `ArtCatalogs.dats` gains `WS`, `WSC`, `NGP`, `NGPC` (`no-intro/Bandai - WonderSwan.dat`, `... WonderSwan Color.dat`, `SNK - Neo Geo Pocket.dat`, `... Neo Geo Pocket Color.dat`); `datTag` maps WSC/NGPC back to WS/NGP so `CartGuess.candidates` returns `(WS|NGP, crc)` pairs as `SlotArtSet.entries` expects. `cartCatalog` groups WS+WSC and NGP+NGPC. `CartGuess.ranked` exposes the scored picks (names); `HomeCartLabels.guessThumbnail` (platforms in `ArtCatalogs.cartThumbRepos`, kept apart from `thumbRepos`, which marks disc systems) tries `Named_Boxarts` for each pick in the repo of the cart's generation (`.wsc`/`.ngc`/`.ngpc` = Color, else mono), then the sibling repo; then `Named_Titles` and `Named_Snaps` for the best pick only. File names are the DAT name with the characters & * / : ` < > ? \ | " replaced by `_` (`ArtGuess.thumbnailName`), URL-encoded; a short text body ending in `.png` is a git symlink and is followed once. The picture is stored as media type `box-art`, which `labelPng` keeps whole (scaled to `LABEL_MAX`). HTTP 404 moves on, any other non-200 or an I/O error throws (NETWORK_ERROR, retried); `guessLabel` returns null without setting `guessUnavailable` when `ArtCatalogs.hasCartCatalog(platform)` is false (NOT_FOUND). Repo coverage is partial (spot checks: mono repos hold the mono games, Color repos the Color ones, some Color games only have a title screen, a few none).
