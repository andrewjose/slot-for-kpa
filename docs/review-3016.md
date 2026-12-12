# slot AJ 3.0.16 independent review and fixes

## Reviewer and scope

The dedicated `@reviewer` agent could not start because the organisation blocks its hosting region. A fresh `general` agent performed the independent read-only review instead; it had not seen the implementation. Scope: `aedcc45..3032176` (Tasks A/B/C), branch safety, test evidence, ARTS/ALL ordering, the 3.0.13 Port 1 history, Kotlin-by-reading, and region logic.

Verdict at first pass: **not code-review GO**. One blocker and two medium gaps. Task A and the mould enum/art wiring passed; the build branch was still `2321a23`, with no release, versionName, BIOS, personal-asset, or forbidden-shape changes.

## Finding 1: Saturn's deliberate Disc choice was overwritten (blocker)

`auto_shell` began returning a regional Saturn choice. `chosen_shell` then treated every outline whose platform was not Saturn (including `Disc` and `JewelCase`, both platform PSX) as a colour edit and replaced it with `boxsq`/`saturn`.

Fix:
- `crates/slot-android/src/library.rs`: for N64/Saturn, only `Outline::Auto` is replaced with the regional automatic outline. A deliberate shared disc case or bare Disc is left alone. Existing NES/SNES/MD/FDS/NGP/WS reconciliation is unchanged.
- `crates/slot-ui/src/home.rs`: the `home_mould_of` filter now permits shared disc cases on every disc platform, including Saturn and Dreamcast, instead of only when the default system's family is `Disc`.

Regression tests:
- `saturn_studio_shapes_win_and_only_auto_keeps_the_regional_mould`: real `RomEntry.shell_override -> carts_by_platform` for Japanese and US Saturn, `disc` and `jewelcase`; `auto` colour/finish edits still preserve the regional mould.
- `a_shape_cart_studio_picked_beats_the_disc_art`: shared jewel case also survives on Saturn and Dreamcast.

## Finding 2: explicit regions outside J/U/E could fall through to Japan

`ArtGuess.regionOf` recognises Korea, but the Home/Rust tuple parsers did not, so `Game (Korea) [T-En]` could be treated as a Japanese translation.

Fix:
- Kotlin `HomeCartLabels.explicitRegion` returns `J`/`U`/`E`/`OTHER`, or null only when no explicit region exists. It also handles ArtGuess's combined short tags. `preferredRegion` and `NeoGeoArt.regionsFor` use it.
- Rust `explicit_region` mirrors the same result; `home_pick` treats E/OTHER as non-Japan and only falls through to translation/header when there is no explicit tag.

Regression tests cover translated Korea on NES/N64/Saturn and Neo Geo, plus combined `(UE)` -> USA. Korea is not mapped to Japan or given a made-up media region.

## Finding 3: N64/Saturn header fallback was only proven in a pure helper

The launcher scans do not supply `home_region` for N64/Saturn, so a pure `home_pick(..., region="J")` test implied production metadata that does not exist. The scoped fix is **not** to invent a new CHD/disc parser. Removed that test assertion and documented precisely:
- N64/Saturn automatic mould selection is filename/translation-based in production.
- Header fallback remains for platforms that supply it and for the existing art lookup paths.

Updated `docs/home-moulds-accuracy.md`, `docs/translation-region.md`, and `CHANGELOG.md`.

## Verification after fixes

- slot-android: **572 passed, the same 12 GL-environment failures, 2 ignored**.
- slot-ui: **73 passed, 1 known toast failure, 1 ignored**.
- slot-store `--lib`: **3 passed**.
- Extra full slot-store run: only the known `each_platform_takes_only_its_own_extensions` integration failure.
- Targeted saved Saturn overrides, shared disc cases, Korea, combined-USA, mould/art tables and alias tests pass.

Kotlin remains uncompiled locally and all device behaviour remains unverified.

## Independent re-review: GO, plus one parity hardening follow-up

The independent reviewer returned **GO at `496a2a0`**: all three findings resolved, no remaining blocker, and safe to push only `wip/3.0.16`. It confirmed the real Saturn override path, the explicit-region semantics, the header-scope documentation, and the supplied test logs.

As a final parity hardening, combined short USA tags are now case-insensitive in Kotlin as they already were in Rust (`UE` and `ue`), and `(Taiwan)` is an explicit `OTHER` region on both sides. The documentation retains the low limitation that an unrecognised country name is not guessed and may still reach the translation heuristic; this is not a universal country parser.

Pre-commit verification of this follow-up on 2026-12-12: slot-android **584 passed, 0 failed, 2 ignored** (the earlier 12 GL-environment failures did not recur); slot-ui **73 passed**, with only the known `every_toast_is_set_at_full_size` failure and 1 ignored; slot-store `--lib` **3 passed**. Logs are `/tmp/opencode/slot-3.0.16/precommit-*.txt`. Kotlin remains uncompiled locally. Final independent review of the follow-up is pending.
