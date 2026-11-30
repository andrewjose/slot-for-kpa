//! GB/GBC carts run on mGBA or Gambatte. Both keep RetroArch's per-core
//! folders (Saves/mGBA, Saves/Gambatte), so switching the chip on the board
//! must bring the newer cartridge battery along instead of starting over.
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use slot_store::{Core, Platform};

/// Library > Share Saves: off keeps each core's own battery, like mGBA/gpSP.
static SHARING: AtomicBool = AtomicBool::new(false);

pub fn set_sharing(enabled: bool) { SHARING.store(enabled, Ordering::Release); }

pub fn sharing() -> bool { SHARING.load(Ordering::Acquire) }

/// Slot's palette list uses mGBA's names; Gambatte ships the same GBC boot
/// and SGB palettes under its own names.
pub fn gambatte_palette(mgba: &str) -> Option<&'static str> {
    Some(match mgba {
        "Grayscale" | "GBC Gray ←B" => "GBC - Grayscale",
        "DMG Green" => "GB - DMG",
        "GB Pocket" => "GB - Pocket",
        "GB Light" => "GB - Light",
        "GBC Brown ↑" => "GBC - Brown",
        "GBC Red ↑A" => "GBC - Red",
        "GBC Dark Brown ↑B" => "GBC - Dark Brown",
        "GBC Pale Yellow ↓" => "GBC - Pastel Mix",
        "GBC Orange ↓A" => "GBC - Orange",
        "GBC Yellow ↓B" => "GBC - Yellow",
        "GBC Blue ←" => "GBC - Blue",
        "GBC Dark Blue ←A" => "GBC - Dark Blue",
        "GBC Green →" => "GBC - Green",
        "GBC Dark Green →A" => "GBC - Dark Green",
        "GBC Reverse →B" => "GBC - Inverted",
        // Its colours are picked by gambatte_twb64() below.
        slot_store::TWB64_GAME_COM => "TWB64 - Pack 1",
        sgb => {
            const SGB: [&str; 32] = [
                "SGB - 1A", "SGB - 1B", "SGB - 1C", "SGB - 1D",
                "SGB - 1E", "SGB - 1F", "SGB - 1G", "SGB - 1H",
                "SGB - 2A", "SGB - 2B", "SGB - 2C", "SGB - 2D",
                "SGB - 2E", "SGB - 2F", "SGB - 2G", "SGB - 2H",
                "SGB - 3A", "SGB - 3B", "SGB - 3C", "SGB - 3D",
                "SGB - 3E", "SGB - 3F", "SGB - 3G", "SGB - 3H",
                "SGB - 4A", "SGB - 4B", "SGB - 4C", "SGB - 4D",
                "SGB - 4E", "SGB - 4F", "SGB - 4G", "SGB - 4H",
            ];
            let wanted = sgb.strip_prefix("SGB ")?.replace('-', "");
            SGB.into_iter().find(|name| name[6..] == wanted)?
        }
    })
}

/// Gambatte's TWB64 Pack 1 entry for a slot. palette from that pack.
pub fn gambatte_twb64(name: &str) -> Option<&'static str> {
    (name == slot_store::TWB64_GAME_COM).then_some("TWB64 028 - Game.com Ver.")
}

/// The other core whose battery file holds the same SRAM: mGBA and
/// Gambatte for GB/GBC, FCEUmm and Nestopia for NES, Snes9x and bsnes for
/// SNES, Genesis Plus GX and PicoDrive for a Mega Drive cart's battery SRAM
/// (see md_shares_sram and carry_md).
fn other_core(which: Core, platform: Platform) -> Option<Core> {
    if platform == Platform::Gba || !which.runs(platform) {
        return None;
    }
    let first = Core::primary_for(platform);
    Some(if which == first { Core::alternate_for(platform) } else { first })
}

