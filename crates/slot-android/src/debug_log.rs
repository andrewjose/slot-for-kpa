//! Debug Log: slot.'s diagnostics in a file Andrew can read without adb.
//!
//! Every line that went only to logcat (tag SlotKONKR, `game::log_launch_timing`)
//! and every error detail behind a short on-screen message
//! (`runtime::set_error_message`) is also appended to `slot-log.txt`, as
//! `YYYY-MM-DD HH:MM:SS.mmm LEVEL tag message` (local time). Kotlin adds its
//! own lines through JNI (`nativeLog`). The file is capped: past [`CAP`] bytes
//! it becomes `slot-log.1.txt` (the one before is dropped) and a new one
//! starts, so the two never hold more than about 1 MiB.
//!
//! Best effort, never in the way: callers only format a line and `try_send`
//! it to a writer thread through a bounded channel (a full channel drops the
//! line), so the GL / emulation thread never waits on storage. The writer
//! buffers and flushes on an error line, on [`flush`] (Android pause) and
//! every two seconds. Lines logged before Android names the folder
//! ([`set_dir`]) wait in memory (at most [`EARLY_LINES`]).
//!
//! Privacy: callers log basenames, never content:// URIs ([`redact`] strips
//! any that slip through).
use std::fs::{File, OpenOptions};
use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, RecvTimeoutError, SyncSender};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

pub const FILE: &str = "slot-log.txt";
pub const OLD: &str = "slot-log.1.txt";
/// The current file's size limit before it rotates.
pub const CAP: u64 = 512 * 1024;
/// Lines kept in memory until the folder is known.
const EARLY_LINES: usize = 512;
/// Lines waiting for the writer; past this a line is dropped, never waited on.
const QUEUE: usize = 2048;
/// Longest message kept (a runaway report is cut).
const MAX_MESSAGE: usize = 4096;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level { Debug, Info, Warn, Error }

impl Level {
    pub fn text(self) -> &'static str {
        match self { Level::Debug => "DEBUG", Level::Info => "INFO",
            Level::Warn => "WARN", Level::Error => "ERROR" }
    }
    /// android.util.Log priorities (2 VERBOSE .. 6 ERROR, 7 ASSERT).
    pub fn from_android(priority: i32) -> Level {
        match priority { ..=3 => Level::Debug, 4 => Level::Info, 5 => Level::Warn, _ => Level::Error }
    }
}

/// Settings > Interface > Debug Log (on by default).
static ENABLED: AtomicBool = AtomicBool::new(true);

pub fn set_enabled(on: bool) { ENABLED.store(on, Ordering::Release); }
pub fn enabled() -> bool { ENABLED.load(Ordering::Acquire) }

enum Msg {
    Line { text: String, flush: bool },
    Dir(PathBuf),
    Flush,
    /// Flush, then answer.
    Sync(SyncSender<()>),
    Clear,
}

static SENDER: OnceLock<Mutex<SyncSender<Msg>>> = OnceLock::new();

fn sender() -> Option<SyncSender<Msg>> {
    let lock = SENDER.get_or_init(|| {
        let (tx, rx) = sync_channel(QUEUE);
        let _ = std::thread::Builder::new().name("slot-debug-log".into())
            .spawn(move || writer(rx));
        Mutex::new(tx)
    });
    // try_lock: a contended sender clone is skipped rather than waited on.
    lock.try_lock().ok().map(|tx| tx.clone())
}

fn send(msg: Msg) { if let Some(tx) = sender() { let _ = tx.try_send(msg); } }

/// One line, at `level`, under `tag`.
pub fn log(level: Level, tag: &str, message: &str) {
    if !enabled() { return; }
    let text = format_line(&local_stamp(), level, tag, message);
    send(Msg::Line { text, flush: level == Level::Error });
}

/// The folder the log lives in (created if missing). Lines logged before
/// go there first.
pub fn set_dir(dir: &Path) { send(Msg::Dir(dir.to_path_buf())); }

/// Write out what is buffered (Android pause, before a share).
pub fn flush() { send(Msg::Flush); }

/// flush(), waiting up to `limit` for it: for a process about to stop.
pub fn flush_wait(limit: Duration) {
    let (done, wait) = sync_channel(1);
    let Some(tx) = sender() else { return };
    if tx.try_send(Msg::Sync(done)).is_ok() { let _ = wait.recv_timeout(limit); }
}

