//! slot.'s messages to the notice banner (docs/menu-unify/TOASTS.md 4.5):
//! a queue Kotlin drains one per poll (ui/SlotNotice reads the wire form),
//! and the texts that several places share or that build on a name.
//!
//! A line is at most [`LINE`] characters (TOASTS.md 3.2): a name is cut,
//! never the sentence. Upstream's Multiplayer texts and the two texts that
//! wait for their pages (package K3d) are longer and are sent as they are.

use std::collections::VecDeque;

/// Notices waiting for Kotlin.
pub(super) const CAP: usize = 8;
/// The longest line that fits every screen.
pub(super) const LINE: usize = 48;
/// Between the wire fields: kind, topic, title, hint.
const SEPARATOR: char = '\u{1f}';

/// TOASTS.md 4.2. Nothing on the Rust side reports progress: it could not
/// say when the work ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Kind { Flash, Notice, Problem }

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Notice {
    pub kind: Kind,
    /// A newer notice of the same topic replaces this one on screen.
    pub topic: &'static str,
    pub title: String,
    pub hint: String,
}

impl Notice {
    fn new(kind: Kind, title: impl Into<String>) -> Self {
        Self { kind, topic: "", title: title.into(), hint: String::new() }
    }
    /// A confirmation of what the player just did.
    pub fn flash(title: impl Into<String>) -> Self { Self::new(Kind::Flash, title) }
    /// News that needs a sentence.
    pub fn note(title: impl Into<String>) -> Self { Self::new(Kind::Notice, title) }
    /// Something failed or was refused.
    pub fn problem(title: impl Into<String>) -> Self { Self::new(Kind::Problem, title) }
    pub fn hint(mut self, hint: impl Into<String>) -> Self { self.hint = hint.into(); self }
    pub fn topic(mut self, topic: &'static str) -> Self { self.topic = topic; self }

    /// `kind␟topic␟title␟hint`.
    pub fn wire(&self) -> String {
        let kind = match self.kind { Kind::Flash => "F", Kind::Notice => "N", Kind::Problem => "E" };
        let field = |text: &str| text.replace(SEPARATOR, " ");
        [kind, self.topic, &field(&self.title), &field(&self.hint)].join("\u{1f}")
    }
}

#[derive(Default)]
pub(super) struct Queue(VecDeque<Notice>);

impl Queue {
    /// In order. The same text waits once, at its newest place (so the last
    /// preset cycled to is the last shown); over the cap, the oldest that is
    /// not a problem goes first.
    pub fn push(&mut self, notice: Notice) {
        self.0.retain(|n| n.title != notice.title || n.hint != notice.hint);
        self.0.push_back(notice);
        if self.0.len() > CAP {
            let at = self.0.iter().position(|n| n.kind != Kind::Problem).unwrap_or(0);
            self.0.remove(at);
        }
    }
    pub fn pop(&mut self) -> Option<Notice> { self.0.pop_front() }
}

#[cfg(not(test))]
fn with_queue<R>(f: impl FnOnce(&mut Queue) -> R) -> R {
    static QUEUE: std::sync::Mutex<Queue> = std::sync::Mutex::new(Queue(VecDeque::new()));
    f(&mut QUEUE.lock().unwrap_or_else(|e| e.into_inner()))
}

/// Tests run side by side: each thread has its own queue.
#[cfg(test)]
fn with_queue<R>(f: impl FnOnce(&mut Queue) -> R) -> R {
    thread_local!(static QUEUE: std::cell::RefCell<Queue> = Default::default());
    QUEUE.with(|q| f(&mut q.borrow_mut()))
}

/// Queues a notice for the banner.
pub(super) fn notify(notice: Notice) {
    with_queue(|q| q.push(notice));
}

/// The oldest waiting notice, as Kotlin reads it.
pub(super) fn take() -> Option<String> {
    with_queue(Queue::pop).map(|n| n.wire())
}

/// `name` in at most `room` characters, cut with an ellipsis.
pub(super) fn cut(name: &str, room: usize) -> String {
    if name.chars().count() <= room { return name.into(); }
    let mut short: String = name.chars().take(room.saturating_sub(1)).collect();
    short.truncate(short.trim_end().len());
    short.push('…');
    short
}

/// The texts used in more than one place, and those built from a name
/// (TOASTS.md section 7).
pub(super) mod text {
    use super::{cut, Notice, LINE};

