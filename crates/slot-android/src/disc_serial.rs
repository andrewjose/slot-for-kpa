//! A PlayStation disc's product code (SLUS-00594, SCES-02105...), read from
//! the BOOT line of SYSTEM.CNF in the disc's root directory, so a disc's
//! label can be found whatever its file is called. A translation or a hack
//! usually keeps the original game's code, so it gets the original's cover.
//!
//! CHD (MAME's compressed disc image, CD or DVD) through the `chd` crate, and PBP
//! (PSP eboot) from its PARAM.SFO. Bounded: a few sectors are read, never
//! the whole image.
// Only the Android JNI entry calls in; host builds run the tests alone.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use std::fs::File;
use std::io::{Read, Seek, SeekFrom};

/// Raw CD frame in a CD CHD: 2352 bytes of sector and 96 of subcode.
const FRAME: usize = 2448;
/// Mode 2 Form 1 user data: after 12 sync, 4 header and 8 subheader bytes.
const DATA: usize = 24;
const USER: usize = 2048;
/// Largest CHD hunk accepted: 16 times chdman's own 1 MiB limit, so only a
/// corrupt header (hunk_bytes is a u32: up to 4 GiB) is refused.
const MAX_HUNK: usize = 16 * 1024 * 1024;

const SYNC: [u8; 12] = [0, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0];

/// The 2048 user bytes of a 2352-byte CD frame. A raw sector starts with the
/// sync pattern: then its mode byte (15) says Mode 1 (data at 16) or Mode 2
/// (at 24). The `chd` crate's CD codecs hand back raw frames with the sync
/// ZEROED (MAME regenerates it; the crate does not), so twelve zero bytes
/// followed by a mode byte of 1 or 2 is a raw frame too (seen on real Saturn
/// and PlayStation CHDs, 2026-12-16). Anything else is a cooked frame (a CHD
/// made from an ISO or MODE1/2048 track): the user bytes are at 0.
fn cd_user_data(frame: &[u8]) -> &[u8] {
    let zeroed_sync = frame[..12].iter().all(|b| *b == 0) && matches!(frame[15], 1 | 2);
    if frame[..12] != SYNC && !zeroed_sync {
        return &frame[..USER];
    }
    let start = if frame[15] == 1 { 16 } else { DATA };
    &frame[start..start + USER]
}

/// Reads 2048-byte user data of CD sector `lba`.
trait Sectors {
    fn sector(&mut self, lba: u32) -> Option<Vec<u8>>;
}

/// How a CHD stores its sectors: CD frames (2448 bytes, raw sector plus
/// subcode, from `chdman createcd`) or DVD units (2048 bytes of user data
/// each, from `chdman createdvd`, as PS2 discs are).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Layout {
    Cd,
    Dvd,
}

impl Layout {
    /// From the header's unit and hunk sizes; None when neither fits.
    /// A 2048-byte unit is a DVD; anything else keeps the CD rule (the
    /// hunk is a whole number of 2448-byte frames). CD CHDs report 2448
    /// (v5 header; v3/v4 guessed from their CD metadata by the `chd` crate),
    /// so they never take the DVD branch. A hunk over MAX_HUNK is a corrupt
    /// header: refused before a buffer that size is allocated.
    fn from_header(unit_bytes: u32, hunk_bytes: usize) -> Option<(Self, u32)> {
        if hunk_bytes == 0 || hunk_bytes > MAX_HUNK {
            return None;
        }
        if unit_bytes as usize == USER {
            // A DVD whose hunk is not whole units is corrupt, not a CD.
            return hunk_bytes.is_multiple_of(USER).then(|| (Layout::Dvd, (hunk_bytes / USER) as u32));
        }
        if hunk_bytes.is_multiple_of(FRAME) {
            return Some((Layout::Cd, (hunk_bytes / FRAME) as u32));
        }
        None
    }

    fn unit(self) -> usize {
        match self {
            Layout::Cd => FRAME,
            Layout::Dvd => USER,
        }
    }

    /// Hunk index and byte offset in the hunk of sector `lba`.
    fn locate(self, per_hunk: u32, lba: u32) -> (u32, usize) {
        (lba / per_hunk, (lba % per_hunk) as usize * self.unit())
    }