/// Settings > Interface > Clear Log: both files emptied.
pub fn clear() { send(Msg::Clear); }

/// `YYYY-MM-DD HH:MM:SS.mmm LEVEL tag message`, one line: newlines in the
/// message become " | ", content:// URIs are cut to their last part.
pub fn format_line(stamp: &str, level: Level, tag: &str, message: &str) -> String {
    let mut body = redact(message).replace("\r\n", " | ").replace(['\n', '\r'], " | ");
    if body.len() > MAX_MESSAGE {
        let mut cut = MAX_MESSAGE;
        while !body.is_char_boundary(cut) { cut -= 1; }
        body.truncate(cut);
        body.push_str(" [cut]");
    }
    let tag = if tag.is_empty() { "slot" } else { tag };
    format!("{stamp} {} {tag} {body}\n", level.text())
}

/// A content:// URI says which account and folder a file is in: keep only
/// its file name (the part after the last '/' or "%2F").
pub fn redact(message: &str) -> String {
    if !message.contains("content://") { return message.to_owned(); }
    let mut out = String::with_capacity(message.len());
    let mut rest = message;
    while let Some(at) = rest.find("content://") {
        out.push_str(&rest[..at]);
        let uri = &rest[at..];
        let end = uri.find(|c: char| c.is_whitespace() || matches!(c, ')' | ',' | ';' | '"' | '\''))
            .unwrap_or(uri.len());
        let whole = &uri[..end];
        let last = whole.rsplit('/').next().unwrap_or("");
        let last = last.rsplit("%2F").next().unwrap_or(last);
        let last = last.rsplit("%3A").next().unwrap_or(last);
        out.push_str("<uri>/");
        out.push_str(last);
        rest = &uri[end..];
    }
    out.push_str(rest);
    out
}

/// Local wall-clock time with milliseconds.
pub fn local_stamp() -> String {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default();
    let secs = now.as_secs() as libc::time_t;
    let ms = now.subsec_millis();
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    if unsafe { libc::localtime_r(&secs, &mut tm) }.is_null() {
        return utc_stamp(now.as_secs() as i64, ms);
    }
    format!("{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{ms:03}", tm.tm_year + 1900, tm.tm_mon + 1,
        tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec)
}

/// The same format in UTC (used when the local time can't be had).
pub fn utc_stamp(secs: i64, ms: u32) -> String {
    let (y, m, d) = slot_store::civil_from_days(secs.div_euclid(86_400));
    let rem = secs.rem_euclid(86_400);
    format!("{y:04}-{m:02}-{d:02} {:02}:{:02}:{:02}.{ms:03}", rem / 3600, rem / 60 % 60, rem % 60)
}

/// The two files in a folder: appends with a size cap and one rotated copy.
pub struct Ring {
    dir: PathBuf,
    cap: u64,
    file: Option<BufWriter<File>>,
    size: u64,
}

impl Ring {
    pub fn new(dir: &Path, cap: u64) -> Ring {
        Ring { dir: dir.to_path_buf(), cap, file: None, size: 0 }
    }

    pub fn current(&self) -> PathBuf { self.dir.join(FILE) }
    pub fn old(&self) -> PathBuf { self.dir.join(OLD) }

    fn open(&mut self) -> std::io::Result<&mut BufWriter<File>> {
        if self.file.is_none() {
            std::fs::create_dir_all(&self.dir)?;
            let file = OpenOptions::new().create(true).append(true).open(self.current())?;
            self.size = file.metadata().map(|m| m.len()).unwrap_or(0);
            self.file = Some(BufWriter::with_capacity(16 * 1024, file));
        }
        Ok(self.file.as_mut().expect("opened above"))
    }

    /// Append one line; past the cap the file becomes the old one first.
    pub fn append(&mut self, line: &str) -> std::io::Result<()> {
        self.open()?;
        if self.size > 0 && self.size + line.len() as u64 > self.cap {
            self.rotate()?;
            self.open()?;
        }
        let file = self.file.as_mut().expect("opened above");
        file.write_all(line.as_bytes())?;
        self.size += line.len() as u64;
        Ok(())
    }