    pub fn load_state() -> Notice { Notice::problem("Couldn't load this save state") }
    pub fn delete_state() -> Notice { Notice::problem("Couldn't delete this save state") }
    pub fn state_not_copied() -> Notice {
        Notice::problem("State saved in slot").hint("Not copied to your state folder")
    }
    pub fn core_choice() -> Notice { Notice::problem("Couldn't save the core choice") }
    pub fn default_core() -> Notice { Notice::problem("Couldn't save the default core") }
    pub fn core_missing(core: &str) -> Notice {
        Notice::problem(format!("{} isn't installed", cut(core, LINE - 16)))
    }
    /// A core that would not start. Until its page exists (SPEC K3d) the hint
    /// says where to look; the cause itself is in the Debug Log.
    pub fn core_not_started(core: &str, cause: &str) -> Notice {
        Notice::problem(format!("Couldn't start {}", cut(core, LINE - 15))).hint(
            if cause.contains("BIOS") { "Check its files in Library > BIOS Folder" }
            else { "See Settings > Interface > Save Log" })
    }
    pub fn screen_size() -> Notice {
        Notice::problem("Couldn't save the screen size").topic("screen-size")
    }
    pub fn game_settings() -> Notice { Notice::problem("Couldn't save this game's settings") }
    pub fn reset_game_settings() -> Notice { Notice::problem("Couldn't reset this game's settings") }
    pub fn reset_settings() -> Notice { Notice::problem("Couldn't reset the settings") }
    pub fn settings() -> Notice {
        Notice::problem("Couldn't save settings").hint("Storage may be full")
    }
    pub fn favorite() -> Notice { Notice::problem("Couldn't save this favorite") }
    pub fn controls() -> Notice { Notice::problem("Couldn't save controls") }
    pub fn cheats() -> Notice { Notice::problem("Couldn't change the cheats") }
    pub fn cartridge() -> Notice { Notice::problem("Couldn't save the cartridge") }
    pub fn label() -> Notice { Notice::problem("Couldn't save the label") }
    pub fn file_name_setting() -> Notice { Notice::problem("Couldn't save the file name setting") }
    pub fn shell() -> Notice { Notice::problem("Couldn't save the shell") }
    pub fn change_disk() -> Notice { Notice::problem("Couldn't change the disk").topic("disc") }
    pub fn change_disc() -> Notice { Notice::problem("Couldn't change the disc").topic("disc") }
    pub fn no_rom_folder() -> Notice {
        Notice::problem("No ROM folder yet").hint("Library > ROM Folder")
    }
    pub fn no_custom_shaders() -> Notice {
        Notice::problem("No Custom shaders in this build").topic("shader")
    }
    pub fn preset_failed(title: &str) -> Notice {
        Notice::problem(format!("Couldn't load {}", cut(title, LINE - 14)))
            .hint("Showing the plain picture").topic("shader")
    }
    pub fn color_in_shader() -> Notice {
        Notice::note("Color correction is part of this shader").topic("color")
    }
    pub fn unsafe_eject_again() -> Notice {
        Notice::problem("Paused to protect your save").hint("Eject again to quit without saving")
    }
    pub fn unsafe_eject_twice() -> Notice {
        Notice::problem("Paused to protect your save").hint("Eject twice to quit without saving")
    }
    /// Refused during a link (upstream's words).
    pub fn not_during_multiplayer() -> Notice { Notice::problem("Not available during Multiplayer.") }

    /// Why Undo did nothing (game.rs `undo_manual`).
    pub fn undo(reason: &str) -> Notice {
        match reason {
            "Undo unavailable during Multiplayer" => Notice::note("No undo during Multiplayer"),
            "Run-Ahead state unsafe; restart from disk" =>
                Notice::problem("Run-Ahead state unsafe").hint("Restart the game"),
            other => Notice::note(other),
        }
    }