    /// The 2048 user-data bytes of the unit at the start of `unit`.
    fn user_data(self, unit: &[u8]) -> Option<Vec<u8>> {
        match self {
            Layout::Dvd => Some(unit.get(..USER)?.to_vec()),
            Layout::Cd => {
                Some(cd_user_data(unit.get(..2352)?).to_vec())
            }
        }
    }
}

struct Chd {
    chd: chd::Chd<File>,
    layout: Layout,
    per_hunk: u32,
    cached: Option<(u32, Vec<u8>)>,
    cmp: Vec<u8>,
}

impl Chd {
    fn open(file: File) -> Option<Self> {
        let chd = chd::Chd::open(file, None).ok()?;
        let header = chd.header();
        let (layout, per_hunk) = Layout::from_header(header.unit_bytes(), header.hunk_size() as usize)?;
        Some(Self { layout, per_hunk, chd, cached: None, cmp: Vec::new() })
    }
}

impl Sectors for Chd {
    fn sector(&mut self, lba: u32) -> Option<Vec<u8>> {
        let (index, at) = self.layout.locate(self.per_hunk, lba);
        if self.cached.as_ref().map(|(i, _)| *i) != Some(index) {
            let mut out = self.chd.get_hunksized_buffer();
            let mut hunk = self.chd.hunk(index).ok()?;
            hunk.read_hunk_in(&mut self.cmp, &mut out).ok()?;
            self.cached = Some((index, out));
        }
        let (_, hunk) = self.cached.as_ref()?;
        self.layout.user_data(hunk.get(at..)?)
    }
}

fn le32(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(b.get(at..at + 4)?.try_into().ok()?))
}

/// The bytes of a file in the ISO 9660 root directory, at most `limit`.
fn root_file(disc: &mut impl Sectors, name: &str, limit: usize) -> Option<Vec<u8>> {
    let pvd = disc.sector(16)?;
    if pvd.get(1..6)? != b"CD001" || pvd[0] != 1 {
        return None;
    }
    let root = pvd.get(156..156 + 34)?;
    let (mut lba, size) = (le32(root, 2)?, le32(root, 10)? as usize);
    let mut left = size.min(64 * USER);
    while left > 0 {
        let dir = disc.sector(lba)?;
        let mut at = 0;
        while at + 33 < USER {
            let len = dir[at] as usize;
            if len == 0 {
                break;
            }
            let id_len = dir[at + 32] as usize;
            let id = dir.get(at + 33..at + 33 + id_len)?;
            let id = String::from_utf8_lossy(id).to_ascii_uppercase();
            let id = id.split(';').next().unwrap_or("");
            if id == name {
                let (start, bytes) = (le32(&dir, at + 2)?, le32(&dir, at + 10)? as usize);
                let bytes = bytes.min(limit);
                let mut out = Vec::with_capacity(bytes);
                let mut s = start;
                while out.len() < bytes {
                    let data = disc.sector(s)?;
                    let take = (bytes - out.len()).min(USER);
                    out.extend_from_slice(&data[..take]);
                    s = s.checked_add(1)?;
                }
                return Some(out);
            }
            at += len;
        }
        left = left.saturating_sub(USER);
        lba = lba.checked_add(1)?;
    }
    None
}

/// "BOOT = cdrom:\SLUS_005.94;1" -> "SLUS-00594".
pub fn serial_from_system_cnf(text: &str) -> Option<String> {
    let line = text.lines().find(|l| l.trim_start().to_ascii_uppercase().starts_with("BOOT"))?;
    let path = line.split_once('=')?.1.trim();
    let file = path.rsplit(['\\', '/', ':']).next()?.split(';').next()?.trim();
    serial_from_name(file)
}

/// SLUS_005.94, SCES_021.05, SLPS_012.34 -> SLUS-00594 ...
fn serial_from_name(file: &str) -> Option<String> {
    let flat: String = file.chars().filter(|c| c.is_ascii_alphanumeric()).collect();
    let flat = flat.to_ascii_uppercase();
    let letters: String = flat.chars().take_while(|c| c.is_ascii_alphabetic()).collect();
    let digits: String = flat[letters.len()..].chars().take_while(|c| c.is_ascii_digit()).collect();
    if letters.len() != 4 || digits.len() != 5 {
        return None;
    }
    Some(format!("{letters}-{digits}"))
}

