# Fan translations count as Japan (3.0.16)

Three levels: plain language, engineer, and deep technical. Scope: region selection and title aliases only; no cartridge/case shape changes beyond the N64/Saturn moulds documented in `home-moulds-accuracy.md`.

## 1. Plain language

A file tagged as a fan translation is treated as a Japanese game **when its file name has no region tag**. `Adventure Island 4 (English v1.0)` therefore gets a Famicom shell and a Japanese label instead of a US NES shell. A translated N64 or Saturn game likewise gets the new Japan mould.

An explicit region in the file name always wins. `Adventure Island 4 (USA) (English v1.0)` stays a US NES cart, and a translated game tagged `(USA)` does not get a Japan mould. If there is no region tag and no translation tag, the ROM header decides as before.

**This is a name-based heuristic, not a fact about every patch.** It is wrong for a translation of a Western game (rare in this library), and an untagged, untranslated-looking name cannot be distinguished from a US release. Only the existing region vocabulary is recognised (now including Korea and Taiwan); an unrecognised country name is not guessed and can still reach the translation heuristic. Use Cart Studio to correct an individual shape. The heuristic does not rewrite ROM metadata or change how a game boots.

## 2. Engineer level

The precedence is shared by the Kotlin label code and Rust shell code:

1. `explicit_region` / `HomeCartLabels.explicitRegion`: an explicit filename region wins. Japan must be Japan-only (`j && !u && !e`) to select a Japan mould. Existing multi-region preference is USA, then Europe, then Japan-only. A real region outside J/U/E returns `OTHER`, so it is not overwritten by translation detection.
2. With no explicit tag, `ArtGuess.translated(filename)` (Kotlin) or `fan_translated(stem)` (Rust) forces Japan, even if the patched ROM's header says USA.
3. Otherwise use the ROM header region (`J`, `U`, `E`, or unknown) where the platform supplies it, preserving the old default when it is unknown. The N64 and Saturn launcher scans do not produce `home_region`, so their automatic mould choice is filename/translation-based in production; this change does not claim to add N64/Saturn header extraction.