    /// `keys` is the Save State hotkey as the Hotkeys page shows it.
    pub fn no_save_states(keys: &str) -> Notice {
        let hint = if keys == "None" {
            "Set a Save State key in Hotkeys".to_string()
        } else {
            format!("{keys} saves one")
        };
        Notice::note("No save states yet").hint(hint)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn titles(queue: &mut Queue) -> Vec<String> {
        std::iter::from_fn(|| queue.pop()).map(|n| n.title).collect()
    }

    #[test]
    fn two_notices_between_polls_both_arrive_in_order() {
        while take().is_some() {}
        notify(Notice::flash("first"));
        notify(Notice::problem("second").hint("why").topic("disc"));
        assert_eq!(take().as_deref(), Some("F\u{1f}\u{1f}first\u{1f}"));
        assert_eq!(take().as_deref(), Some("E\u{1f}disc\u{1f}second\u{1f}why"));
        assert_eq!(take(), None);
    }

    #[test]
    fn the_queue_keeps_eight_and_problems_last() {
        let mut queue = Queue::default();
        queue.push(Notice::problem("problem"));
        for i in 0..CAP {
            queue.push(Notice::note(format!("{i}")));
        }
        assert_eq!(titles(&mut queue), ["problem", "1", "2", "3", "4", "5", "6", "7"]);
        for i in 0..=CAP {
            queue.push(Notice::problem(format!("{i}")));
        }
        assert_eq!(titles(&mut queue), ["1", "2", "3", "4", "5", "6", "7", "8"]);
    }

    #[test]
    fn a_repeated_text_waits_once() {
        let mut queue = Queue::default();
        for _ in 0..5 {
            queue.push(Notice::problem("refused"));
        }
        queue.push(Notice::problem("refused").hint("other"));
        assert_eq!(titles(&mut queue), ["refused", "refused"]);
        for title in ["a", "b", "a"] {
            queue.push(Notice::flash(title));
        }
        assert_eq!(titles(&mut queue), ["b", "a"]);
    }

    #[test]
    fn a_separator_in_a_name_cannot_break_the_wire_form() {
        let wire = Notice::note("Controller 2").hint("Pad\u{1f}name").wire();
        assert_eq!(wire.split(SEPARATOR).count(), 4);
    }

    #[test]
    fn a_long_name_is_cut_and_the_sentence_kept() {
        let name = "é".repeat(80);
        assert_eq!(cut("short", 10), "short");
        assert_eq!(cut(&name, 10).chars().count(), 10);
        for n in [text::preset_failed(&name), text::core_missing(&name)] {
            assert!(n.title.chars().count() <= LINE, "{}", n.title);
        }
        assert!(text::core_missing(&name).title.ends_with("… isn't installed"));
    }

    /// TOASTS.md section 7: the problem texts as the table has them.
    #[test]
    fn the_shared_texts_are_the_tables() {
        for (notice, title, hint) in [
            (text::load_state(), "Couldn't load this save state", ""),
            (text::delete_state(), "Couldn't delete this save state", ""),
            (text::state_not_copied(), "State saved in slot", "Not copied to your state folder"),
            (text::core_choice(), "Couldn't save the core choice", ""),
            (text::default_core(), "Couldn't save the default core", ""),
            (text::core_missing("mGBA"), "mGBA isn't installed", ""),
            (text::screen_size(), "Couldn't save the screen size", ""),
            (text::game_settings(), "Couldn't save this game's settings", ""),
            (text::reset_game_settings(), "Couldn't reset this game's settings", ""),
            (text::reset_settings(), "Couldn't reset the settings", ""),
            (text::settings(), "Couldn't save settings", "Storage may be full"),
            (text::favorite(), "Couldn't save this favorite", ""),
            (text::controls(), "Couldn't save controls", ""),
            (text::cheats(), "Couldn't change the cheats", ""),
            (text::cartridge(), "Couldn't save the cartridge", ""),
            (text::label(), "Couldn't save the label", ""),
            (text::file_name_setting(), "Couldn't save the file name setting", ""),
            (text::shell(), "Couldn't save the shell", ""),
            (text::change_disk(), "Couldn't change the disk", ""),
            (text::change_disc(), "Couldn't change the disc", ""),
            (text::no_rom_folder(), "No ROM folder yet", "Library > ROM Folder"),
            (text::no_custom_shaders(), "No Custom shaders in this build", ""),
            (text::preset_failed("koko"), "Couldn't load koko", "Showing the plain picture"),
            (text::unsafe_eject_again(), "Paused to protect your save",
                "Eject again to quit without saving"),
            (text::unsafe_eject_twice(), "Paused to protect your save",
                "Eject twice to quit without saving"),
            (text::not_during_multiplayer(), "Not available during Multiplayer.", ""),
            (text::undo("Run-Ahead state unsafe; restart from disk"),
                "Run-Ahead state unsafe", "Restart the game"),
        ] {
            assert_eq!((notice.title.as_str(), notice.hint.as_str()), (title, hint));
            assert_eq!(notice.kind, Kind::Problem, "{title}");
            assert!(title.chars().count() <= LINE && hint.chars().count() <= LINE, "{title}");
        }
    }

    #[test]
    fn a_core_that_did_not_start_says_where_to_look() {
        let bios = text::core_not_started("FCEUmm",
            "Famicom Disk System needs disksys.rom in the BIOS folder (not found)");
        assert_eq!((bios.title.as_str(), bios.hint.as_str()),
            ("Couldn't start FCEUmm", "Check its files in Library > BIOS Folder"));
        let other = text::core_not_started("mGBA", "retro_load_game failed");
        assert_eq!(other.hint, "See Settings > Interface > Save Log");
        assert!(bios.hint.len() <= LINE && other.hint.len() <= LINE);
    }

    #[test]
    fn undo_and_save_states_say_what_applies() {
        assert_eq!(text::undo("Nothing to undo"), Notice::note("Nothing to undo"));
        assert_eq!(text::undo("Undo unavailable during Multiplayer").title,
            "No undo during Multiplayer");
        assert_eq!(text::no_save_states("SELECT + R1").hint, "SELECT + R1 saves one");
        assert_eq!(text::no_save_states("None").hint, "Set a Save State key in Hotkeys");
    }
}