/// A plain image of 2048-byte sectors (.iso) or raw 2352-byte ones (a
/// cue sheet's data track, .bin): which, from the size and the first sync.
struct Plain {
    file: File,
    raw: bool,
}

impl Plain {
    fn open(mut file: File) -> Option<Self> {
        let len = file.metadata().ok()?.len();
        let mut head = [0u8; 12];
        file.seek(SeekFrom::Start(0)).ok()?;
        file.read_exact(&mut head).ok()?;
        let raw = head == SYNC || (len % 2352 == 0 && len % 2048 != 0);
        Some(Self { file, raw })
    }
}

impl Sectors for Plain {
    fn sector(&mut self, lba: u32) -> Option<Vec<u8>> {
        let mut out = vec![0u8; USER];
        if self.raw {
            let mut frame = vec![0u8; 2352];
            self.file.seek(SeekFrom::Start(u64::from(lba) * 2352)).ok()?;
            self.file.read_exact(&mut frame).ok()?;
            out.copy_from_slice(cd_user_data(&frame));
        } else {
            self.file.seek(SeekFrom::Start(u64::from(lba) * USER as u64)).ok()?;
            self.file.read_exact(&mut out).ok()?;
        }
        Some(out)
    }
}

/// An .iso's or a cue sheet's first .bin's PlayStation product code.
pub fn plain_serial(file: File) -> Option<String> {
    let mut disc = Plain::open(file)?;
    let cnf = root_file(&mut disc, "SYSTEM.CNF", 4096)?;
    serial_from_system_cnf(&String::from_utf8_lossy(&cnf))
}

/// A CHD's PlayStation product code.
pub fn chd_serial(file: File) -> Option<String> {
    let mut disc = Chd::open(file)?;
    let cnf = root_file(&mut disc, "SYSTEM.CNF", 4096)?;
    serial_from_system_cnf(&String::from_utf8_lossy(&cnf))
}

/// A PBP's product code: DISC_ID in its PARAM.SFO ("SLUS00594").
pub fn pbp_serial(mut file: File) -> Option<String> {
    let mut head = [0u8; 40];
    file.seek(SeekFrom::Start(0)).ok()?;
    file.read_exact(&mut head).ok()?;
    if &head[0..4] != b"\0PBP" {
        return None;
    }
    let (sfo_at, next) = (le32(&head, 8)? as u64, le32(&head, 12)? as u64);
    let len = next.checked_sub(sfo_at)?.min(64 * 1024) as usize;
    let mut sfo = vec![0u8; len];
    file.seek(SeekFrom::Start(sfo_at)).ok()?;
    file.read_exact(&mut sfo).ok()?;
    sfo_value(&sfo, "DISC_ID").and_then(|v| serial_from_name(&v))
}

fn sfo_value(sfo: &[u8], want: &str) -> Option<String> {
    if sfo.get(0..4)? != b"\0PSF" {
        return None;
    }
    let keys = le32(sfo, 8)? as usize;
    let data = le32(sfo, 12)? as usize;
    let count = le32(sfo, 16)? as usize;
    for i in 0..count.min(256) {
        let e = 20 + i * 16;
        let key_at = keys + u16::from_le_bytes(sfo.get(e..e + 2)?.try_into().ok()?) as usize;
        let key_end = key_at + sfo.get(key_at..)?.iter().position(|b| *b == 0)?;
        if &sfo[key_at..key_end] != want.as_bytes() {
            continue;
        }
        let len = le32(sfo, e + 4)? as usize;
        let at = data + le32(sfo, e + 12)? as usize;
        let raw = sfo.get(at..at + len)?;
        let text: String = raw.iter().take_while(|b| **b != 0).map(|b| *b as char).collect();
        return Some(text);
    }
    None
}

/// The disc's product code, by the image's extension; None when unknown.
pub fn serial(file: File, ext: &str) -> Option<String> {
    match ext.to_ascii_lowercase().as_str() {
        "chd" => chd_serial(file),
        "pbp" => pbp_serial(file),
        "iso" | "bin" => plain_serial(file),
        _ => None,
    }
}