/// Before `which` boots a cart that two cores run (GB/GBC, NES, SNES, Mega
/// Drive), bring the other core's battery over when it holds the newer
/// progress. Only the SRAM bytes both cores share are replaced: mGBA's
/// trailing RTC block survives a Gambatte save. The file being replaced is
/// kept as `<stem>.srm.before-<other>`.
///
/// "Newer" is decided by content, like GBA's Share Saves: Saves/Shared/
/// <system>/<stem>.srm holds the bytes both cores last agreed on, so a save
/// copied in from a PC (fresh date, old progress) can't win by its date.
/// When both cores changed since then, nothing is carried here: the app
/// asks first (share_check / share_resolve). Without that record yet (games
/// shared before 3.0.2), the newer file date decides once, as before.
///
/// Returns true when a battery came across: the caller must not resume an
/// older save state of `which`, or the progress would roll back.
pub fn carry_battery(saves: &Path, stem: &str, which: Core, platform: Platform)
    -> std::io::Result<bool>
{
    carry_battery_for(saves, stem, which, platform, None)
}

/// As carry_battery, with the cart's ROM: a Mega Drive cart shares its
/// battery only when md_shares_sram says its save is plain battery SRAM.
pub fn carry_battery_for(saves: &Path, stem: &str, which: Core, platform: Platform,
                         rom: Option<&Path>) -> std::io::Result<bool>
{
    let header = md_header_for(platform, rom)?;
    let Some(pair) = Pair::new(saves, stem, which, platform, header.as_deref()) else {
        return Ok(false);
    };
    match pair.check()? {
        Share::Carry => pair.carry(),
        Share::Same => { pair.agree()?; Ok(false) }
        Share::Keep | Share::Conflict | Share::Nothing => Ok(false),
    }
}

/// What starting `which` would do with the other core's battery.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Share {
    /// Not a shared cart, or the other core has no save.
    Nothing,
    /// Both saves hold the same progress.
    Same,
    /// Only the other core moved on: its battery comes across.
    Carry,
    /// Only this core moved on: it keeps its own.
    Keep,
    /// Both moved on differently since they last agreed: ask the player.
    Conflict,
}

/// share_check for the app, before it starts a game.
pub fn share_check(saves: &Path, stem: &str, which: Core, platform: Platform,
                   rom: Option<&Path>) -> std::io::Result<Share>
{
    let header = md_header_for(platform, rom)?;
    match Pair::new(saves, stem, which, platform, header.as_deref()) {
        Some(pair) => pair.check(),
        None => Ok(Share::Nothing),
    }
}

/// The player's answer to a Conflict: keep this core's progress (it is
/// copied into the other core's save) or the other core's (copied into
/// this one). Whichever is replaced is kept as `.before-<core>` first.
pub fn share_resolve(saves: &Path, stem: &str, which: Core, platform: Platform,
                     rom: Option<&Path>, keep_other: bool) -> std::io::Result<()>
{
    let header = md_header_for(platform, rom)?;
    let Some(pair) = Pair::new(saves, stem, which, platform, header.as_deref()) else {
        return Ok(());
    };
    if keep_other { pair.carry().map(|_| ()) } else { pair.mirror(true).map(|_| ()) }
}

/// After `which` saved: copy its battery into the other core's save too, so
/// both stay in step (and the app can update the other core's folder).
/// Never over a save the other core changed since they last agreed: that
/// one is left alone and asked about at its next start. Returns true when
/// the other core's private save was rewritten.
pub fn share_mirror(saves: &Path, stem: &str, which: Core, platform: Platform,
                    rom: Option<&Path>) -> std::io::Result<bool>
{
    let header = md_header_for(platform, rom)?;
    match Pair::new(saves, stem, which, platform, header.as_deref()) {
        Some(pair) => pair.mirror(false),
        None => Ok(false),
    }
}

/// The other core's name for a shared cart, as its save folder is named.
pub fn other_core_text(which: Core, platform: Platform) -> Option<&'static str> {
    other_core(which, platform).map(Core::text)
}

/// The two-core system a ROM extension belongs to (not GBA: the app
/// shares mGBA/gpSP saves itself).
pub fn platform_for_extension(ext: &str) -> Option<Platform> {
    let ext = ext.trim_start_matches('.').to_ascii_lowercase();
    if ext == "gbc" { return Some(Platform::Gbc); }
    [Platform::Gb, Platform::Nes, Platform::Snes, Platform::Md].into_iter()
        .find(|p| p.extensions().iter().any(|e| e.trim_start_matches('.').eq_ignore_ascii_case(&ext)))
}