Kotlin changes:
- `HomeCartLabels.explicitRegion` returns `J`/`U`/`E`/`OTHER` or null only for no explicit tag; `preferredRegion` then applies translation and header fallback. `shell()` uses it for NES/SNES/Mega Drive and `labelRegions()` for those systems plus Neo Geo Pocket and WonderSwan.
- `HomeCartLabels.guessLabel()` now passes the same preferred region to `CartGuess.candidates`; it previously let the raw header override the translation rule.
- `NeoGeoArt.regionsFor()` uses the same explicit-tag and translation fallback. Neo Geo has no header region on this path, so an untagged non-translation keeps its old west-first order.
- Fetched covers and labels use the same explicit tag as the case shape. `ArtGuess.rank`, `LaunchBoxArt.pickRegion` and `CartGuess.preferredRegion` (GB/GBC/GBA via `OfficialArtResolver`, and `CartGuess.candidates`) call one helper, `HomeCartLabels.artRegion`, built on `explicitRegion`: J -> `JAPAN`, U -> `USA` (`WORLD` kept for `(World)`), E -> `EUROPE` (a finer European name such as `FRANCE` kept), OTHER -> ArtGuess's own name (`KOREA`) or `OTHER`, never Japan. Null (no explicit tag) leaves the old chain untouched: translation -> `JAPAN`, then the header. Before this, those three used `ArtGuess.regionOf` directly and disagreed with the shape on `(Japan, USA)`, `(Japan, Europe)`, `(Asia)`, `(Taiwan) [T-En]` and lowercase `(ue)`/`(j) [T-En]`, so a Japanese portrait cover could land in a landscape N64 well or the reverse.
- `NeoGeoArt.regionsFor()` deliberately changed two orders through the shared tag: `(World)` is U, so `us`, `wor` now come before the European scans (before 3.0.16 Europe came first for every non-Japan name), and `(Asia)` is J, so `jp` comes first (it used to be west-first). Both follow the one rule (World counts as USA and Asia as Japan in `nameRegions` on both sides); untagged non-translations keep the old Europe-first order.
- Still on raw `ArtGuess.regionOf`, on purpose: `CartGuess.translationBand` (equivalent, since `explicitRegion` is null exactly when `regionOf` is null) and `CartGuess.japaneseCart` (whether to add the file-name band to a Japanese label, not which region's art to fetch).

Rust changes:
- `fan_translated` mirrors the Kotlin tag patterns; `explicit_region` mirrors the J/U/E/OTHER distinction, and `home_pick` applies the same precedence for NES/SNES/Mega Drive and the N64/Saturn box choices. Both explicit-region loops split a tag on commas (`(Korea, Taiwan)` is OTHER), and Rust's `region_prefix` copies Kotlin's last step, ArtGuess's case-insensitive prefix rule (`(USA Beta)` and `(usa beta)` are U, `(Brazil Beta)` OTHER), so prefixed tags agree too.
- Cart Studio: Shape = Automatic on N64/Saturn saves `Outline::Auto`, not the concrete `boxjp`/`boxsq`, so a later rename to `(USA)` switches the case back (`studio_outline`). The other way round, any concrete outline saved on N64/Saturn is a deliberate choice: Studio reopens on that Shape entry even when it equals the current automatic case (`loaded_outline`), so a later colour/finish edit keeps a Saturn/Disc/Box/Jewel case choice instead of saving Automatic.
- `home_shell` and slot-android's library `auto_shell` therefore return the same region/mould as Kotlin's label wherever both have that metadata. N64/Saturn mould selection is name/translation-based because those scans have no region header. An explicit Cart Studio shape still wins, including Saturn's shared `Disc` and disc cases; only `Outline::Auto` is replaced by the regional outline for a colour/finish edit.
- `TRANSLATION_TITLE_ALIASES` is consulted only for a tagged translation. It maps an English `title_key` to the existing Japanese Famicom colour/publisher key, so an English title no longer misses `famicom_table`. Normal names that already match need no alias.

### Verified title aliases

These are deliberately small, owned-game aliases, not a generated or guessed dictionary. Each target already exists in `assets/home/famicom.tsv`.

| English title key | Japanese Famicom key | Evidence |
|---|---|---|
| `adventureisland4`, `adventureislandiv` | `takahashimeijinnoboukenjimaiv` | [Demiforce translation](https://www.romhacking.net/translations/86) |
| `bananaprince` | `banananoujinodaibouken` | [KingMike translation](https://www.romhacking.net/translations/685) |
| `thequestofki` | `kinoboukenthequestofki` | [Zynk Oxhyde translation / No-Intro name](https://www.romhacking.net/translations/2029) |
| `samuraipizzacats` | `catnindenteyandee` | [Vice translation](https://www.romhacking.net/translations/1741) |
| `fireemblem`, `fireemblemshadowdragonandthebladeoflight` | `fireemblemankokuryuutohikarinotsurugi` | [Quirino translation / No-Intro name](https://www.romhacking.net/translations/1593) |
| `godslayersonataofthedistantheavens` | `godslayerharukatenkuunosonata` | [Stardust Crusaders translation / No-Intro name](https://www.romhacking.net/translations/3793) |
| `takeshischallenge` | `takeshinochousenjou` | [KingMike translation](https://www.romhacking.net/translations/1682) |
| `littleninjahattori` | `ninjahattorikunninjawasyugyoudegozarunomaki` | [pacnsacdave translation](https://www.romhacking.net/translations/2220) |
| `wingofmadoolathe` | `madoolanotsubasa` | [Psyklax translation / No-Intro name](https://www.romhacking.net/translations/3060) |
| `thelordofking` | `lordofkingthe` | [BlackPaladin translation / No-Intro ordering](https://romhackplaza.org/translations/the-lord-of-king-english-translation-nes) |

No unverified aliases were added. Extend this table only with evidence for the exact game and exact No-Intro romanization.

## 3. Deep technical

`ArtGuess.translated` and Rust `fan_translated` recognise the same forms: `[T-En ...]`, `[T+Eng ...]`, the optional-sign bracket form, `(English ...)`, `English vN`, `English patch...`, `English translation`, the standalone words `translated` / `translation`, and `(patched)`. No-Intro's `(En)` and a bare `English` do not count; `Retranslation` alone is not broadened into a new rule. Shared positive/negative fixtures guard parity.

Kotlin `explicitRegion` order: `nameRegions` (exact comma-split words: Japan-only -> J, any USA/World -> U, else Europe -> E); then each comma-split tag part `ue`/`ju`/`jue` -> U, `korea`/`taiwan` -> OTHER (case-insensitive); then `ArtGuess.regionOf`'s prefix rule (`\((USA|Europe|Japan|World|Asia|Korea|Brazil|Australia|France|Germany|Spain|Italy)\b` with `IGNORE_CASE`; Rust compares ASCII-case-insensitively: Japan -> J, USA/World -> U, Europe -> E, the rest OTHER). Rust `explicit_region` is the same three steps (`name_regions`, the split loop, `region_prefix`). Kotlin `preferredRegion` returns `J`/`U`/`E`/`OTHER`: `explicitRegion`, then `ArtGuess.translated` only when that is null, then `Rom.region`. `guessLabel` converts J/U/E to `JAPAN`/`USA`/`EUROPE`; for `OTHER` it passes no region, and `CartGuess.candidates` falls back to `CartGuess.preferredRegion`, which now returns `artRegion`'s `KOREA`/`OTHER` for such a name instead of reaching the translation -> `JAPAN` rule.

### Region parity table

Walked by hand through both implementations and asserted on both sides (Rust `home_art::REGION_PARITY`, Kotlin `HomeCartLabelsTest.regionParity`). "Cover" is `HomeCartLabels.artRegion`, falling back to translation -> `JAPAN` when null. "JP case" is the automatic N64 `boxjp` / Saturn `boxsq`.

| Name | Kotlin explicit | Rust explicit | Cover | JP case | Agree |
|---|---|---|---|---|---|
| `Game (Japan)` | J | J | JAPAN | yes | yes |
| `Game (J)` | J | J | JAPAN | yes | yes |
| `Game (j) [T-En]` | J | J | JAPAN | yes | yes |
| `Game (Asia)` | J | J | JAPAN | yes | yes |
| `Game (Japan) [T-En by X]` | J | J | JAPAN | yes | yes |
| `Game (USA)` | U | U | USA | no | yes |
| `Game (U) [!]` | U | U | USA | no | yes |
| `Game (World)` | U | U | WORLD | no | yes |
| `Game (UE)` / `(JU)` / `(JUE)` | U | U | USA | no | yes |
| `Game (ue) [T-En]` | U | U | USA | no | yes |
| `Game (Japan, USA)` | U | U | USA | no | yes |
| `Game (USA Beta) [T-En]` | U | U | USA | no | yes |
| `Game (usa beta) [T-En]` | U | U | USA (prefix rule ignores case) | no | yes |
| `Game (Europe)` | E | E | EUROPE | no | yes |
| `Game (Japan, Europe)` / `(Europe, Japan)` | E | E | EUROPE | no | yes |
| `Game (France)` | E | E | FRANCE | no | yes |
| `Game (Korea) [T-En]` | OTHER | OTHER | KOREA | no | yes |
| `Game (Taiwan) [T-En]` | OTHER | OTHER | OTHER | no | yes |
| `Game (Korea, Taiwan) [T-En]` | OTHER | OTHER | KOREA | no | yes |
| `Game (Hong Kong, Korea) [T-En]` | OTHER | OTHER | OTHER (Korea is not right after the parenthesis) | no | yes |
| `Game (Brazil Beta) [T-En]` | OTHER | OTHER | OTHER (BRAZIL is in the European group, so `artRegion` does not keep it for OTHER) | no | yes |
| `Game [T-En]` | null | None | JAPAN (translation) | yes | yes |
| `Game (T-En by X)` | null | None | JAPAN (translation) | yes | yes |
| `Game Translation` | null | None | JAPAN (translation) | yes | yes |
| `Game` | null | None | header, else none | no | yes |

Rust computes `translated` and calls `explicit_region`. Explicit J produces Japan-only, U produces USA, E or OTHER produces neither, and only a null result falls through to `(translated || region == "J", !translated && region == "U")`. The aliased title key is selected only when `translated` is true; `title_key` itself is unchanged for other callers.

Regression coverage:
- Rust `fan_translations_count_as_japan_after_name_tags_and_before_headers`: untagged translated NES -> Famicom, translated with `(USA)` -> NES, ordinary untagged NES unchanged, SNES/MD, and translated N64/Saturn -> `boxjp`/`boxsq`.
- Rust `translation_tags_match_the_kotlin_art_guess_fixtures`: shared tag positives and negatives.
- Rust `translation_aliases_land_on_real_famicom_colour_and_publisher_keys`: every alias target exists; Adventure Island 4, Banana Prince's `133266` colour, and Quest of Ki's Namco mould are asserted.
- Kotlin `HomeCartLabelsTest.translationsCountAsJapanAfterNameTagsAndBeforeHeaders`: the same filenames choose the same shell/label region, including NGP/WS, explicit `(Korea)`/`(Taiwan)` -> OTHER and combined `(UE)`/`(ue)` -> USA.
- Rust `explicit_regions_match_the_kotlin_parity_table` and Kotlin `HomeCartLabelsTest.explicitRegionMatchesTheRustParityTable`: the parity table above (explicit tag and Japan case on N64 and Saturn).
- Kotlin `HomeCartLabelsTest.artRegionFollowsTheExplicitTagTheCaseShapeUses`, `ArtGuessTest.theCoverRegionIsTheCaseShapesExplicitTag` (rank and `CartGuess.preferredRegion`) and `LaunchBoxArtTest.theBoxRegionIsTheCaseShapesExplicitTag`: every name that used to disagree.
- Rust `automatic_shape_on_n64_and_saturn_saves_auto_so_a_rename_switches_the_case` (slot-android cart_studio): Automatic saves `Outline::Auto` and `chosen_shell` then follows the renamed file's automatic case.
- Kotlin `ArtGuessTest`: GB/GBA explicit-region precedence and translation-before-header; `LaunchBoxArtTest`: a translated `(USA)` disc chooses North America when both boxes exist; `NeoGeoArtTest`: translation, explicit USA, multi-region, short `(J)`, Korea and combined USA ordering.
- Rust `a_deliberate_n64_or_saturn_shape_equal_to_the_automatic_case_stays_pinned_after_a_colour_edit` (slot-android cart_studio): a saved Saturn/Disc/Jewel case (Saturn) or Box (N64) whose automatic case is the same shape reopens on that entry, a colour edit saves it again, and a rename to a Japanese name keeps it; saved Automatic reopens as Automatic; NES keeps the old auto-equal -> Automatic behaviour.
- Rust `saturn_studio_shapes_win_and_only_auto_keeps_the_regional_mould` (slot-android) proves Japanese and US `RomEntry.shell_override` paths preserve a deliberate `Disc` or `jewelcase`, while `auto` colour/finish edits retain `boxsq`/`saturn`. Slot-ui also covers shared disc cases on Saturn and Dreamcast.

Kotlin cannot be compiled in this WSL checkout (no Android SDK/Gradle environment), so those tests are added for CI but were not executed locally. Rust tests run locally. Device art fetching, real ROM-header combinations, and visual shell/label results remain unverified. Late label publishing/performance work is explicitly not part of this change.