/// J, U or E from a product code's four-letter prefix (PlayStation, PS2 and
/// PSP codes); None for a prefix with no regional shell (Korea, Asia...).
fn region_of_serial(serial: &str) -> Option<&'static str> {
    match serial.get(..4)?.to_ascii_uppercase().as_str() {
        "SLPS" | "SLPM" | "SCPS" | "SCPM" | "SIPS" | "SLPN" | "PAPX" | "PBPX" | "PCPX" | "SCAJ"
        | "ULJM" | "ULJS" | "UCJS" | "NPJH" | "NPJG" => Some("J"),
        "SLUS" | "SCUS" | "ULUS" | "UCUS" | "NPUH" | "NPUG" => Some("U"),
        "SLES" | "SCES" | "SCED" | "ULES" | "UCES" | "NPEH" | "NPEG" => Some("E"),
        _ => None,
    }
}

/// A Saturn disc's region from the 16 area-code letters of its IP.BIN header
/// (sector 0, "SEGA SEGASATURN " then the area codes at 0x40): J and T (Asia
/// NTSC) alone is Japanese; a U is American; else an E is European.
fn saturn_area(user: &[u8]) -> Option<&'static str> {
    if user.get(..16)? != b"SEGA SEGASATURN " {
        return None;
    }
    let codes = user.get(0x40..0x50)?;
    let has = |c: u8| codes.contains(&c);
    if has(b'U') {
        Some("U")
    } else if has(b'E') {
        Some("E")
    } else if has(b'J') || has(b'T') {
        Some("J")
    } else {
        None
    }
}

/// A PSP disc image's code from UMD_DATA.BIN ("ULJM-05238|0000|...").
fn psp_disc_serial(disc: &mut impl Sectors) -> Option<String> {
    let bin = root_file(disc, "UMD_DATA.BIN", 64)?;
    serial_from_name(String::from_utf8_lossy(&bin).split('|').next()?.trim())
}