fn md_header_for(platform: Platform, rom: Option<&Path>) -> std::io::Result<Option<Vec<u8>>> {
    if platform != Platform::Md { return Ok(None); }
    match rom {
        Some(rom) => read_head(rom, 0x200).map(Some),
        None => Ok(None),
    }
}

/// One cart's saves on its two cores, and what they last agreed on.
struct Pair {
    platform: Platform,
    which: Core,
    other: Core,
    own_path: PathBuf,
    their_path: PathBuf,
    agreed_path: PathBuf,
}

impl Pair {
    fn new(saves: &Path, stem: &str, which: Core, platform: Platform,
           md_header: Option<&[u8]>) -> Option<Pair> {
        let other = other_core(which, platform)?;
        if platform == Platform::Md && !md_header.is_some_and(md_shares_sram) { return None; }
        Some(Pair {
            platform, which, other,
            own_path: saves.join(which.text()).join(format!("{stem}.srm")),
            their_path: saves.join(other.text()).join(format!("{stem}.srm")),
            // GB and GBC carts share one record: either name can reach a cart.
            agreed_path: saves.join("Shared")
                .join(if platform == Platform::Gbc { Platform::Gb.dir_name() } else { platform.dir_name() })
                .join(format!("{stem}.srm")),
        })
    }

    fn check(&self) -> std::io::Result<Share> {
        let Some(theirs) = read_nonempty(&self.their_path)? else { return Ok(Share::Nothing) };
        let Some(own) = read_nonempty(&self.own_path)? else { return Ok(Share::Carry) };
        if same_battery(self.platform, &own, &theirs) { return Ok(Share::Same); }
        Ok(match read_nonempty(&self.agreed_path)? {
            Some(agreed) => {
                let own_moved = !same_battery(self.platform, &own, &agreed);
                let they_moved = !same_battery(self.platform, &theirs, &agreed);
                match (own_moved, they_moved) {
                    (false, true) => Share::Carry,
                    (true, false) | (false, false) => Share::Keep,
                    (true, true) => Share::Conflict,
                }
            }
            // Shared before 3.0.2: the newer file date decides, once.
            None => if std::fs::metadata(&self.their_path)?.modified()?
                > std::fs::metadata(&self.own_path)?.modified()? { Share::Carry } else { Share::Keep },
        })
    }

    /// The other core's battery into this core's save.
    fn carry(&self) -> std::io::Result<bool> {
        let Some(theirs) = read_nonempty(&self.their_path)? else { return Ok(false) };
        let own = read_nonempty(&self.own_path)?;
        let carried = convert(self.platform, &theirs, own.as_deref(), self.which);
        if own.as_deref() == Some(&carried[..]) { self.agree()?; return Ok(false); }
        if let Some(own) = &own { atomic_write(&backup_path(&self.own_path, self.other), own)?; }
        std::fs::create_dir_all(self.own_path.parent().unwrap_or(Path::new(".")))?;
        atomic_write(&self.own_path, &carried)?;
        self.record(&carried)?;
        Ok(true)
    }

    /// This core's battery into the other core's save. `force`: the player
    /// chose this one over a save the other core changed.
    fn mirror(&self, force: bool) -> std::io::Result<bool> {
        let Some(own) = read_nonempty(&self.own_path)? else { return Ok(false) };
        let Some(theirs) = read_nonempty(&self.their_path)? else {
            // The other core never ran this cart: it takes the battery when
            // it first starts it (carry), shaped by its own core then.
            self.record(&own)?;
            return Ok(false);
        };
        if same_battery(self.platform, &own, &theirs) { self.record(&own)?; return Ok(false); }
        if !force {
            let untouched = match read_nonempty(&self.agreed_path)? {
                Some(agreed) => same_battery(self.platform, &theirs, &agreed),
                // Shared before 3.0.2: an older file than the one just saved.
                None => std::fs::metadata(&self.their_path)?.modified()?
                    <= std::fs::metadata(&self.own_path)?.modified()?,
            };
            if !untouched { return Ok(false); }
        }
        let mirrored = convert(self.platform, &own, Some(&theirs), self.other);
        atomic_write(&backup_path(&self.their_path, self.which), &theirs)?;
        atomic_write(&self.their_path, &mirrored)?;
        self.record(&own)?;
        Ok(true)
    }