    fn rotate(&mut self) -> std::io::Result<()> {
        if let Some(mut file) = self.file.take() { let _ = file.flush(); }
        let _ = std::fs::remove_file(self.old());
        std::fs::rename(self.current(), self.old())?;
        self.size = 0;
        Ok(())
    }

    pub fn flush(&mut self) -> std::io::Result<()> {
        match self.file.as_mut() { Some(file) => file.flush(), None => Ok(()) }
    }

    pub fn clear(&mut self) -> std::io::Result<()> {
        self.file = None;
        self.size = 0;
        for path in [self.current(), self.old()] {
            match std::fs::remove_file(path) {
                Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e),
                _ => {}
            }
        }
        Ok(())
    }
}

fn writer(rx: Receiver<Msg>) {
    let mut ring: Option<Ring> = None;
    let mut early: Vec<String> = Vec::new();
    let mut dirty = false;
    loop {
        let msg = match rx.recv_timeout(Duration::from_secs(2)) {
            Ok(msg) => msg,
            Err(RecvTimeoutError::Timeout) => {
                if dirty { if let Some(r) = ring.as_mut() { let _ = r.flush(); } dirty = false; }
                continue;
            }
            Err(RecvTimeoutError::Disconnected) => break,
        };
        match msg {
            Msg::Line { text, flush } => match ring.as_mut() {
                Some(r) => {
                    if r.append(&text).is_ok() { dirty = true; }
                    if flush { let _ = r.flush(); dirty = false; }
                }
                None => if early.len() < EARLY_LINES { early.push(text) },
            },
            Msg::Dir(dir) => {
                if let Some(mut old) = ring.take() { let _ = old.flush(); }
                let mut r = Ring::new(&dir, CAP);
                for line in early.drain(..) { let _ = r.append(&line); }
                let _ = r.flush();
                ring = Some(r);
            }
            Msg::Flush => if let Some(r) = ring.as_mut() { let _ = r.flush(); dirty = false; },
            Msg::Sync(done) => {
                if let Some(r) = ring.as_mut() { let _ = r.flush(); }
                dirty = false;
                let _ = done.send(());
            }
            Msg::Clear => if let Some(r) = ring.as_mut() { let _ = r.clear(); dirty = false; },
        }
    }
}

/// The session header's BIOS line: names and sizes in the cores' BIOS
/// folder, sorted (names only, never contents).
pub fn bios_listing(bios: &Path) -> String {
    let mut files: Vec<String> = std::fs::read_dir(bios).map(|rd| rd.flatten()
        .filter_map(|e| {
            let name = e.file_name().to_string_lossy().into_owned();
            if name.starts_with('.') { return None; }
            let len = e.metadata().ok()?.len();
            Some(format!("{name} ({len} B)"))
        }).collect()).unwrap_or_default();
    files.sort();
    if files.is_empty() { "none".into() } else { files.join(", ") }
}