/// The disc's or cart image's region: "J", "U" or "E", read from the image
/// itself; None when it has none or isn't known. `system` is the Kotlin
/// platform ("SATURN", "PSX", "PS2", "PSP"); Dreamcast and TurboGrafx-CD
/// have no regional shell here.
pub fn region(file: File, ext: &str, system: &str) -> Option<&'static str> {
    let ext = ext.to_ascii_lowercase();
    match system.to_ascii_uppercase().as_str() {
        "SATURN" => {
            let user = match ext.as_str() {
                "chd" => Chd::open(file)?.sector(0)?,
                "iso" | "bin" => Plain::open(file)?.sector(0)?,
                _ => return None,
            };
            saturn_area(&user)
        }
        "PSX" | "PS2" => region_of_serial(&serial(file, &ext)?),
        "PSP" => {
            let code = match ext.as_str() {
                "pbp" => pbp_serial(file),
                "chd" => psp_disc_serial(&mut Chd::open(file)?),
                "iso" => psp_disc_serial(&mut Plain::open(file)?),
                _ => None,
            }?;
            region_of_serial(&code)
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A tiny ISO 9660 image: PVD at 16, root directory at 20 holding
    /// SYSTEM.CNF at 21, as 2048-byte sectors or raw Mode 2 frames.
    fn tiny_disc(raw: bool) -> Vec<u8> {
        let mut user = vec![vec![0u8; USER]; 22];
        user[16][0] = 1;
        user[16][1..6].copy_from_slice(b"CD001");
        let cnf = b"BOOT = cdrom:\\SLUS_005.94;1\r\n";
        let mut rec = vec![0u8; 34 + 13];
        rec[0] = rec.len() as u8;
        rec[2..6].copy_from_slice(&21u32.to_le_bytes());
        rec[10..14].copy_from_slice(&(cnf.len() as u32).to_le_bytes());
        rec[32] = 12;
        rec[33..45].copy_from_slice(b"SYSTEM.CNF;1");
        let mut root = vec![0u8; 34];
        root[2..6].copy_from_slice(&20u32.to_le_bytes());
        root[10..14].copy_from_slice(&(USER as u32).to_le_bytes());
        user[16][156..190].copy_from_slice(&root);
        user[20][..rec.len()].copy_from_slice(&rec);
        user[21][..cnf.len()].copy_from_slice(cnf);
        if !raw { return user.concat(); }
        user.iter().flat_map(|u| {
            let mut f = vec![0u8; 2352];
            f[..12].copy_from_slice(&[0, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0]);
            f[15] = 2;
            f[DATA..DATA + USER].copy_from_slice(u);
            f
        }).collect()
    }

    #[test]
    fn iso_and_bin_images_give_their_product_code() {
        for (raw, ext) in [(false, "iso"), (true, "bin")] {
            let mut tmp = tempfile::tempfile().unwrap();
            std::io::Write::write_all(&mut tmp, &tiny_disc(raw)).unwrap();
            assert_eq!(serial(tmp, ext).as_deref(), Some("SLUS-00594"), "{ext}");
        }
    }

    #[test]
    fn boot_lines() {
        assert_eq!(serial_from_system_cnf("BOOT = cdrom:\\SLUS_005.94;1\r\nTCB = 4\r\n").as_deref(),
            Some("SLUS-00594"));
        assert_eq!(serial_from_system_cnf("BOOT=cdrom:\\SCES_021.05;1").as_deref(), Some("SCES-02105"));
        assert_eq!(serial_from_system_cnf("BOOT = cdrom:PSX.EXE;1"), None);
        assert_eq!(serial_from_name("SLUS00594").as_deref(), Some("SLUS-00594"));
    }

    #[test]
    fn ps2_boot2_lines() {
        let cases = [
            ("BOOT2 = cdrom0:\\SLUS_200.01;1\r\nVER = 1.00\r\nVMODE = NTSC\r\n", "SLUS-20001"),
            ("BOOT2 = cdrom0:\\SLES_523.37;1\nVER = 1.00\nVMODE = PAL\n", "SLES-52337"),
            ("BOOT2 = cdrom0:\\SLPM_657.38;1\r\nVER = 1.01\r\nVMODE = NTSC", "SLPM-65738"),
            ("BOOT2 = cdrom:\\SLUS_209.17;1\r\nVER = 1.00\r\n", "SLUS-20917"),
            ("BOOT2=cdrom0:\\SCPS_150.12;1", "SCPS-15012"),
        ];
        for (text, want) in cases {
            assert_eq!(serial_from_system_cnf(text).as_deref(), Some(want), "{text}");
        }
        assert_eq!(serial_from_system_cnf("BOOT2 = cdrom0:\\PSX.EXE;1\r\nVER = 1.00\r\n"), None);
        assert_eq!(serial_from_system_cnf("VER = 1.00\r\nVMODE = NTSC\r\n"), None);
    }

    #[test]
    fn chd_layouts_from_the_header() {
        // chdman createcd: 2448-byte units, 8 frames per hunk.
        assert_eq!(Layout::from_header(2448, 8 * 2448), Some((Layout::Cd, 8)));
        // chdman createdvd: 2048-byte units, hunks of 2 KiB multiples (default 16 units).
        assert_eq!(Layout::from_header(2048, 16 * 2048), Some((Layout::Dvd, 16)));
        // A DVD hunk that is also a multiple of 2448 is still a DVD.
        assert_eq!(Layout::from_header(2048, 153 * 2048), Some((Layout::Dvd, 153)));
        // Old rule kept: any other unit size with a whole number of frames is CD.
        assert_eq!(Layout::from_header(1, 4 * 2448), Some((Layout::Cd, 4)));
        assert_eq!(Layout::from_header(2048, 0), None);
        assert_eq!(Layout::from_header(512, 4096), None);
        // CD CHDs report 2448-byte units, so a hunk that is a multiple of both
        // (2448 * 128 = 313344 = 153 * 2048) stays CD, as before.
        assert_eq!(Layout::from_header(2448, 128 * 2448), Some((Layout::Cd, 128)));
        assert_eq!(Layout::from_header(2448, 19584), Some((Layout::Cd, 8)));
        // A 2048-byte unit with a hunk that is not whole units is corrupt, even
        // when the hunk happens to be whole CD frames.
        assert_eq!(Layout::from_header(2048, 2448), None);
        // Corrupt headers with huge hunks are refused before any allocation.
        assert_eq!(Layout::from_header(2448, 2448 * 8 * 1024), None);
        assert_eq!(Layout::from_header(2048, 2048 * 8192), Some((Layout::Dvd, 8192)));
        assert_eq!(Layout::from_header(2048, 2048 * 8193), None);
        assert_eq!(Layout::from_header(2448, u32::MAX as usize), None);
    }

    #[test]
    fn chd_sector_arithmetic() {
        assert_eq!(Layout::Dvd.locate(16, 0), (0, 0));
        assert_eq!(Layout::Dvd.locate(16, 16), (1, 0));
        assert_eq!(Layout::Dvd.locate(16, 35), (2, 3 * 2048));
        assert_eq!(Layout::Cd.locate(8, 17), (2, 2448));
        let mut dvd = vec![0u8; 2048 * 2];
        dvd[..2048].fill(7);
        dvd[2048..].fill(9);
        assert_eq!(Layout::Dvd.user_data(&dvd), Some(vec![7u8; 2048]));
        assert_eq!(Layout::Dvd.user_data(&dvd[2048..]), Some(vec![9u8; 2048]));
        assert_eq!(Layout::Dvd.user_data(&dvd[1..2048]), None);
        // CD: Mode 2 data at 24, Mode 1 at 16, subcode ignored.
        let mut frame = vec![0u8; FRAME];
        frame[..12].copy_from_slice(&SYNC);
        frame[15] = 2;
        frame[24..24 + USER].fill(5);
        assert_eq!(Layout::Cd.user_data(&frame), Some(vec![5u8; USER]));
        frame[15] = 1;
        frame[16..16 + USER].fill(6);
        assert_eq!(Layout::Cd.user_data(&frame), Some(vec![6u8; USER]));
    }

    #[test]
    fn chd_crate_frames_with_zeroed_sync_are_raw() {
        // What the chd crate returns for real Saturn/PS1 CHDs: sync all
        // zero, then the MSF header and the mode byte (RSG_EX_SAT.chd).
        let mut mode1 = vec![0u8; 2352];
        mode1[12..16].copy_from_slice(&[0, 2, 0, 1]);
        mode1[16..32].copy_from_slice(b"SEGA SEGASATURN ");
        assert_eq!(&cd_user_data(&mode1)[..16], b"SEGA SEGASATURN ");
        let mut mode2 = vec![0u8; 2352];
        mode2[12..16].copy_from_slice(&[0, 2, 0x16, 2]);
        mode2[24..30].copy_from_slice(b"\x01CD001");
        assert_eq!(&cd_user_data(&mode2)[..6], b"\x01CD001");
        // A cooked frame starting with data is still read at 0.
        let mut cooked = vec![0u8; 2352];
        cooked[..16].copy_from_slice(b"SEGA SEGASATURN ");
        assert_eq!(&cd_user_data(&cooked)[..16], b"SEGA SEGASATURN ");
    }

    #[test]
    fn cooked_cd_frames_keep_user_data_at_zero() {
        // A CD CHD made from an ISO / MODE1/2048 cue: no sync, data at 0,
        // and byte 15 is data (1 here, which must not read as a Mode 1 flag).
        let mut frame = vec![0u8; FRAME];
        frame[..USER].fill(7);
        frame[15] = 1;
        assert_eq!(Layout::Cd.user_data(&frame), Some(frame[..USER].to_vec()));
        frame[15] = 2;
        assert_eq!(Layout::Cd.user_data(&frame), Some(frame[..USER].to_vec()));
        // And a plain 2352-byte-unit image without sync.
        let tmp = temp(&frame[..2352].repeat(2));
        let mut plain = Plain::open(tmp).unwrap();
        assert_eq!(plain.sector(1), Some(frame[..USER].to_vec()));
    }

    /// A Saturn IP.BIN sector: signature plus area codes.
    fn saturn_ip(areas: &str) -> Vec<u8> {
        let mut ip = vec![0u8; USER];
        ip[..16].copy_from_slice(b"SEGA SEGASATURN ");
        let mut codes = [b' '; 16];
        codes[..areas.len()].copy_from_slice(areas.as_bytes());
        ip[0x40..0x50].copy_from_slice(&codes);
        ip
    }

    /// Saturn sectors as a 2048-byte ISO or raw Mode 1 frames (byte 15 = 1).
    fn saturn_disc(areas: &str, raw: bool) -> Vec<u8> {
        let mut sectors = vec![saturn_ip(areas), vec![0u8; USER], vec![0u8; USER]];
        if !raw { return sectors.concat(); }
        sectors.iter_mut().flat_map(|u| {
            let mut f = vec![0u8; 2352];
            f[..12].copy_from_slice(&[0, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0]);
            f[15] = 1;
            f[16..16 + USER].copy_from_slice(u);
            f
        }).collect()
    }

    fn temp(bytes: &[u8]) -> File {
        let mut tmp = tempfile::tempfile().unwrap();
        std::io::Write::write_all(&mut tmp, bytes).unwrap();
        tmp
    }

    #[test]
    fn saturn_region_from_iso_and_mode1_bin() {
        for (areas, want) in [("J", Some("J")), ("JT", Some("J")), ("T", Some("J")), ("U", Some("U")),
            ("JTUBKAEL", Some("U")), ("E", Some("E")), ("JE", Some("E")), ("BKAL", None), ("", None)] {
            for (raw, ext) in [(false, "iso"), (true, "bin")] {
                assert_eq!(region(temp(&saturn_disc(areas, raw)), ext, "SATURN"), want, "{areas} {ext}");
            }
        }
        // Not a Saturn disc, and a system with no regional shell.
        assert_eq!(region(temp(&tiny_disc(false)), "iso", "SATURN"), None);
        assert_eq!(region(temp(&saturn_disc("J", false)), "iso", "DREAMCAST"), None);
        assert_eq!(region(temp(&saturn_disc("J", false)), "iso", "TGCD"), None);
    }

    #[test]
    fn ps1_regions_keep_mode2_sectors() {
        for raw in [false, true] {
            // tiny_disc boots SLUS_005.94 from Mode 2 frames when raw.
            assert_eq!(region(temp(&tiny_disc(raw)), if raw { "bin" } else { "iso" }, "PSX"), Some("U"));
            assert_eq!(region(temp(&tiny_disc(raw)), if raw { "bin" } else { "iso" }, "PS2"), Some("U"));
        }
    }

    #[test]
    fn serial_prefixes_map_to_regions() {
        for (code, want) in [("SLPS-01234", Some("J")), ("SLPM-65738", Some("J")), ("SCPS-15012", Some("J")),
            ("SCPM-12345", Some("J")), ("SIPS-12345", Some("J")), ("SLPN-12345", Some("J")),
            ("PAPX-12345", Some("J")), ("PBPX-95001", Some("J")), ("PCPX-96001", Some("J")), ("SCAJ-12345", Some("J")), ("SLUS-00594", Some("U")),
            ("SCUS-94900", Some("U")), ("SLES-02105", Some("E")), ("SCES-02105", Some("E")),
            ("SCED-12345", Some("E")), ("SLKA-12345", None), ("SCKA-12345", None),
            ("ULJM-05238", Some("J")), ("ULJS-00001", Some("J")), ("UCJS-10001", Some("J")),
            ("NPJH-50123", Some("J")), ("NPJG-00001", Some("J")), ("ULUS-10001", Some("U")),
            ("UCUS-98601", Some("U")), ("NPUH-10001", Some("U")), ("NPUG-80001", Some("U")),
            ("ULES-00001", Some("E")), ("UCES-00001", Some("E")), ("NPEH-00001", Some("E")),
            ("NPEG-00001", Some("E")), ("ULKS-00001", None)] {
            assert_eq!(region_of_serial(code), want, "{code}");
        }
    }

    /// A PBP holding only a PARAM.SFO with DISC_ID.
    fn pbp_with_disc_id(id: &str) -> Vec<u8> {
        let key = b"DISC_ID\0";
        let mut data = id.as_bytes().to_vec();
        data.push(0);
        let keys_at = 20 + 16;
        let data_at = keys_at + key.len();
        let mut sfo = Vec::new();
        sfo.extend_from_slice(b"\0PSF");
        sfo.extend_from_slice(&[1, 1, 0, 0]);
        sfo.extend_from_slice(&(keys_at as u32).to_le_bytes());
        sfo.extend_from_slice(&(data_at as u32).to_le_bytes());
        sfo.extend_from_slice(&1u32.to_le_bytes());
        sfo.extend_from_slice(&0u16.to_le_bytes()); // key offset
        sfo.extend_from_slice(&[4, 2]); // fmt, pad
        sfo.extend_from_slice(&(data.len() as u32).to_le_bytes());
        sfo.extend_from_slice(&(data.len() as u32).to_le_bytes());
        sfo.extend_from_slice(&0u32.to_le_bytes()); // data offset
        sfo.extend_from_slice(key);
        sfo.extend_from_slice(&data);
        let mut pbp = vec![0u8; 40];
        pbp[0..4].copy_from_slice(b"\0PBP");
        pbp[8..12].copy_from_slice(&40u32.to_le_bytes());
        pbp[12..16].copy_from_slice(&(40 + sfo.len() as u32).to_le_bytes());
        pbp.extend_from_slice(&sfo);
        pbp
    }

    #[test]
    fn psp_regions_from_pbp_and_iso() {
        assert_eq!(region(temp(&pbp_with_disc_id("ULJM05238")), "pbp", "PSP"), Some("J"));
        assert_eq!(region(temp(&pbp_with_disc_id("UCUS98601")), "pbp", "PSP"), Some("U"));
        assert_eq!(region(temp(&pbp_with_disc_id("NPEH00001")), "pbp", "PSP"), Some("E"));
        // A UMD ISO: UMD_DATA.BIN in the root.
        let iso = umd_iso(b"ULES-01234|0000|0001|G\r\n");
        assert_eq!(region(temp(&iso), "iso", "PSP"), Some("E"));
        assert_eq!(region(temp(&umd_iso(b"ULJM-05238|0000|0001|G")), "iso", "PSP"), Some("J"));
    }

    fn umd_iso(content: &[u8]) -> Vec<u8> {
        let mut disc = tiny_disc(false);
        // Rename the root record from SYSTEM.CNF to UMD_DATA.BIN.
        let at = 20 * USER;
        disc[at + 32] = 12;
        disc[at + 33..at + 45].copy_from_slice(b"UMD_DATA.BIN");
        disc[at + 10..at + 14].copy_from_slice(&(content.len() as u32).to_le_bytes());
        let d = 21 * USER;
        disc[d..d + USER].fill(0);
        disc[d..d + content.len()].copy_from_slice(content);
        disc
    }

    /// SLOT_TEST_CHD=<file.chd> cargo test -p slot-android disc_serial -- --ignored
    #[test]
    #[ignore]
    fn a_real_chd() {
        let Ok(path) = std::env::var("SLOT_TEST_CHD") else { return };
        for p in path.split('|') {
            println!("{p}: {:?}", chd_serial(File::open(p).unwrap()));
            println!("  region SATURN: {:?} PSX: {:?}", region(File::open(p).unwrap(), "chd", "SATURN"), region(File::open(p).unwrap(), "chd", "PSX"));
        }
    }
}

/// DiscId.serialFromFd(fd, ext): the product code of the disc open at `fd`
/// (the caller keeps and closes it; a duplicate is read), "" when unknown.
#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_fyi_slot_konkr_DiscId_serialFromFd(
    mut env: jni::JNIEnv<'_>,
    _this: jni::objects::JObject<'_>,
    fd: jni::sys::jint,
    ext: jni::objects::JString<'_>,
) -> jni::sys::jstring {
    use std::os::fd::FromRawFd;
    let ext: String = env.get_string(&ext).map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    // SAFETY: dup() gives this function its own descriptor, closed with the File.
    let own = unsafe { libc::dup(fd) };
    let found = if own < 0 { None } else {
        let file = unsafe { File::from_raw_fd(own) };
        std::panic::catch_unwind(move || serial(file, &ext)).ok().flatten()
    };
    env.new_string(found.unwrap_or_default()).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

/// DiscId.regionFromFd(fd, ext, system): "J", "U" or "E" for the disc open at
/// `fd`, "" when unknown (the caller keeps and closes it; a duplicate is read).
#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_fyi_slot_konkr_DiscId_regionFromFd(
    mut env: jni::JNIEnv<'_>,
    _this: jni::objects::JObject<'_>,
    fd: jni::sys::jint,
    ext: jni::objects::JString<'_>,
    system: jni::objects::JString<'_>,
) -> jni::sys::jstring {
    use std::os::fd::FromRawFd;
    let ext: String = env.get_string(&ext).map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    let system: String = env.get_string(&system).map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    // SAFETY: dup() gives this function its own descriptor, closed with the File.
    let own = unsafe { libc::dup(fd) };
    let found = if own < 0 { None } else {
        let file = unsafe { File::from_raw_fd(own) };
        std::panic::catch_unwind(move || region(file, &ext, &system)).ok().flatten()
    };
    env.new_string(found.unwrap_or_default()).map_or(std::ptr::null_mut(), |s| s.into_raw())
}