    /// Both saves already hold the same progress: remember it.
    fn agree(&self) -> std::io::Result<()> {
        match read_nonempty(&self.own_path)? {
            Some(own) => self.record(&own),
            None => Ok(()),
        }
    }

    fn record(&self, battery: &[u8]) -> std::io::Result<()> {
        if read_nonempty(&self.agreed_path)?.as_deref() == Some(battery) { return Ok(()); }
        std::fs::create_dir_all(self.agreed_path.parent().unwrap_or(Path::new(".")))?;
        atomic_write(&self.agreed_path, battery)
    }
}

fn read_nonempty(path: &Path) -> std::io::Result<Option<Vec<u8>>> {
    match std::fs::read(path) {
        Ok(bytes) if !bytes.is_empty() => Ok(Some(bytes)),
        Ok(_) => Ok(None),
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

/// Whether two cores' files hold the same progress: the bytes both have
/// (mGBA's RTC tail aside); a Mega Drive save as far as it isn't 0xFF fill.
fn same_battery(platform: Platform, a: &[u8], b: &[u8]) -> bool {
    if platform == Platform::Md {
        let trim = |x: &[u8]| x.len() - x.iter().rev().take_while(|b| **b == 0xFF).count();
        return a[..trim(a)] == b[..trim(b)];
    }
    let common = a.len().min(b.len());
    a[..common] == b[..common]
}

/// `from`'s battery shaped as `into`'s file for `into_core`.
fn convert(platform: Platform, from: &[u8], into: Option<&[u8]>, into_core: Core) -> Vec<u8> {
    if platform == Platform::Md { return carry_md(from, into.map(<[u8]>::len), into_core); }
    // Into an existing file: at that file's size, so mGBA's RTC tail
    // neither lands in Gambatte's save nor is lost from mGBA's.
    let Some(into) = into else { return from.to_vec() };
    let common = from.len().min(into.len());
    let mut out = from[..common].to_vec();
    out.extend_from_slice(&into[common..]);
    out
}

/// Mega Drive battery SRAM sits at the same offsets in both cores' files:
/// Genesis Plus GX indexes it by address in a 64 KiB block it cuts after
/// the last byte that is not 0xFF; PicoDrive by offset from the SRAM start,
/// at the cart's real size (both from the ROM header's 0x1B4, word-aligned).
/// So the bytes carry over as they are: into PicoDrive's own file at its
/// size, the rest 0xFF as Genesis Plus GX left it; into Genesis Plus GX
/// as they are, its unwritten bytes staying 0xFF. Never the old file's tail,
/// which would bring back bytes the newer save had erased.
fn carry_md(theirs: &[u8], own_len: Option<usize>, which: Core) -> Vec<u8> {
    let mut out = theirs.to_vec();
    if which == Core::Picodrive {
        if let Some(len) = own_len { out.resize(len, 0xFF); }
    }
    out
}

/// Mega Drive saves kept in an EEPROM (Genesis Plus GX's eeprom_i2c
/// database, pinned f27655b), whose files the two cores need not lay out
/// alike: their product codes, as at 0x183 in the header.
const MD_EEPROM_CODES: [&str; 28] = [
    "T-50176", "T-50396", "T-50446", "T-50516", "T-50606", "T-12046", "T-12053",
    "MK-1215", "MK-1228", "G-5538", "PR-1993", "G-4060", "00001211", "00004076",
    "G-4524", "00054503", "T-81033", "T-081326", "T-081276", "T-81406", "T-081586",
    "T-81476", "T-81576", "T-120106", "T-120096", "T-120146", "T-120066", "T-123456",
];

/// Whether a Mega Drive cart's save is plain battery SRAM: its header
/// declares backup RAM ("RA" at 0x1B0, not the 0xE8 EEPROM mark) and its
/// product code is not one of the EEPROM games.
pub fn md_shares_sram(header: &[u8]) -> bool {
    let Some(ra) = header.get(0x1B0..0x1B3) else { return false };
    if &ra[..2] != b"RA" || ra[2] == 0xE8 { return false; }
    let product = header.get(0x180..0x18E).map(|b| String::from_utf8_lossy(b).into_owned())
        .unwrap_or_default();
    !MD_EEPROM_CODES.iter().any(|code| product.contains(code))
}

fn read_head(path: &Path, len: usize) -> std::io::Result<Vec<u8>> {
    use std::io::Read;
    let mut head = Vec::with_capacity(len);
    std::fs::File::open(path)?.take(len as u64).read_to_end(&mut head)?;
    Ok(head)
}

fn backup_path(own: &Path, other: Core) -> PathBuf {
    let mut name = own.file_name().unwrap_or_default().to_os_string();
    name.push(format!(".before-{}", other.as_str()));
    own.with_file_name(name)
}

fn atomic_write(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut name = path.file_name().unwrap_or_default().to_os_string();
    name.push(".tmp");
    let temp = path.with_file_name(name);
    let mut file = std::fs::File::create(&temp)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    std::fs::rename(&temp, path)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, SystemTime};

    fn put(root: &Path, core: Core, bytes: &[u8], age_s: u64) {
        let dir = root.join(core.text());
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("Pokemon Crystal.srm");
        std::fs::write(&path, bytes).unwrap();
        let at = SystemTime::now() - Duration::from_secs(age_s);
        std::fs::File::options().write(true).open(&path).unwrap().set_modified(at).unwrap();
    }

    fn get(root: &Path, core: Core) -> Vec<u8> {
        std::fs::read(root.join(core.text()).join("Pokemon Crystal.srm")).unwrap()
    }

    #[test]
    fn every_slot_palette_has_a_gambatte_twin() {
        for palette in slot_store::GbPalette::all() {
            assert!(gambatte_palette(palette.core_name()).is_some(), "{}", palette.core_name());
        }
        assert_eq!(gambatte_palette("SGB 3-F"), Some("SGB - 3F"));
        assert_eq!(gambatte_palette("SGB 9-Z"), None);
    }

    #[test]
    fn first_gambatte_boot_takes_the_mgba_battery() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 2, 3, 4, 0xEE, 0xEE], 60);
        assert!(carry_battery(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc).unwrap());
        assert_eq!(get(d.path(), Core::Gambatte), [1, 2, 3, 4, 0xEE, 0xEE]);
    }

    #[test]
    fn newer_gambatte_progress_returns_to_mgba_and_keeps_its_rtc_tail() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 2, 3, 4, 0xEE, 0xEE], 60);
        put(d.path(), Core::Gambatte, &[9, 9, 9, 9], 10);
        assert!(carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc).unwrap());
        assert_eq!(get(d.path(), Core::Mgba), [9, 9, 9, 9, 0xEE, 0xEE]);
        let backup = d.path().join("mGBA/Pokemon Crystal.srm.before-gambatte");
        assert_eq!(std::fs::read(backup).unwrap(), [1, 2, 3, 4, 0xEE, 0xEE]);
    }

    #[test]
    fn same_battery_or_older_one_changes_nothing() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 2, 3, 4, 0xEE], 10);
        put(d.path(), Core::Gambatte, &[7, 7, 7, 7], 60);
        // Never agreed yet (shared before 3.0.2): the older date keeps its own.
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc, None).unwrap(),
            Share::Keep);
        assert!(!carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc).unwrap());
        put(d.path(), Core::Gambatte, &[1, 2, 3, 4], 5);
        assert!(!carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc).unwrap());
        assert_eq!(get(d.path(), Core::Mgba), [1, 2, 3, 4, 0xEE]);
        assert_eq!(std::fs::read(d.path().join("Shared/GB/Pokemon Crystal.srm")).unwrap(),
            [1, 2, 3, 4, 0xEE], "the same progress is remembered as agreed");
    }

    #[test]
    fn content_decides_once_both_agreed_not_the_file_date() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 2, 3, 4, 0xEE], 100);
        put(d.path(), Core::Gambatte, &[1, 2, 3, 4], 100);
        assert!(!carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc).unwrap());
        // Gambatte moved on, but its file is OLDER (copied in from a PC).
        put(d.path(), Core::Gambatte, &[5, 5, 5, 5], 500);
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc, None).unwrap(),
            Share::Carry);
        assert!(carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gbc).unwrap());
        assert_eq!(get(d.path(), Core::Mgba), [5, 5, 5, 5, 0xEE]);
        // mGBA's own newer-dated file that didn't move on never wins back.
        put(d.path(), Core::Mgba, &[5, 5, 5, 5, 0xEE], 1);
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap(),
            Share::Same);
    }

    #[test]
    fn both_cores_moved_on_is_a_conflict_until_the_player_chooses() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 1, 1, 1, 0xEE], 100);
        put(d.path(), Core::Gambatte, &[1, 1, 1, 1], 100);
        carry_battery(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc).unwrap();
        put(d.path(), Core::Mgba, &[2, 2, 2, 2, 0xEE], 10);
        put(d.path(), Core::Gambatte, &[3, 3, 3, 3], 5);
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap(),
            Share::Conflict);
        assert!(!carry_battery(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc).unwrap(),
            "nothing is carried over a conflict");
        assert_eq!(get(d.path(), Core::Gambatte), [3, 3, 3, 3]);
        // Keep this core's (Gambatte's): it goes into mGBA's save, RTC tail kept.
        share_resolve(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None, false).unwrap();
        assert_eq!(get(d.path(), Core::Mgba), [3, 3, 3, 3, 0xEE]);
        assert_eq!(std::fs::read(d.path().join("mGBA/Pokemon Crystal.srm.before-gambatte")).unwrap(),
            [2, 2, 2, 2, 0xEE]);
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap(),
            Share::Same);
        // Or keep the other core's.
        put(d.path(), Core::Mgba, &[4, 4, 4, 4, 0xEE], 3);
        put(d.path(), Core::Gambatte, &[6, 6, 6, 6], 2);
        share_resolve(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None, true).unwrap();
        assert_eq!(get(d.path(), Core::Gambatte), [4, 4, 4, 4], "mGBA's RTC tail stays out of Gambatte's");
    }

    #[test]
    fn mirror_after_a_save_updates_the_other_core_unless_it_moved_on() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Mgba, &[1, 1, 1, 1, 0xEE], 100);
        put(d.path(), Core::Gambatte, &[1, 1, 1, 1], 100);
        carry_battery(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc).unwrap();
        put(d.path(), Core::Gambatte, &[8, 8, 8, 8], 1);
        assert!(share_mirror(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap());
        assert_eq!(get(d.path(), Core::Mgba), [8, 8, 8, 8, 0xEE]);
        // mGBA's save changed outside slot.: left alone, asked about later.
        put(d.path(), Core::Mgba, &[2, 2, 2, 2, 0xEE], 1);
        put(d.path(), Core::Gambatte, &[9, 9, 9, 9], 1);
        assert!(!share_mirror(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap());
        assert_eq!(get(d.path(), Core::Mgba), [2, 2, 2, 2, 0xEE]);
        assert_eq!(share_check(d.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap(),
            Share::Conflict);
        // Shared before 3.0.2 (no record): an older file of the other core follows.
        let f = tempfile::tempdir().unwrap();
        put(f.path(), Core::Mgba, &[1, 1, 1, 1, 0xEE], 100);
        put(f.path(), Core::Gambatte, &[2, 2, 2, 2], 1);
        assert!(share_mirror(f.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap());
        assert_eq!(get(f.path(), Core::Mgba), [2, 2, 2, 2, 0xEE]);
        // A core that never ran the cart isn't given a file it would shape differently.
        let e = tempfile::tempdir().unwrap();
        put(e.path(), Core::Gambatte, &[3; 4], 1);
        assert!(!share_mirror(e.path(), "Pokemon Crystal", Core::Gambatte, Platform::Gbc, None).unwrap());
        assert!(!e.path().join("mGBA/Pokemon Crystal.srm").exists());
    }

    fn md_header(product: &str, ra: &[u8; 3]) -> Vec<u8> {
        let mut h = vec![0x20u8; 0x200];
        h[0x100..0x104].copy_from_slice(b"SEGA");
        h[0x180..0x180 + product.len()].copy_from_slice(product.as_bytes());
        h[0x1B0..0x1B3].copy_from_slice(ra);
        h
    }

    fn md_put(root: &Path, core: Core, bytes: &[u8], age_s: u64) {
        let dir = root.join(core.text());
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("Phantasy Star IV.srm");
        std::fs::write(&path, bytes).unwrap();
        let when = SystemTime::now() - Duration::from_secs(age_s);
        std::fs::File::options().write(true).open(&path).unwrap().set_modified(when).unwrap();
    }

    #[test]
    fn mega_drive_battery_sram_carries_between_genesis_plus_gx_and_picodrive() {
        let d = tempfile::tempdir().unwrap();
        let rom = d.path().join("psiv.md");
        std::fs::write(&rom, md_header("GM MK-1307 -00", b"RA\xF8")).unwrap();
        // PicoDrive: the cart's 16 KiB; odd bytes saved, even ones 0.
        let mut pico = vec![0u8; 0x4000];
        for (i, b) in pico.iter_mut().enumerate() { if i % 2 == 1 { *b = (i / 2) as u8; } }
        md_put(d.path(), Core::Picodrive, &pico, 10);
        // Genesis Plus GX: an older save, cut after its last written byte.
        md_put(d.path(), Core::GenesisPlusGx, &[0xFF, 7, 0xFF, 7], 60);
        assert!(carry_battery_for(d.path(), "Phantasy Star IV", Core::GenesisPlusGx,
            Platform::Md, Some(&rom)).unwrap());
        assert_eq!(std::fs::read(d.path().join("Genesis Plus GX/Phantasy Star IV.srm")).unwrap(), pico,
            "the newer bytes, at the same offsets");
        // Back to PicoDrive after a shorter Genesis Plus GX save: its size,
        // the rest 0xFF, none of PicoDrive's older bytes.
        md_put(d.path(), Core::GenesisPlusGx, &[0xFF, 9, 0xFF, 9], 1);
        assert!(carry_battery_for(d.path(), "Phantasy Star IV", Core::Picodrive,
            Platform::Md, Some(&rom)).unwrap());
        let back = std::fs::read(d.path().join("PicoDrive/Phantasy Star IV.srm")).unwrap();
        assert_eq!(back.len(), 0x4000);
        assert_eq!(&back[..4], &[0xFF, 9, 0xFF, 9]);
        assert!(back[4..].iter().all(|b| *b == 0xFF));
    }

    #[test]
    fn mega_drive_eeprom_games_and_carts_without_backup_ram_keep_their_own_saves() {
        assert!(md_shares_sram(&md_header("GM MK-1307 -00", b"RA\xF8")));
        assert!(!md_shares_sram(&md_header("GM T-081326 00", b"RA\xF8")), "NBA Jam: EEPROM");
        assert!(!md_shares_sram(&md_header("GM G-4060  -00", b"RA\xF8")), "Monster World: EEPROM");
        assert!(!md_shares_sram(&md_header("GM MK-1307 -00", b"RA\xE8")), "EEPROM mark");
        assert!(!md_shares_sram(&md_header("GM MK-1307 -00", b"  \x20")), "no backup RAM");
        let d = tempfile::tempdir().unwrap();
        let rom = d.path().join("nbajam.md");
        std::fs::write(&rom, md_header("GM T-081326 00", b"RA\xF8")).unwrap();
        md_put(d.path(), Core::Picodrive, &[1, 2, 3], 1);
        assert!(!carry_battery_for(d.path(), "Phantasy Star IV", Core::GenesisPlusGx,
            Platform::Md, Some(&rom)).unwrap());
        assert!(!carry_battery(d.path(), "Phantasy Star IV", Core::GenesisPlusGx, Platform::Md).unwrap(),
            "without its ROM a Mega Drive cart never shares");
    }

    #[test]
    fn extensions_name_their_two_core_systems() {
        assert_eq!(platform_for_extension("gbc"), Some(Platform::Gbc));
        assert_eq!(platform_for_extension(".GB"), Some(Platform::Gb));
        assert_eq!(platform_for_extension("sfc"), Some(Platform::Snes));
        assert_eq!(platform_for_extension("gba"), None);
        assert_eq!(other_core_text(Core::Gambatte, Platform::Gbc), Some("mGBA"));
    }

    #[test]
    fn gba_carts_never_share_through_this_path() {
        let d = tempfile::tempdir().unwrap();
        put(d.path(), Core::Gpsp, &[5; 8], 1);
        assert!(!carry_battery(d.path(), "Pokemon Crystal", Core::Mgba, Platform::Gba).unwrap());
    }
}