/// The lines that open a session: what slot. runs on and with.
pub fn session_header(version: &str, model: &str, api: i32, bios: &Path) -> Vec<String> {
    vec![
        "==== slot. session start ====".to_owned(),
        format!("slot. {version} on {model} (Android API {api})"),
        format!("BIOS folder: {}", bios_listing(bios)),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("slot-debug-log-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn a_line_has_stamp_level_tag_and_one_line_message() {
        let line = format_line("2026-12-08 13:04:05.007", Level::Error, "SlotKONKR",
            "Couldn't start Geolith.\nCannot prepare");
        assert_eq!(line, "2026-12-08 13:04:05.007 ERROR SlotKONKR Couldn't start Geolith. | Cannot prepare\n");
        assert!(format_line("t", Level::Info, "", "x").starts_with("t INFO slot x"));
    }

    #[test]
    fn stamps_have_the_fixed_width_format() {
        assert_eq!(utc_stamp(0, 5), "1970-01-01 00:00:00.005");
        assert_eq!(utc_stamp(1_765_199_045, 999), "2025-12-08 13:04:05.999");
        let local = local_stamp();
        assert_eq!(local.len(), 23, "{local}");
        assert_eq!(&local[10..11], " ");
        assert_eq!(&local[19..20], ".");
    }

    #[test]
    fn content_uris_keep_only_the_file_name() {
        let text = redact("rom: content://com.android.externalstorage.documents/tree/primary%3AROMs/document/primary%3AROMs%2Fneogeo%2Fmslug.neo failed");
        assert_eq!(text, "rom: <uri>/mslug.neo failed");
        assert!(!text.contains("primary"));
        assert_eq!(redact("no uri here"), "no uri here");
        assert_eq!(redact("(content://a/b/c.gba)"), "(<uri>/c.gba)");
    }

    #[test]
    fn long_messages_are_cut_on_a_character_boundary() {
        let long = "é".repeat(MAX_MESSAGE);
        let line = format_line("t", Level::Info, "x", &long);
        assert!(line.ends_with(" [cut]\n"));
        assert!(line.len() < MAX_MESSAGE + 40);
    }

    #[test]
    fn the_file_rotates_past_the_cap_and_keeps_one_old_copy() {
        let dir = temp("rotate");
        let mut ring = Ring::new(&dir, 100);
        let line = "0123456789012345678901234567890123456789\n"; // 41 bytes
        for _ in 0..2 { ring.append(line).unwrap(); }
        ring.flush().unwrap();
        assert_eq!(std::fs::metadata(ring.current()).unwrap().len(), 82);
        assert!(!ring.old().exists());
        ring.append(line).unwrap(); // 123 > 100: rotate first
        ring.flush().unwrap();
        assert_eq!(std::fs::metadata(ring.old()).unwrap().len(), 82);
        assert_eq!(std::fs::metadata(ring.current()).unwrap().len(), 41);
        for _ in 0..2 { ring.append(line).unwrap(); }
        ring.flush().unwrap();
        // Only one old copy: the first two lines are gone.
        assert_eq!(std::fs::metadata(ring.old()).unwrap().len(), 82);
        assert_eq!(std::fs::metadata(ring.current()).unwrap().len(), 41);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_reopened_ring_continues_the_existing_file_size() {
        let dir = temp("reopen");
        let line = "x".repeat(60) + "\n";
        { let mut ring = Ring::new(&dir, 100); ring.append(&line).unwrap(); ring.flush().unwrap(); }
        let mut ring = Ring::new(&dir, 100);
        ring.append(&line).unwrap();
        ring.flush().unwrap();
        assert!(ring.old().exists(), "61 + 61 > 100 rotates across sessions too");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn clear_removes_both_files() {
        let dir = temp("clear");
        let mut ring = Ring::new(&dir, 10);
        ring.append("0123456789\n").unwrap();
        ring.append("0123456789\n").unwrap();
        ring.flush().unwrap();
        assert!(ring.old().exists() && ring.current().exists());
        ring.clear().unwrap();
        assert!(!ring.old().exists() && !ring.current().exists());
        ring.append("a\n").unwrap();
        ring.flush().unwrap();
        assert_eq!(std::fs::read_to_string(ring.current()).unwrap(), "a\n");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_writer_thread_writes_early_lines_once_it_has_a_folder() {
        let dir = temp("writer");
        log(Level::Info, "test", "before the folder");
        set_dir(&dir);
        log(Level::Error, "test", "an error flushes");
        let path = dir.join(FILE);
        let mut text = String::new();
        for _ in 0..100 {
            text = std::fs::read_to_string(&path).unwrap_or_default();
            if text.contains("an error flushes") { break; }
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(text.contains("INFO test before the folder"), "{text}");
        assert!(text.contains("ERROR test an error flushes"), "{text}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_bios_line_lists_names_and_sizes_only() {
        let dir = temp("bios");
        std::fs::create_dir_all(&dir).unwrap();
        assert_eq!(bios_listing(&dir), "none");
        std::fs::write(dir.join("disksys.rom"), [0u8; 8192]).unwrap();
        std::fs::write(dir.join("neogeo.zip"), b"PK\x03\x04").unwrap();
        std::fs::write(dir.join(".neogeo.zip.tmp"), b"x").unwrap();
        assert_eq!(bios_listing(&dir), "disksys.rom (8192 B), neogeo.zip (4 B)");
        let header = session_header("3.0.9", "KONKR Pocket Advance", 33, &dir);
        assert!(header[1].contains("3.0.9") && header[1].contains("API 33"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
