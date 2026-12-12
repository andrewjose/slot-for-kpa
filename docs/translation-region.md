# Fan translations count as Japan (3.0.16)

Three levels: plain language, engineer, and deep technical. Scope: region selection and title aliases only; no cartridge/case shape changes beyond the N64/Saturn moulds documented in `home-moulds-accuracy.md`.

## 1. Plain language

A file tagged as a fan translation is treated as a Japanese game **when its file name has no region tag**. `Adventure Island 4 (English v1.0)` therefore gets a Famicom shell and a Japanese label instead of a US NES shell. A translated N64 or Saturn game likewise gets the new Japan mould.

An explicit region in the file name always wins. `Adventure Island 4 (USA) (English v1.0)` stays a US NES cart, and a translated game tagged `(USA)` does not get a Japan mould. If there is no region tag and no translation tag, the ROM header decides as before.

**This is a name-based heuristic, not a fact about every patch.** It is wrong for a translation of a Western game (rare in this library), and an untagged, untranslated-looking name cannot be distinguished from a US release. Use Cart Studio to correct an individual shape. The heuristic does not rewrite ROM metadata or change how a game boots.

## 2. Engineer level

The precedence is shared by the Kotlin label code and Rust shell code:

1. `name_regions` / `HomeCartLabels.nameRegions`: an explicit filename region tuple wins. Japan must be Japan-only (`j && !u && !e`) to select a Japan mould. Existing multi-region preference is USA, then Europe, then Japan-only.
2. With no region tuple, `ArtGuess.translated(filename)` (Kotlin) or `fan_translated(stem)` (Rust) forces Japan, even if the patched ROM's header says USA.
3. Otherwise use the ROM header region (`J`, `U`, `E`, or unknown), preserving the old default when it is unknown.

Kotlin changes:
- `HomeCartLabels.preferredRegion` centralises that rule. `shell()` uses it for NES/SNES/Mega Drive and `labelRegions()` for those systems plus Neo Geo Pocket and WonderSwan.
- `HomeCartLabels.guessLabel()` now passes the same preferred region to `CartGuess.candidates`; it previously let the raw header override the translation rule.
- `NeoGeoArt.regionsFor()` uses the same name tags and translation fallback. Neo Geo has no header region on this path, so an untagged non-translation keeps its old west-first order.
- GB/GBC/GBA already had the rule in `CartGuess.preferredRegion`; `OfficialArtResolver` uses it. PS2/PSX/PSP/TG-CD and the other disc lookups already use `ArtGuess.rank` and `LaunchBoxArt.pickRegion`. Those working paths were regression-tested, not redesigned.

Rust changes:
- `fan_translated` mirrors the Kotlin tag patterns; `home_pick` applies the same precedence for NES/SNES/Mega Drive and the N64/Saturn box choices.
- `home_shell` and slot-android's library `auto_shell` therefore return the same region/mould as Kotlin's label. An explicit Cart Studio shape still wins.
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

Kotlin `preferredRegion` returns `J`/`U`/`E`. It checks `nameRegions(filename.ifBlank { title })` first and maps that to the old multi-region behaviour, then checks `ArtGuess.translated`, then `Rom.region`. `guessLabel` converts those letters to `JAPAN`/`USA`/`EUROPE` only after applying the helper.

Rust computes `translated` before `name_regions`. An explicit tuple produces `(japan_only = j && !u && !e, usa = u)` exactly as before. With no tuple it produces `(translated || region == "J", !translated && region == "U")`. The aliased title key is selected only when `translated` is true; `title_key` itself is unchanged for other callers.

Regression coverage:
- Rust `fan_translations_count_as_japan_after_name_tags_and_before_headers`: untagged translated NES -> Famicom, translated with `(USA)` -> NES, ordinary untagged NES unchanged, SNES/MD, and translated N64/Saturn -> `boxjp`/`boxsq`.
- Rust `translation_tags_match_the_kotlin_art_guess_fixtures`: shared tag positives and negatives.
- Rust `translation_aliases_land_on_real_famicom_colour_and_publisher_keys`: every alias target exists; Adventure Island 4, Banana Prince's `133266` colour, and Quest of Ki's Namco mould are asserted.
- Kotlin `HomeCartLabelsTest.translationsCountAsJapanAfterNameTagsAndBeforeHeaders`: the same filenames choose the same shell/label region, including NGP/WS.
- Kotlin `ArtGuessTest`: GB/GBA explicit-region precedence and translation-before-header; `LaunchBoxArtTest`: a translated `(USA)` disc chooses North America when both boxes exist; `NeoGeoArtTest`: translation, explicit USA, multi-region and short `(J)` ordering.

Kotlin cannot be compiled in this WSL checkout (no Android SDK/Gradle environment), so those tests are added for CI but were not executed locally. Rust tests run locally. Device art fetching, real ROM-header combinations, and visual shell/label results remain unverified. Late label publishing/performance work is explicitly not part of this change.
