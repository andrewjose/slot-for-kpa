//! Settings > Controls: which controller plays on each port, and what each
//! of its keys is to slot.
//!
//! Every controller Android reports is known by a fingerprint: "builtin" for
//! the handheld's own controls (all of its internal input devices are one
//! controller), otherwise Android's input-device descriptor, which stays the
//! same when a Bluetooth controller reconnects. A controller's bindings
//! belong to it, not to its port: they follow it from Port 2 to Port 1.
//!
//! slot. itself only ever sees its own eighteen buttons (BUTTONS, as the
//! Android key codes it reads) plus the slot. button (MODE), which
//! can't be remapped, so a remapped controller drives the games, the menus
//! and every shortcut alike. Pure: no Android, no GL.
#![allow(unexpected_cfgs)]
use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

pub const BUILTIN: &str = "builtin";
/// The slot. button (KONKR top key, Retroid centre key): never remapped.
pub const MODE: i32 = 110;
pub const PORTS: usize = 2;
/// How long a Map or Detect waits for a button.
pub const LISTEN_MS: u64 = 5_000;
pub const FILE: &str = "slot-konkr-controls.json";

/// slot.'s own buttons, in the Port page's order, with the Android key code
/// each is read as. C and Z (BUTTON_C, BUTTON_Z: six-button pads) come last,
/// so the older buttons keep their places.
pub const BUTTONS: [(&str, i32); 18] = [
    ("Up", 19), ("Down", 20), ("Left", 21), ("Right", 22),
    ("A", 96), ("B", 97), ("X", 99), ("Y", 100),
    ("L1", 102), ("R1", 103), ("L2", 104), ("R2", 105),
    ("L3", 106), ("R3", 107), ("SELECT", 109), ("START", 108),
    ("C", 98), ("Z", 101),
];

/// slot.'s own menus can't be used without these (BUTTONS' Up, Down, A): A
/// selects, Up and Down move. They always keep a key, or a cleared A locks
/// the player out of the very page that would give it back: Clear refuses
/// them, a mapping that would leave one keyless is refused, and a saved
/// controller that has lost one gets its own key back on load.
pub const ESSENTIAL: [usize; 3] = [0, 1, 4];

/// A controller's own settings. Only what differs from the defaults is kept.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Pad {
    /// Last name Android gave it, to show it while it's off.
    pub name: String,
    /// slot. button name -> the controller's key code; 0 = no key.
    pub binds: BTreeMap<String, i32>,
    /// The left stick drives the D-pad (true by default).
    pub stick_off: bool,
}

impl Pad {
    pub fn bind(&self, button: usize) -> Option<i32> {
        let (name, default) = BUTTONS[button];
        match self.binds.get(name).copied() {
            Some(0) => None,
            Some(code) => Some(code),
            // Its own key, unless another button has it: a controller saved
            // before C and Z existed may have given one of their keys to
            // another button, which keeps it.
            None if self.binds.values().any(|&code| code == default) => None,
            None => Some(default),
        }
    }

    fn set(&mut self, button: usize, code: Option<i32>) {
        let (name, default) = BUTTONS[button];
        let code = code.unwrap_or(0);
        if code == default { self.binds.remove(name); }
        else { self.binds.insert(name.to_owned(), code); }
    }

    /// The slot. button this controller key is, if any.
    pub fn button_for(&self, code: i32) -> Option<usize> {
        (0..BUTTONS.len()).find(|&button| self.bind(button) == Some(code))
    }

    pub fn essential(button: usize) -> bool { ESSENTIAL.contains(&button) }

    /// Bind `code` to `button`. A key already bound elsewhere swaps with it,
    /// so no key ever does two things. False, changing nothing, when the key
    /// is an essential button's and `button` has none to give it in return.
    pub fn map(&mut self, button: usize, code: i32) -> bool {
        let old = self.bind(button);
        if let Some(other) = self.button_for(code).filter(|&other| other != button) {
            if old.is_none() && Self::essential(other) { return false; }
            self.set(other, old);
        }
        self.set(button, Some(code));
        true
    }

    /// Leave `button` without a key. False, changing nothing, for an
    /// essential button.
    pub fn clear(&mut self, button: usize) -> bool {
        if Self::essential(button) { return false; }
        self.set(button, None);
        true
    }

    /// Give every essential button that has no key its own key back. That
    /// key goes with it: a button that took it since is left without one,
    /// unless it is essential too. True when anything changed.
    pub fn keep_essentials(&mut self) -> bool {
        let mut changed = false;
        for button in ESSENTIAL {
            if self.bind(button).is_some() { continue; }
            let own = BUTTONS[button].1;
            match self.button_for(own) {
                Some(other) if Self::essential(other) => continue,
                Some(other) => self.set(other, None),
                None => {}
            }
            self.set(button, Some(own));
            changed = true;
        }
        changed
    }

    /// Face Layout "Swap A-B X-Y": this pad's right/bottom and top/left face
    /// keys are read the other way round (a pad that sends Android's A for
    /// its bottom button, with no vendor toggle). It edits this pad's key map,
    /// and the key map is applied before `menu_action`, so it moves this pad's
    /// menus too; Swap Menu A/B is a separate global flip on top of that.
    pub fn face_swapped(&self) -> bool {
        [(4, 97), (5, 96), (6, 100), (7, 99)].iter().all(|&(button, code)| self.bind(button) == Some(code))
    }

    /// Set or clear the Face Layout swap (A/B and X/Y keys exchanged).
    pub fn set_face_swapped(&mut self, on: bool) {
        let keys = if on { [(4, 97), (5, 96), (6, 100), (7, 99)] } else { [(4, 96), (5, 97), (6, 99), (7, 100)] };
        for (button, code) in keys { self.map(button, code); }
    }

    pub fn is_default(&self) -> bool { self.binds.is_empty() && !self.stick_off }

    pub fn reset(&mut self) {
        self.binds.clear();
        self.stick_off = false;
    }
}

/// A controller Android reports right now.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
pub struct Device {
    pub id: i32,
    pub name: String,
    pub fp: String,
    /// Android says it has L3 and R3.
    #[serde(default)]
    pub sticks: bool,
    /// Android says it has C and Z: a six-button pad.
    #[serde(default)]
    pub cz: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Controls {
    /// Fingerprint of the controller on each port; "" = none.
    pub ports: [String; PORTS],
    pub pads: BTreeMap<String, Pad>,
    /// Systems > [system] > Controls, by system ("gba", "nes"...).
    pub systems: BTreeMap<String, Layout>,
    /// The in-game Controls, by game (its ROM's library key).
    pub games: BTreeMap<String, Layout>,
    pub hotkeys: Hotkeys,
    /// Menus swap A and B (upstream issue #127): one switch for every menu,
    /// the shelf's and Android's pages alike; games are not affected.
    pub menu_swap_ab: bool,
    /// The handheld's own controls sent L3 or R3 once: they exist.
    pub builtin_sticks: bool,
    /// A pad used in a menu becomes Player 1. Missing in 3.0.15 files = ON.
    /// Append new fields after this one: saved Controls keys are append-only.
    pub follow_menu_pad: bool,
    /// Port assignments repaired once (3.1.0-test8): a library rescan used to empty
    /// the engine's controller list, so Follow Menu Pad could hand Port 1 to the
    /// built-in controls and park the real pad on Port 2. 0 = not yet repaired.
    #[serde(default = "never_repaired")]
    pub ports_repaired: u8,
    /// When each controller last pressed a button in a menu. Not saved.
    #[serde(skip)]
    pub menu_presses: MenuPresses,
    /// The handheld's own controls sent C or Z once: it really has them.
    /// Android's word alone is not enough to move the Mega Drive buttons
    /// (as with L3 / R3, a pad can claim keys it doesn't have).
    #[serde(default)]
    pub builtin_cz: bool,
    /// Whether the controller on each port is a six-button pad. Not saved.
    #[serde(skip)]
    pub six: SixPorts,
}

/// Like MenuPresses: moment-to-moment state, never part of equality.
#[derive(Clone, Copy, Debug, Default)]
pub struct SixPorts(pub [bool; PORTS]);

impl PartialEq for SixPorts {
    fn eq(&self, _: &Self) -> bool { true }
}
impl Eq for SixPorts {}

/// How long Port 1's controller keeps Port 1 after its own last menu press:
/// one handheld Android lists as two controllers (the Thor's "Xbox" pad and
/// its gpio keys) must not swap Port 1 back and forth press by press.
pub const FOLLOW_COOLDOWN_MS: u64 = 3_000;

/// A saved file without the field was written before the repair existed.
fn never_repaired() -> u8 { 0 }

/// Bump to repair the saved ports once more (see `Controls::ports_repaired`).
pub const PORTS_REPAIR_VERSION: u8 = 1;

/// Each controller's last menu press, on the engine's monotonic clock (ms).
/// Moment-to-moment state, not a setting: never saved, and never part of
/// what makes two `Controls` equal.
#[derive(Clone, Debug, Default)]
pub struct MenuPresses(BTreeMap<String, u64>);

impl PartialEq for MenuPresses {
    fn eq(&self, _: &Self) -> bool { true }
}
impl Eq for MenuPresses {}

impl Default for Controls {
    fn default() -> Self {
        Self {
            ports: [BUILTIN.to_owned(), String::new()], pads: BTreeMap::new(),
            systems: BTreeMap::new(), games: BTreeMap::new(), hotkeys: Hotkeys::default(),
            builtin_sticks: false, menu_swap_ab: false, follow_menu_pad: true,
            ports_repaired: PORTS_REPAIR_VERSION, menu_presses: MenuPresses::default(),
            builtin_cz: false, six: SixPorts::default(),
        }
    }
}

pub fn menu_action(code: i32, swap: bool) -> i32 {
    match (swap, code) { (true, 96) => 97, (true, 97) => 96, _ => code }
}
pub fn menu_keycap(key: &str, swap: bool) -> &str {
    match (swap, key) { (true, "A") => "B", (true, "B") => "A", _ => key }
}

impl Controls {
    pub fn port_of(&self, fp: &str) -> Option<usize> {
        (!fp.is_empty()).then(|| self.ports.iter().position(|p| p == fp)).flatten()
    }

    pub fn on_port(&self, port: usize) -> Option<&str> {
        self.ports.get(port).map(String::as_str).filter(|fp| !fp.is_empty())
    }

    pub fn pad(&self, fp: &str) -> Pad {
        self.pads.get(fp).cloned().unwrap_or_default()
    }

    pub fn pad_mut(&mut self, fp: &str) -> &mut Pad {
        self.pads.entry(fp.to_owned()).or_default()
    }

    /// What a controller key is to slot.: one of BUTTONS' codes, MODE for the
    /// slot. button, or nothing. A stick direction is the D-pad's unless the
    /// stick is off, whatever the D-pad keys are bound to.
    pub fn slot_code(&self, fp: &str, code: i32, stick: bool) -> Option<i32> {
        let pad = self.pads.get(fp);
        if stick {
            let off = pad.is_some_and(|p| p.stick_off);
            return (!off && (19..=22).contains(&code)).then_some(code);
        }
        if code == MODE { return Some(MODE); }
        let button = match pad {
            Some(pad) => pad.button_for(code),
            None => BUTTONS.iter().position(|(_, default)| *default == code),
        }?;
        Some(BUTTONS[button].1)
    }

    /// Put `fp` on `port`. A controller already on the other port swaps
    /// with this one; Port 1 is never left empty.
    pub fn assign(&mut self, port: usize, fp: &str) {
        if port >= PORTS { return; }
        let old = std::mem::take(&mut self.ports[port]);
        if let Some(other) = self.port_of(fp) {
            self.ports[other] = if other == 0 && old.is_empty() { BUILTIN.to_owned() } else { old };
        }
        self.ports[port] = fp.to_owned();
        self.know(fp);
        if self.ports[0].is_empty() { self.ports[0] = BUILTIN.to_owned(); }
        if self.ports[1] == self.ports[0] { self.ports[1].clear(); }
    }

    /// Nobody on `port` (Port 1 always has someone: the handheld's own).
    pub fn clear_port(&mut self, port: usize) {
        if port == 0 || port >= PORTS { return; }
        self.ports[port].clear();
    }

    /// slot. has met this controller: it never takes a port by itself again.
    fn know(&mut self, fp: &str) {
        if fp != BUILTIN && !fp.is_empty() { self.pads.entry(fp.to_owned()).or_default(); }
    }

    /// A controller slot. has never met pressed a button: it takes Port 2 if
    /// nobody has it. Only once: a controller the player then moved or set
    /// aside stays where they put it. True when it took Port 2.
    pub fn claim_free_port(&mut self, fp: &str) -> bool {
        if fp == BUILTIN || fp.is_empty() || self.pads.contains_key(fp)
            || self.port_of(fp).is_some() || self.on_port(1).is_some()
        {
            return false;
        }
        self.ports[1] = fp.to_owned();
        self.know(fp);
        true
    }

    /// Follow a controller actually used in a menu. The caller handles the
    /// game / Controls page / listen / Multiplayer gates (`follow_menu_button`). This runs
    /// before `claim_free_port`: following makes the pad known and gives it
    /// Port 1, so the old first-seen Port 2 claim cannot also fire.
    ///
    /// Port 1's previous owner moves to Port 2 when Port 2 is free, or when
    /// the pad pressing is the one on Port 2 (`assign` swaps the two, so the
    /// old Port 1 owner, often the handheld's own controls, keeps a port and
    /// still plays as Player 2). Only a third pad pressing while Port 2 holds
    /// someone else leaves the old Port 1 owner on no port: Port 2 is never
    /// taken from a pad that is on it.
    ///
    /// A listed (connected) controller can follow, and the handheld's own
    /// controls always can, so they can take Port 1 back even when Android
    /// does not list them; the cooldown below keeps that from flapping.
    ///
    /// `now` is the engine's monotonic clock (ms). Every call records the
    /// press; nothing moves while Port 1's controller itself pressed a menu
    /// button less than FOLLOW_COOLDOWN_MS ago. True when the ports changed.
    pub fn follow_menu_pad(&mut self, fp: &str, connected: &[String], now: u64) -> bool {
        if fp.is_empty() { return false; }
        let owner_busy = self.on_port(0).filter(|owner| *owner != fp)
            .and_then(|owner| self.menu_presses.0.get(owner))
            .is_some_and(|last| now.saturating_sub(*last) < FOLLOW_COOLDOWN_MS);
        self.menu_presses.0.insert(fp.to_owned(), now);
        // The handheld's own controls are always there, listed by Android
        // or not (keys from a device Android does not list are theirs).
        let present = fp == BUILTIN || connected.iter().any(|connected| connected == fp);
        if !self.follow_menu_pad || owner_busy || self.on_port(0) == Some(fp) || !present {
            return false;
        }
        let previous = self.ports[0].clone();
        let port2_was_empty = self.ports[1].is_empty();
        // From Port 2 this is a swap: the old Port 1 owner lands on Port 2.
        self.assign(0, fp);
        if port2_was_empty && !previous.is_empty() && self.port_of(&previous).is_none() {
            self.assign(1, &previous);
        }
        true
    }

    /// The controllers ◀▶ goes through on `port`, in order. `connected` is
    /// every connected controller's fingerprint (built-in included).
    /// The same order whatever is chosen now, so ◀▶ always goes round the
    /// same stops: Port 1 starts with the handheld's own controls, Port 2
    /// with None and ends with them.
    pub fn candidates(&self, port: usize, connected: &[String]) -> Vec<String> {
        let mut list: Vec<String> = Vec::new();
        let mut push = |fp: &str| if !list.iter().any(|f| f == fp) { list.push(fp.to_owned()); };
        if port == 1 { push(""); } else { push(BUILTIN); }
        for fp in connected.iter().filter(|fp| fp.as_str() != BUILTIN) { push(fp); }
        // A controller that is off stays a stop while it holds this port.
        if let Some(fp) = self.on_port(port) { push(fp); }
        push(BUILTIN);
        list
    }

    /// ◀▶ on a port's Controller row. A stop that would leave Port 1 with
    /// nothing is passed over.
    pub fn cycle(&mut self, port: usize, right: bool, connected: &[String]) {
        let list = self.candidates(port, connected);
        let n = list.len();
        let current = self.ports[port].clone();
        let at = list.iter().position(|fp| *fp == current).unwrap_or(0);
        for step in 1..=n {
            let fp = list[if right { (at + step) % n } else { (at + n - step % n) % n }].clone();
            if fp == current { return; }
            if fp.is_empty() { self.ports[port].clear(); return; }
            // Port 2 taking Port 1's controller while Port 2 had none: Port 1
            // takes another connected controller, or this stop is skipped.
            if port == 1 && current.is_empty() && self.port_of(&fp) == Some(0) {
                let other = connected.iter()
                    .find(|c| **c != fp && self.port_of(c).is_none()).cloned();
                let Some(other) = other else { continue };
                self.ports[0] = other.clone();
                self.ports[1] = fp.clone();
                self.know(&other);
                self.know(&fp);
                return;
            }
            self.assign(port, &fp);
            return;
        }
    }

    /// Settings > Controls > Reset to Default: every controller's keys back
    /// to the defaults, and the hotkeys too. Who is on which port stays.
    pub fn reset_all(&mut self) {
        self.menu_swap_ab = false;
        self.follow_menu_pad = true;
        for pad in self.pads.values_mut() { pad.reset(); }
        self.hotkeys = Hotkeys::default();
    }

    /// Remember the name Android gives a controller, for when it's off.
    /// True when something changed.
    pub fn remember(&mut self, device: &Device) -> bool {
        if device.fp == BUILTIN || self.pads.get(&device.fp).is_some_and(|p| p.name == device.name) {
            return false;
        }
        if !self.pads.contains_key(&device.fp) { return false; }
        self.pad_mut(&device.fp).name = device.name.clone();
        true
    }
}

/// The name shown for a key of a controller.
pub fn key_name(code: i32) -> String {
    match code {
        19 => "D-Pad Up".into(), 20 => "D-Pad Down".into(),
        21 => "D-Pad Left".into(), 22 => "D-Pad Right".into(),
        96 => "A".into(), 97 => "B".into(), 98 => "C".into(),
        99 => "X".into(), 100 => "Y".into(), 101 => "Z".into(),
        102 => "L1".into(), 103 => "R1".into(), 104 => "L2".into(), 105 => "R2".into(),
        106 => "L3".into(), 107 => "R3".into(),
        108 => "START".into(), 109 => "SELECT".into(), 110 => "MODE".into(),
        // KEYCODE_BUTTON_1..16, sent by generic (DirectInput) controllers.
        188..=203 => format!("Button {}", code - 187),
        4 => "Back".into(), 23 => "D-Pad Center".into(), 66 => "Enter".into(),
        62 => "Space".into(),
        _ => format!("Key {code}"),
    }
}

/// Where a pressed controller key went, so its release goes there too even
/// if a menu opened (or a game started) in between.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Sink {
    /// slot.'s Port 1 input: games, menus, shortcuts.
    Slot(i32),
    /// The second player's buttons in a NES, SNES or Mega Drive game.
    Port2(i32),
    /// Consumed (a Map or Detect), or ignored.
    Nowhere,
}

/// What the engine is doing when a key arrives.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Moment {
    /// A game is on screen with no menu over it.
    pub playing: bool,
    /// That game takes a second player here: a NES, SNES or Mega Drive game
    /// outside Multiplayer.
    pub second_player: bool,
}

/// Only a real button used in an ordinary menu may move Port 1: never with a
/// game loaded (in it or on its pause menu, where Player 2 presses too), never
/// on the Controls pages (Settings > Controls, a port's page, Hotkeys, a
/// system's Controls: Port 2 is set up there from the Port 2 pad), never
/// while a Map / Detect listens, in Multiplayer or from a stick. Keeping this
/// gate pure lets its regression tests run without an EGL-backed Engine.
pub fn follow_menu_button(moment: Moment, game_loaded: bool, controls_page: bool,
    listening: bool, multiplayer: bool, stick: bool) -> bool
{
    !moment.playing && !game_loaded && !controls_page && !listening && !multiplayer && !stick
}

/// Where a key pressed on `port` (None: on no port) goes. `code` is already
/// slot.'s (Controls::slot_code).
pub fn sink(port: Option<usize>, code: i32, moment: Moment) -> Sink {
    match port {
        Some(0) => Sink::Slot(code),
        // Port 2's slot. button would let the second player eject.
        Some(_) if code == MODE => Sink::Nowhere,
        Some(_) if moment.playing =>
            if moment.second_player { Sink::Port2(code) } else { Sink::Nowhere },
        // The menus answer every controller.
        Some(_) => Sink::Slot(code),
        // A controller on no port (the handheld, when two Bluetooth
        // controllers play) keeps the slot. button and the menus.
        None if code == MODE => Sink::Slot(code),
        None if moment.playing => Sink::Nowhere,
        None => Sink::Slot(code),
    }
}

/// Presses not yet released, by (Android device id, key code).
#[derive(Debug, Default)]
pub struct Held {
    keys: BTreeMap<(i32, i32), Sink>,
}

impl Held {
    pub fn press(&mut self, device: i32, code: i32, sink: Sink) {
        self.keys.insert((device, code), sink);
    }

    /// The sink of a press, forgotten now. None when the press was never
    /// seen (it began before slot. was in front): ignore the release.
    pub fn release(&mut self, device: i32, code: i32) -> Option<Sink> {
        self.keys.remove(&(device, code))
    }

    /// Every key a device still holds, released: it was disconnected.
    pub fn drop_device(&mut self, device: i32) -> Vec<Sink> {
        let keys: Vec<(i32, i32)> = self.keys.keys().copied().filter(|(d, _)| *d == device).collect();
        keys.into_iter().filter_map(|key| self.keys.remove(&key)).collect()
    }

    pub fn holds(&self, device: i32, code: i32) -> bool { self.keys.contains_key(&(device, code)) }
}

/// A Map (one slot. button of a port's controller) or a Detect (whichever
/// controller presses a button takes the port) waiting for its button.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Listen {
    Key { port: usize, button: usize, until: u64 },
    Controller { port: usize, until: u64 },
    /// A console button of a system's or a game's Port page.
    Console { port: usize, button: usize, until: u64 },
    /// A hotkey: the Hotkey Button (optional) then a key.
    Hotkey { action: Action, until: u64 },
    /// The Hotkey Button itself: whichever button is pressed next.
    HotkeyButton { until: u64 },
}

impl Listen {
    pub fn until(self) -> u64 {
        match self {
            Listen::Key { until, .. } | Listen::Controller { until, .. }
            | Listen::Console { until, .. } | Listen::Hotkey { until, .. }
            | Listen::HotkeyButton { until } => until,
        }
    }
    pub fn port(self) -> usize {
        match self {
            Listen::Key { port, .. } | Listen::Controller { port, .. }
            | Listen::Console { port, .. } => port,
            Listen::Hotkey { .. } | Listen::HotkeyButton { .. } => 0,
        }
    }
    /// Whole seconds left, for the countdown: 5 .. 1.
    pub fn seconds_left(self, now: u64) -> u64 {
        self.until().saturating_sub(now).div_ceil(1000).max(1)
    }
}

/// A row of a Port page.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PortRow { Controller, Face, Button(usize), Stick, Reset }

/// A port with no controller only offers its Controller row.
pub fn port_rows(has_controller: bool) -> Vec<PortRow> {
    let mut rows = vec![PortRow::Controller];
    if has_controller {
        rows.push(PortRow::Face);
        rows.extend((0..BUTTONS.len()).map(PortRow::Button));
        rows.push(PortRow::Stick);
        rows.push(PortRow::Reset);
    }
    rows
}

/// Rows a scrolling page shows at once.
pub const VISIBLE_ROWS: usize = 6;

/// First row shown: the selected row stays third from the top while the
/// list scrolls, and the list never scrolls past its end.
pub fn scroll_offset(selected: usize, rows: usize) -> usize {
    selected.saturating_sub(2).min(rows.saturating_sub(VISIBLE_ROWS))
}

// ---------------------------------------------------------------------------
// Systems > [system] > Controls, and the in-game Controls (one game): which
// slot. button plays each of the console's buttons, and what X/Y and L1/R1
// do where the console has no such buttons.

/// The libretro joypad bits (slot_retro::ButtonMask), which are also the
/// bits of slot.'s own buttons.
pub mod bit {
    pub const B: u16 = 1 << 0;
    pub const Y: u16 = 1 << 1;
    pub const SELECT: u16 = 1 << 2;
    pub const START: u16 = 1 << 3;
    pub const UP: u16 = 1 << 4;
    pub const DOWN: u16 = 1 << 5;
    pub const LEFT: u16 = 1 << 6;
    pub const RIGHT: u16 = 1 << 7;
    pub const A: u16 = 1 << 8;
    pub const X: u16 = 1 << 9;
    pub const L: u16 = 1 << 10;
    pub const R: u16 = 1 << 11;
    /// The PlayStation's L2 / R2, the only system that plays them.
    pub const L2: u16 = 1 << 12;
    pub const R2: u16 = 1 << 13;
    /// slot.'s own C and Z. A joypad has no bit left, so they share L3's and
    /// R3's, which only a PlayStation game gets (it never gets C or Z). A
    /// console button reads them only where Controls maps it to them.
    pub const C: u16 = 1 << 14;
    pub const Z: u16 = 1 << 15;
}

/// The name of one of slot.'s buttons, by its bit; "None" for no button.
pub fn slot_button_name(slot: u16) -> &'static str {
    match slot {
        bit::UP => "Up", bit::DOWN => "Down", bit::LEFT => "Left", bit::RIGHT => "Right",
        bit::A => "A", bit::B => "B", bit::X => "X", bit::Y => "Y",
        bit::L => "L1", bit::R => "R1", bit::SELECT => "SELECT", bit::START => "START",
        bit::L2 => "L2", bit::R2 => "R2", bit::C => "C", bit::Z => "Z",
        _ => "None",
    }
}

/// A button of the console. `core` is the joypad bit the core reads it
/// from; slot.'s button `slot` plays it by default.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ConsoleButton {
    pub name: &'static str,
    pub core: u16,
    /// The slot. button playing it by default: its core bit, unless that
    /// is a key slot. keeps (L2 and R2 rewind and fast-forward outside the
    /// PlayStation).
    pub slot: u16,
}

const fn cb(name: &'static str, core: u16) -> ConsoleButton { ConsoleButton { name, core, slot: core } }
const fn cb_on(name: &'static str, core: u16, slot: u16) -> ConsoleButton { ConsoleButton { name, core, slot } }
const DPAD: [ConsoleButton; 4] =
    [cb("Up", bit::UP), cb("Down", bit::DOWN), cb("Left", bit::LEFT), cb("Right", bit::RIGHT)];
const GBA: [ConsoleButton; 10] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::A), cb("B", bit::B), cb("L", bit::L), cb("R", bit::R),
    cb("SELECT", bit::SELECT), cb("START", bit::START)];
const TWO_BUTTONS: [ConsoleButton; 8] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::A), cb("B", bit::B), cb("SELECT", bit::SELECT), cb("START", bit::START)];
const SNES: [ConsoleButton; 12] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::A), cb("B", bit::B), cb("X", bit::X), cb("Y", bit::Y),
    cb("L", bit::L), cb("R", bit::R), cb("SELECT", bit::SELECT), cb("START", bit::START)];
/// Genesis Plus GX and PicoDrive read the Mega Drive pad as RetroArch does:
/// A from Y, B from B, C from A, X from L, Y from X, Z from R, Mode from SELECT.
const MD: [ConsoleButton; 12] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::Y), cb("B", bit::B), cb("C", bit::A),
    cb("X", bit::L), cb("Y", bit::X), cb("Z", bit::R),
    cb("Mode", bit::SELECT), cb("START", bit::START)];

/// PCSX ReARMed's digital pad, as RetroArch maps it: Cross from B, Circle
/// from A, Square from Y, Triangle from X.
const PSX: [ConsoleButton; 14] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("Cross", bit::B), cb("Circle", bit::A), cb("Square", bit::Y), cb("Triangle", bit::X),
    cb("L1", bit::L), cb("R1", bit::R), cb("L2", bit::L2), cb("R2", bit::R2),
    cb("SELECT", bit::SELECT), cb("START", bit::START)];

/// Beetle PCE Fast's two-button pad, as RetroArch maps it: I from A, II
/// from B, RUN from START.
const TGCD: [ConsoleButton; 8] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("I", bit::A), cb("II", bit::B), cb("SELECT", bit::SELECT), cb("RUN", bit::START)];

/// FinalBurn Neo and Geolith read the Neo Geo pad as RetroArch does: A
/// from B, B from A, C from Y, D from X, Coin from SELECT (upstream
/// Slot's NEOGEO table; only Geolith runs here).
const NEOGEO: [ConsoleButton; 10] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::B), cb("B", bit::A), cb("C", bit::Y), cb("D", bit::X),
    cb("Coin", bit::SELECT), cb("START", bit::START)];

/// NeoPop and RACE read the Neo Geo Pocket as RetroArch does: A from B,
/// B from A, Option from START.
const NGP: [ConsoleButton; 7] = [DPAD[0], DPAD[1], DPAD[2], DPAD[3],
    cb("A", bit::B), cb("B", bit::A), cb("Option", bit::START)];
/// Beetle Cygne's WonderSwan held sideways: the X pad from the D-pad, the
/// Y pad from R2, R1, L2 and L1 (core bits R2, R1, L2, L1). slot. keeps L2
/// and R2 (Rewind, Fast Forward), so Y1 and Y3 come from X and Y; Y2 and
/// Y4 stay on R1 and L1 (upstream 3.0).
const WS: [ConsoleButton; 11] = [
    cb("X1 (Up)", bit::UP), cb("X2 (Right)", bit::RIGHT),
    cb("X3 (Down)", bit::DOWN), cb("X4 (Left)", bit::LEFT),
    cb_on("Y1", bit::R2, bit::X), cb("Y2", bit::R), cb_on("Y3", bit::L2, bit::Y), cb("Y4", bit::L),
    cb("A", bit::A), cb("B", bit::B), cb("START", bit::START)];
/// A game held upright: Beetle Cygne's Auto mapping turns the buttons with
/// the picture (the Y pad from the D-pad, the X pad from the four face
/// buttons, A and B from L1 and R1), as in RetroArch.
const WS_UPRIGHT: [ConsoleButton; 11] = [
    cb("Y1", bit::LEFT), cb("Y2", bit::UP), cb("Y3", bit::RIGHT), cb("Y4", bit::DOWN),
    cb("X1", bit::Y), cb("X2", bit::X), cb("X3", bit::A), cb("X4", bit::B),
    cb("A", bit::L), cb("B", bit::R), cb("START", bit::START)];

/// Systems, by the names slot. files their controls under.
pub const SYSTEMS: [&str; 12] = ["gba", "gbc", "gb", "nes", "snes", "md", "psx", "tgcd", "neogeo",
    "ngp", "ws", "wsv"];

/// Controls of a WonderSwan game made to be held upright.
pub const WS_UPRIGHT_SYSTEM: &str = "wsv";

pub fn console_buttons(system: &str) -> &'static [ConsoleButton] {
    match system {
        "gba" => &GBA,
        "snes" => &SNES,
        "md" => &MD,
        "psx" => &PSX,
        "tgcd" => &TGCD,
        "neogeo" => &NEOGEO,
        "ngp" => &NGP,
        "ws" => &WS,
        "wsv" => &WS_UPRIGHT,
        _ => &TWO_BUTTONS,
    }
}

/// Only the home consoles take a second player.
pub fn takes_port2(system: &str) -> bool { matches!(system, "nes" | "snes" | "md" | "psx" | "tgcd" | "neogeo") }

/// What X and Y do on a console without them (Game Boys, NES).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum XyRole {
    /// Original slot.: X is turbo A, Y turbo B.
    TurboAB,
    /// Y is a second A, X a second B.
    BA,
    Off,
}

impl XyRole {
    pub const ALL: [XyRole; 3] = [XyRole::TurboAB, XyRole::BA, XyRole::Off];
    pub fn label(self) -> &'static str {
        match self { XyRole::TurboAB => "Turbo A / B", XyRole::BA => "B / A", XyRole::Off => "None" }
    }
}

/// What L1 and R1 do on a console without them (Game Boy, Color, NES).
/// The first half is L1's, the second R1's.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum ShoulderRole { ScreenSize, States, TurboAB, AB, Palette, Shader, Off,
    /// L1 Rewind and R1 Fast Forward (held), and L2 / R2 take the screen
    /// size instead: the two pairs swapped (Andrew, 2026-11-26).
    Rewind,
    /// C / Z row only, on consoles with shoulder buttons: C and Z are the
    /// right and left triggers a fighting game puts its heavy attacks on.
    Triggers }

impl ShoulderRole {
    pub fn label(self) -> &'static str {
        match self {
            ShoulderRole::ScreenSize => "Screen Size",
            ShoulderRole::States => "Load / Save",
            ShoulderRole::TurboAB => "Turbo A / B",
            ShoulderRole::AB => "A / B",
            ShoulderRole::Palette => "Palette - / +",
            ShoulderRole::Shader => "Shader - / +",
            ShoulderRole::Off => "None",
            ShoulderRole::Rewind => "Rewind / Fast Forward",
            ShoulderRole::Triggers => "Shoulders",
        }
    }

    /// The C / Z row's label: C saves and Z loads, so Load / Save reads
    /// Save / Load there. The first half is still C's.
    pub fn cz_label(self, system: &str) -> &'static str {
        match self {
            ShoulderRole::States => "Save / Load",
            ShoulderRole::Triggers => if system == "psx" { "R2 / R1" } else { "R / L" },
            other => other.label(),
        }
    }

    /// The C / Z row's choices: L1 / R1's, but Rewind, which only L1 / R1
    /// can take.
    pub fn cz_choices(system: &str, port: usize) -> Vec<ShoulderRole> {
        // A PlayStation game takes no slot. shortcuts on C / Z.
        if system == "psx" { return vec![ShoulderRole::Triggers, ShoulderRole::Off]; }
        let others = Self::choices(system, port).iter().copied().filter(|r| *r != ShoulderRole::Rewind);
        cz_triggers(system).then_some(ShoulderRole::Triggers).into_iter().chain(others).collect()
    }

    /// slot.'s own shortcuts are Port 1's: the second player only gets buttons.
    pub fn choices(system: &str, port: usize) -> &'static [ShoulderRole] {
        use ShoulderRole::*;
        if port > 0 { return &[TurboAB, AB, Off]; }
        if system == "gb" { &[ScreenSize, States, TurboAB, AB, Palette, Shader, Rewind, Off] }
        else { &[ScreenSize, States, TurboAB, AB, Shader, Rewind, Off] }
    }
}

/// X / Y and L1 / R1 rows: on which systems they are spare.
pub fn spare_xy(system: &str) -> bool { matches!(system, "gba" | "gb" | "gbc" | "nes" | "tgcd" | "ngp") }
pub fn spare_shoulders(system: &str) -> bool { matches!(system, "gb" | "gbc" | "nes" | "tgcd" | "neogeo" | "ngp") }

/// C / Z row: not where the console's pad has C and Z itself (Mega Drive).
pub fn spare_cz(system: &str) -> bool { SYSTEMS.contains(&system) && system != "md" }

/// Consoles with shoulder buttons, where Z and C default to them: Z (top
/// row) is the heavy punch button and C (bottom row) the heavy kick button.
pub fn cz_triggers(system: &str) -> bool { matches!(system, "gba" | "snes" | "psx") }

/// A six-button pad's own Mega Drive buttons.
fn six_button_md(name: &str) -> Option<u16> {
    Some(match name {
        "A" => bit::A, "B" => bit::B, "C" => bit::C,
        "X" => bit::X, "Y" => bit::Y, "Z" => bit::Z,
        _ => return None,
    })
}

/// One port's choices at one level. Only what was changed there is kept.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct PortLayout {
    /// Console button name -> slot.'s button bit; 0 = none.
    pub binds: BTreeMap<String, u16>,
    pub xy: Option<XyRole>,
    pub shoulders: Option<ShoulderRole>,
    /// Append new fields after this one: saved Controls keys are append-only.
    pub cz: Option<ShoulderRole>,
}

impl PortLayout {
    fn is_empty(&self) -> bool {
        self.binds.is_empty() && self.xy.is_none() && self.shoulders.is_none() && self.cz.is_none()
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Layout { pub ports: [PortLayout; PORTS] }

impl Layout {
    fn is_empty(&self) -> bool { self.ports.iter().all(PortLayout::is_empty) }
}

/// Where a Controls page edits: a whole system, or one game of it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Scope { System(&'static str), Game { system: &'static str, game: String } }

impl Scope {
    pub fn system(&self) -> &'static str {
        match self { Scope::System(s) | Scope::Game { system: s, .. } => s }
    }
}

/// A port's controls as a game plays them: game, then system, then defaults.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Resolved {
    /// (slot.'s button bit, console button's core bit) for every bound button.
    pub pairs: Vec<(u16, u16)>,
    /// None where X and Y are console buttons, or play one.
    pub xy: Option<XyRole>,
    /// None where L1 and R1 are console buttons, or play one.
    pub shoulders: Option<ShoulderRole>,
    /// None where C and Z have no role, or play a console button.
    pub cz: Option<ShoulderRole>,
}

impl Resolved {
    /// The joypad the core reads from slot.'s buttons held on `frame`.
    pub fn apply(&self, slot: u16, frame: u32) -> u16 {
        let mut out = 0;
        for &(from, to) in &self.pairs {
            if slot & from != 0 { out |= to; }
        }
        // Original slot. turbo: on for three frames, off for three.
        let turbo_on = (frame / 3) % 2 == 0;
        let mut second = |held: u16, a: u16, b: u16, turbo: bool| {
            if turbo && !turbo_on { return; }
            if slot & held & a != 0 { out |= bit::A; }
            if slot & held & b != 0 { out |= bit::B; }
        };
        match self.xy {
            Some(XyRole::TurboAB) => second(bit::X | bit::Y, bit::X, bit::Y, true),
            Some(XyRole::BA) => second(bit::X | bit::Y, bit::Y, bit::X, false),
            _ => {}
        }
        match self.shoulders {
            Some(ShoulderRole::TurboAB) => second(bit::L | bit::R, bit::L, bit::R, true),
            Some(ShoulderRole::AB) => second(bit::L | bit::R, bit::L, bit::R, false),
            _ => {}
        }
        match self.cz {
            Some(ShoulderRole::TurboAB) => second(bit::C | bit::Z, bit::C, bit::Z, true),
            Some(ShoulderRole::AB) => second(bit::C | bit::Z, bit::C, bit::Z, false),
            _ => {}
        }
        out
    }
}

impl Controls {
    fn layout(&self, scope: &Scope) -> Option<&Layout> {
        match scope {
            Scope::System(system) => self.systems.get(*system),
            Scope::Game { game, .. } => self.games.get(game),
        }
    }

    fn layout_mut(&mut self, scope: &Scope) -> &mut Layout {
        match scope {
            Scope::System(system) => self.systems.entry((*system).to_owned()).or_default(),
            Scope::Game { game, .. } => self.games.entry(game.clone()).or_default(),
        }
    }

    fn tidy(&mut self) {
        self.systems.retain(|_, layout| !layout.is_empty());
        self.games.retain(|_, layout| !layout.is_empty());
    }

    /// The levels under `scope`, most precise first: a game's page shows
    /// what the system gives it.
    fn levels(&self, scope: &Scope, port: usize) -> Vec<&PortLayout> {
        let mut levels = Vec::new();
        if let Scope::Game { game, .. } = scope {
            if let Some(layout) = self.games.get(game) { levels.push(&layout.ports[port]); }
        }
        if let Some(layout) = self.systems.get(scope.system()) { levels.push(&layout.ports[port]); }
        levels
    }

    /// The slot. button playing console button `index`, and whether this
    /// very level chose it.
    pub fn bind(&self, scope: &Scope, port: usize, index: usize) -> (u16, bool) {
        let button = console_buttons(scope.system())[index];
        let own = self.layout(scope).and_then(|l| l.ports[port].binds.get(button.name)).copied();
        if let Some(slot) = own { return (slot, true); }
        let below = self.levels(scope, port).into_iter()
            .find_map(|level| level.binds.get(button.name).copied());
        (below.unwrap_or_else(|| self.default_bind(scope, port, button)), false)
    }

    /// What plays `button` when no level chose: a six-button pad's Mega
    /// Drive buttons are its own, unless a level gave that key to another
    /// console button, which keeps it.
    fn default_bind(&self, scope: &Scope, port: usize, button: ConsoleButton) -> u16 {
        if scope.system() != "md" || !self.six.0[port] { return button.slot; }
        let Some(six) = six_button_md(button.name) else { return button.slot };
        // Each console button's choice, the most precise level first.
        let chosen = |name: &str| self.levels(scope, port).into_iter()
            .find_map(|level| level.binds.get(name).copied());
        let others: Vec<&ConsoleButton> = console_buttons("md").iter()
            .filter(|b| b.name != button.name).collect();
        let taken = |slot: u16| others.iter().any(|b| chosen(b.name) == Some(slot));
        // Another untouched button's own six-button key is not a fallback.
        let spoken_for = |slot: u16| others.iter()
            .any(|b| chosen(b.name).is_none() && six_button_md(b.name) == Some(slot));
        if !taken(six) { six }
        else if !taken(button.slot) && !spoken_for(button.slot) { button.slot }
        else { 0 }
    }

    /// Console button `index` <- slot.'s button `slot`. A console button
    /// already played by `slot` takes this one's old button: no slot.
    /// button plays two console buttons.
    pub fn map_console(&mut self, scope: &Scope, port: usize, index: usize, slot: u16) {
        let buttons = console_buttons(scope.system());
        let (old, _) = self.bind(scope, port, index);
        let other = (0..buttons.len())
            .find(|&i| i != index && self.bind(scope, port, i).0 == slot);
        let layout = &mut self.layout_mut(scope).ports[port];
        if let Some(other) = other { layout.binds.insert(buttons[other].name.to_owned(), old); }
        layout.binds.insert(buttons[index].name.to_owned(), slot);
        self.tidy();
    }

    pub fn clear_console(&mut self, scope: &Scope, port: usize, index: usize) {
        let name = console_buttons(scope.system())[index].name;
        self.layout_mut(scope).ports[port].binds.insert(name.to_owned(), 0);
        self.tidy();
    }

    /// X / Y and L1 / R1 at this level: (role, chosen here). `default_xy`
    /// is the old X/Y Buttons setting, which still decides until changed.
    pub fn xy(&self, scope: &Scope, port: usize, default_xy: XyRole) -> (XyRole, bool) {
        if let Some(role) = self.layout(scope).and_then(|l| l.ports[port].xy) { return (role, true); }
        let below = self.levels(scope, port).into_iter().find_map(|level| level.xy);
        (below.unwrap_or(default_xy), false)
    }

    pub fn shoulders(&self, scope: &Scope, port: usize) -> (ShoulderRole, bool) {
        if let Some(role) = self.layout(scope).and_then(|l| l.ports[port].shoulders) { return (role, true); }
        let below = self.levels(scope, port).into_iter().find_map(|level| level.shoulders);
        // Port 1 rewinds / fast-forwards on L1 / R1 where the console has no
        // shoulders (Andrew, 2026-11-27); the screen size moves to L2 / R2.
        let default = if port > 0 { ShoulderRole::Off }
            else if spare_shoulders(scope.system()) { ShoulderRole::Rewind }
            else { ShoulderRole::ScreenSize };
        let role = below.unwrap_or(default);
        // A role the port can't have (Palette on Port 2): back to the default.
        let fits = ShoulderRole::choices(scope.system(), port).contains(&role);
        (if fits { role } else { default }, false)
    }

    /// C / Z: the shoulder buttons where the console has them, else None,
    /// until a page chooses.
    pub fn cz(&self, scope: &Scope, port: usize) -> (ShoulderRole, bool) {
        let choices = ShoulderRole::cz_choices(scope.system(), port);
        let fit = |role| if choices.contains(&role) { role } else { ShoulderRole::Off };
        if let Some(role) = self.layout(scope).and_then(|l| l.ports[port].cz) { return (fit(role), true); }
        let below = self.levels(scope, port).into_iter().find_map(|level| level.cz);
        let default = if cz_triggers(scope.system()) { ShoulderRole::Triggers } else { ShoulderRole::Off };
        (below.map_or(default, fit), false)
    }

    pub fn cycle_cz(&mut self, scope: &Scope, port: usize, right: bool) {
        let (now, _) = self.cz(scope, port);
        let all = ShoulderRole::cz_choices(scope.system(), port);
        let at = all.iter().position(|r| *r == now).unwrap_or(0);
        let next = all[if right { (at + 1) % all.len() } else { (at + all.len() - 1) % all.len() }];
        self.layout_mut(scope).ports[port].cz = Some(next);
        self.tidy();
    }

    pub fn cycle_xy(&mut self, scope: &Scope, port: usize, right: bool, default_xy: XyRole) {
        let (now, _) = self.xy(scope, port, default_xy);
        let all = XyRole::ALL;
        let at = all.iter().position(|r| *r == now).unwrap_or(0);
        let next = all[if right { (at + 1) % all.len() } else { (at + all.len() - 1) % all.len() }];
        self.layout_mut(scope).ports[port].xy = Some(next);
        self.tidy();
    }

    pub fn cycle_shoulders(&mut self, scope: &Scope, port: usize, right: bool) {
        let (now, _) = self.shoulders(scope, port);
        let all = ShoulderRole::choices(scope.system(), port);
        let at = all.iter().position(|r| *r == now).unwrap_or(0);
        let next = all[if right { (at + 1) % all.len() } else { (at + all.len() - 1) % all.len() }];
        self.layout_mut(scope).ports[port].shoulders = Some(next);
        self.tidy();
    }

    /// A port of this level back to what the level below gives it.
    pub fn reset_layout(&mut self, scope: &Scope, port: usize) {
        self.layout_mut(scope).ports[port] = PortLayout::default();
        self.tidy();
    }

    /// Every level of a game removed (in-game Controls > Reset to Default).
    pub fn reset_game(&mut self, game: &str) { self.games.remove(game); }

    /// What a port plays in a game of `system` (`game`: its key, if any).
    pub fn resolve(&self, system: &'static str, game: Option<&str>, port: usize,
                   default_xy: XyRole) -> Resolved {
        let scope = match game {
            Some(game) => Scope::Game { system, game: game.to_owned() },
            None => Scope::System(system),
        };
        let buttons = console_buttons(system);
        let mut pairs: Vec<(u16, u16)> = (0..buttons.len())
            .map(|i| (self.bind(&scope, port, i).0, buttons[i].core))
            .filter(|&(slot, _)| slot != 0)
            .collect();
        let used = |b: u16| pairs.iter().any(|&(slot, _)| slot & b != 0);
        let xy = (spare_xy(system) && !used(bit::X | bit::Y))
            .then(|| self.xy(&scope, port, default_xy).0);
        let shoulders = (spare_shoulders(system) && !used(bit::L | bit::R))
            .then(|| self.shoulders(&scope, port).0);
        // A shortcut takes C and Z together; as shoulders, the one the player
        // did not map elsewhere keeps working.
        let cz = spare_cz(system).then(|| self.cz(&scope, port).0)
            .filter(|role| *role != ShoulderRole::Off)
            .filter(|role| if *role == ShoulderRole::Triggers { !(used(bit::C) && used(bit::Z)) }
                else { !used(bit::C | bit::Z) });
        // SNES and GBA: Z and C are a second L and R. A PlayStation's are
        // turned into R1 / R2 as the keys arrive (their bits are L3 / R3).
        if cz == Some(ShoulderRole::Triggers) && system != "psx" {
            let free: Vec<(u16, u16)> = [(bit::Z, bit::L), (bit::C, bit::R)].into_iter()
                .filter(|&(from, _)| !pairs.iter().any(|&(slot, _)| slot == from)).collect();
            pairs.extend(free);
        }
        Resolved { pairs, xy, shoulders, cz }
    }
}

/// A row of a system's (or a game's) Port page.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LayoutRow { Button(usize), Xy, Cz, Shoulders, Reset }

/// `six_buttons`: a controller with C and Z is connected.
pub fn layout_rows(system: &str, six_buttons: bool) -> Vec<LayoutRow> {
    let mut rows: Vec<LayoutRow> = (0..console_buttons(system).len()).map(LayoutRow::Button).collect();
    if spare_xy(system) { rows.push(LayoutRow::Xy); }
    if six_buttons && spare_cz(system) { rows.push(LayoutRow::Cz); }
    if spare_shoulders(system) { rows.push(LayoutRow::Shoulders); }
    rows.push(LayoutRow::Reset);
    rows
}

// ---------------------------------------------------------------------------
// Settings > Controls > Hotkeys: slot.'s shortcuts, Port 1's only. A hotkey
// is the Hotkey Button + a key, or a key alone. Global, never per game.

/// What a hotkey does.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub enum Action {
    GameMenu, Screen, SaveEject, Multiplayer, SaveState, LoadState, FastForward, Rewind,
    ShaderPrev, ShaderNext, Color, PalettePrev, PaletteNext,
    Bigger, Smaller, RunAheadDown, RunAheadUp, SunDown, SunUp,
    /// The screen as shown, into Pictures/Screenshots (Siham 2026-11-09).
    Screenshot,
}

impl Action {
    pub const ALL: [Action; 20] = [
        Action::GameMenu, Action::Screen, Action::SaveEject, Action::Multiplayer, Action::SaveState,
        Action::LoadState, Action::Screenshot, Action::FastForward, Action::Rewind, Action::ShaderPrev,
        Action::ShaderNext, Action::Color, Action::PalettePrev, Action::PaletteNext,
        Action::Bigger, Action::Smaller, Action::RunAheadDown, Action::RunAheadUp,
        Action::SunDown, Action::SunUp,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Action::GameMenu => "Game Menu", Action::Screen => "Screen",
            Action::SaveEject => "Save and Eject",
            Action::Multiplayer => "Multiplayer", Action::SaveState => "Save State",
            Action::LoadState => "Load State", Action::FastForward => "Fast Forward",
            Action::Rewind => "Rewind", Action::ShaderPrev => "Previous Shader",
            Action::ShaderNext => "Next Shader", Action::Color => "Color Correction",
            Action::PalettePrev => "Previous Palette", Action::PaletteNext => "Next Palette",
            Action::Bigger => "Bigger Screen", Action::Smaller => "Smaller Screen",
            Action::RunAheadDown => "Run-Ahead -", Action::RunAheadUp => "Run-Ahead +",
            Action::SunDown => "Less Sun", Action::SunUp => "More Sun",
            Action::Screenshot => "Screenshot",
        }
    }

    /// slot.'s shortcuts until now, which stay the defaults; the Screen page
    /// took Hotkey + Y from Color Correction, which that page shows live
    /// (Siham 2026-11-06), so Color Correction has none until given one.
    pub fn default_combo(self) -> Option<Combo> {
        let with = |key| Combo { modifier: true, key };
        let alone = |key| Combo { modifier: false, key };
        Some(match self {
            Action::Color | Action::Screenshot => return None,
            Action::GameMenu => with(99), Action::Screen => with(100),
            Action::SaveEject => with(108),
            Action::Multiplayer => with(MODE), Action::SaveState => with(103),
            Action::LoadState => with(102), Action::FastForward => alone(105),
            Action::Rewind => alone(104), Action::ShaderPrev => with(97),
            Action::ShaderNext => with(96),
            Action::PalettePrev => with(104), Action::PaletteNext => with(105),
            Action::Bigger => with(19), Action::Smaller => with(20),
            Action::RunAheadDown => with(21), Action::RunAheadUp => with(22),
            Action::SunDown => alone(106), Action::SunUp => alone(107),
        })
    }

    /// Held down rather than pressed once: its release matters too.
    pub fn held(self) -> bool { matches!(self, Action::FastForward | Action::Rewind) }

    /// Fast Forward (R2), Rewind (L2) and the sun keep their keys.
    pub fn fixed(self) -> bool {
        matches!(self, Action::FastForward | Action::Rewind | Action::SunDown | Action::SunUp)
    }
}

/// Keys no game uses (L2, R2, L3, R3): the only ones a hotkey may have alone.
pub fn spare_key(key: i32) -> bool { matches!(key, 104..=107) }

/// The Hotkey Button (or none) + one key, as slot. reads them.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Combo { pub modifier: bool, pub key: i32 }

/// The Hotkey Button presets Left / Right step through: SELECT, then L3 and
/// R3 where the handheld has them. Map (A) takes any other allowed button.
pub const HOTKEY_BUTTONS: [i32; 3] = [109, 106, 107];

/// The buttons that can be the Hotkey Button: not the D-pad or A (menus need
/// them), L2 / R2 (Rewind and Fast Forward) or the slot. button.
pub fn hotkey_button_allowed(key: i32) -> bool { matches!(key, 97..=103 | 106..=109) }

fn yes() -> bool { true }

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Hotkeys {
    /// The Hotkey Button's key code (see hotkey_button()).
    pub button: i32,
    /// Changed hotkeys only; None = no hotkey for that action.
    pub binds: BTreeMap<Action, Option<Combo>>,
    /// The handheld has L3 and R3 (not saved: the runtime tells).
    #[serde(skip, default = "yes")]
    pub sticks: bool,
    /// A PlayStation game is playing: L2 and R2 are its buttons, Fast
    /// Forward and Rewind the Hotkey Button + R2 / L2 (not saved).
    #[serde(skip)]
    pub disc: bool,
    /// The game playing has L1 / R1 as Rewind / Fast Forward (Systems >
    /// Controls): those two keep L1 / R1 alone, and L2 / R2 size the screen
    /// (not saved).
    #[serde(skip)]
    pub shoulders: bool,
}

impl Default for Hotkeys {
    fn default() -> Self {
        Self { button: 109, binds: BTreeMap::new(), sticks: true, disc: false, shoulders: false }
    }
}

/// A key's name in a hotkey: slot.'s own button names.
pub fn hotkey_key_name(key: i32) -> &'static str {
    match key {
        MODE => "slot.",
        19 => "Up", 20 => "Down", 21 => "Left", 22 => "Right",
        _ => BUTTONS.iter().find(|(_, code)| *code == key).map_or("?", |(name, _)| name),
    }
}

impl Hotkeys {
    /// Nothing changed: slot.'s shortcuts run exactly as they always have.
    pub fn is_default(&self) -> bool { self.hotkey_button() == 109 && self.binds.is_empty() }

    /// The Hotkey Button in use: SELECT unless L3 or R3 was chosen and exists.
    pub fn hotkey_button(&self) -> i32 {
        let present = self.sticks || !matches!(self.button, 106 | 107);
        if present && hotkey_button_allowed(self.button) { self.button } else { 109 }
    }

    /// The Hotkey Button <- `key`, pressed while mapping it. False: that
    /// button can't be the Hotkey Button.
    pub fn set_button(&mut self, key: i32) -> bool {
        if !hotkey_button_allowed(key) { return false; }
        self.button = key;
        true
    }

    /// L3 and R3 set the sun alone (unless one is the Hotkey Button).
    fn sun_alone(&self) -> bool {
        self.sticks && !matches!(self.hotkey_button(), 106 | 107)
    }

    /// Every way a fixed action is pressed. The sun is always also the
    /// Hotkey Button + L2 / R2, which only Boktai reads that way.
    fn fixed_combos(&self, action: Action) -> Vec<Combo> {
        let with = |key| Combo { modifier: true, key };
        let alone = |key| Combo { modifier: false, key };
        match action {
            Action::FastForward if self.disc => vec![with(105)],
            Action::Rewind if self.disc => vec![with(104)],
            Action::FastForward if self.shoulders => vec![alone(103)],
            Action::Rewind if self.shoulders => vec![alone(102)],
            Action::FastForward => vec![alone(105)],
            Action::Rewind => vec![alone(104)],
            Action::SunDown if self.sun_alone() => vec![alone(106), with(104)],
            Action::SunUp if self.sun_alone() => vec![alone(107), with(105)],
            Action::SunDown => vec![with(104)],
            Action::SunUp => vec![with(105)],
            _ => Vec::new(),
        }
    }

    /// The hotkey of an action that can be changed, if it has one now.
    pub fn combo(&self, action: Action) -> Option<Combo> {
        if action.fixed() { return self.fixed_combos(action).first().copied(); }
        let combo = self.binds.get(&action).copied().unwrap_or(self.default_combo(action))?;
        let usable = combo.key != self.hotkey_button()
            && (combo.modifier || (spare_key(combo.key) && self.fixed_alone(combo.key).is_none()));
        usable.then_some(combo)
    }

    /// The fixed action a key alone belongs to (R2, L2, and L3 / R3).
    fn fixed_alone(&self, key: i32) -> Option<Action> {
        [Action::FastForward, Action::Rewind, Action::SunDown, Action::SunUp].into_iter()
            .find(|a| self.fixed_combos(*a).contains(&Combo { modifier: false, key }))
    }

    /// The action a key starts. In Boktai the sun comes first; elsewhere a
    /// hotkey that shares the sun's Hotkey Button + L2 / R2 wins.
    pub fn action_for(&self, modifier_held: bool, key: i32, boktai: bool) -> Option<Action> {
        let pressed = Combo { modifier: modifier_held, key };
        let fixed = |a: &Action| a.fixed() && self.fixed_combos(*a).contains(&pressed);
        let sun = |a: &Action| matches!(a, Action::SunDown | Action::SunUp);
        let all = Action::ALL;
        all.iter().find(|a| boktai && sun(a) && fixed(a))
            .or_else(|| all.iter().find(|a| !sun(a) && fixed(a)))
            .or_else(|| all.iter().find(|a| !a.fixed() && self.combo(**a) == Some(pressed)))
            .or_else(|| all.iter().find(|a| fixed(a)))
            .copied()
    }

    /// The hotkey for a key pressed while mapping. Game buttons always go
    /// with the Hotkey Button; L2, R2, L3 and R3 only if it was held.
    pub fn combo_for_key(&self, modifier_held: bool, key: i32) -> Combo {
        Combo { modifier: modifier_held || !spare_key(key), key }
    }

    /// `action` <- `combo`. Err: a fixed action owns that key alone.
    /// Ok(Some): another action lost it.
    pub fn set(&mut self, action: Action, combo: Combo) -> Result<Option<Action>, Action> {
        if action.fixed() { return Err(action); }
        if !combo.modifier {
            if let Some(owner) = self.fixed_alone(combo.key) { return Err(owner); }
        }
        let other = Action::ALL.into_iter()
            .find(|a| *a != action && !a.fixed() && self.combo(*a) == Some(combo));
        if let Some(other) = other { self.put(other, None); }
        self.put(action, Some(combo));
        Ok(other)
    }

    pub fn clear(&mut self, action: Action) {
        if !action.fixed() { self.put(action, None); }
    }

    /// An action's default with this Hotkey Button: the one whose key the
    /// Hotkey Button took gets SELECT, free now, in its place (START as the
    /// Hotkey Button: Save and Eject is START + SELECT).
    fn default_combo(&self, action: Action) -> Option<Combo> {
        let button = self.hotkey_button();
        action.default_combo().map(|c| match c {
            Combo { modifier: true, key } if button != 109 && key == button =>
                Combo { modifier: true, key: 109 },
            c => c,
        })
    }

    fn put(&mut self, action: Action, combo: Option<Combo>) {
        if combo == self.default_combo(action) { self.binds.remove(&action); }
        else { self.binds.insert(action, combo); }
    }

    pub fn cycle_button(&mut self, right: bool) {
        let all: &[i32] = if self.sticks { &HOTKEY_BUTTONS } else { &HOTKEY_BUTTONS[..1] };
        let at = all.iter().position(|b| *b == self.hotkey_button()).unwrap_or(0);
        self.button = all[if right { (at + 1) % all.len() } else { (at + all.len() - 1) % all.len() }];
    }

    pub fn button_name(&self) -> &'static str { hotkey_key_name(self.hotkey_button()) }

    fn combo_text(&self, combo: Combo) -> String {
        let key = hotkey_key_name(combo.key);
        if combo.modifier { format!("{} + {key}", self.button_name()) } else { key.to_owned() }
    }

    /// "SELECT + R1", "R2 (hold)", "L3 or SELECT + L2", "None".
    pub fn label(&self, action: Action) -> String {
        if action.fixed() {
            let combos: Vec<String> = self.fixed_combos(action).into_iter()
                .map(|c| self.combo_text(c)).collect();
            let text = combos.join(" or ");
            return if action.held() { format!("{text} (hold)") } else { text };
        }
        self.combo(action).map_or_else(|| "None".into(), |c| self.combo_text(c))
    }
}

/// Rows of the Hotkeys page.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HotkeyRow { Button, Action(Action), Reset }

pub fn hotkey_rows() -> Vec<HotkeyRow> {
    let mut rows = vec![HotkeyRow::Button];
    rows.extend(Action::ALL.map(HotkeyRow::Action));
    rows.push(HotkeyRow::Reset);
    rows
}

#[cfg(not(slot_harness))]
mod file {
    use std::path::Path;
    use super::*;

    impl Controls {
        /// A missing or unreadable file is the defaults: controls must never
        /// keep a player out of slot.
        pub fn load(dir: &Path) -> Self {
            let Ok(bytes) = std::fs::read(dir.join(FILE)) else { return Controls::default() };
            let bytes = super::migrate_legacy(&bytes);
            if let Ok(controls) = serde_json::from_slice::<Controls>(&bytes) {
                return controls.sanitized();
            }
            // Some field doesn't fit: keep the rest, and a copy (review
            // 2026-11-29: a save used to write over the player's file).
            match crate::settings::lenient_from_slice::<Controls>(&bytes, &Controls::default()) {
                Some((controls, dropped)) => {
                    crate::settings::keep_unreadable(&dir.join(FILE), "Controls",
                        &format!("reset {}", dropped.join(", ")));
                    controls.sanitized()
                }
                None => {
                    crate::settings::keep_unreadable(&dir.join(FILE), "Controls", "using the defaults");
                    Controls::default()
                }
            }
        }

        pub fn save(&self, dir: &Path) -> std::io::Result<()> {
            std::fs::create_dir_all(dir)?;
            let bytes = serde_json::to_vec_pretty(self).map_err(std::io::Error::other)?;
            slot_store::atomic_write(&dir.join(FILE), &bytes)
        }
    }

    pub fn devices(json: &str) -> Vec<Device> {
        serde_json::from_str(json).unwrap_or_default()
    }
}
#[cfg(not(slot_harness))]
pub use file::devices;

/// Controls files of 3.0.3 to 3.0.13 kept a Face Buttons choice per pad
/// (`a_bottom`) and, from 3.0.10, the handheld's keys per controller mode
/// (`pads["builtin#<variant>"]`). Both are gone (the menus now follow the one
/// Swap Menu A/B switch). Read once: the handheld's own `a_bottom` (never an
/// external pad's) turns the switch on, so menus still confirm with the same
/// button; the first non-default per-mode key set becomes the plain `builtin`
/// entry (when it has none of its own) and every `builtin#<d>` entry is
/// collapsed, or renamed to `<d>` when that pad has no entry yet (a Thor or
/// Odin pad that Android lists as external keeps its keys). Key maps are
/// kept as they are (Face Buttons stored positions as binds), and the other
/// obsolete fields (`face_asked`, `own`, `not_own`...) are ignored by serde.
/// Bytes that are not a JSON object come back unchanged.
pub(crate) fn migrate_legacy(bytes: &[u8]) -> std::borrow::Cow<'_, [u8]> {
    use serde_json::Value;
    let Ok(mut root) = serde_json::from_slice::<Value>(bytes) else { return bytes.into() };
    let Some(top) = root.as_object_mut() else { return bytes.into() };
    let mut changed = false;
    let mut swap = false;
    let port1 = top.get("ports").and_then(Value::as_array)
        .and_then(|p| p.first()).and_then(Value::as_str).unwrap_or(BUILTIN).to_owned();
    if let Some(pads) = top.get_mut("pads").and_then(Value::as_object_mut) {
        let variants: Vec<String> = pads.keys().filter(|k| k.starts_with("builtin#")).cloned().collect();
        let non_default = |pad: &Value| {
            pad.get("binds").and_then(Value::as_object).is_some_and(|b| !b.is_empty())
                || pad.get("stick_off").and_then(Value::as_bool) == Some(true)
        };
        let a_bottom = |pad: Option<&Value>| {
            pad.and_then(|p| p.get("a_bottom")).and_then(Value::as_bool) == Some(true)
        };
        let chosen = variants.iter().find(|k| non_default(&pads[k.as_str()])).cloned();
        // The old Face Buttons answer counts only when it came from the
        // handheld's own entry: `builtin`, else the mode that becomes it, else
        // any mode, else Port 1's pad. An external pad that answered "A =
        // bottom" never turns the handheld's menus around.
        swap = if pads.contains_key(BUILTIN) {
            a_bottom(pads.get(BUILTIN))
        } else if let Some(k) = &chosen {
            a_bottom(pads.get(k.as_str()))
        } else if variants.iter().any(|k| a_bottom(pads.get(k.as_str()))) {
            true
        } else {
            a_bottom(pads.get(port1.as_str()))
        };
        if !pads.contains_key(BUILTIN) {
            if let Some(first) = &chosen {
                let pad = pads[first.as_str()].clone();
                pads.insert(BUILTIN.to_owned(), pad);
                changed = true;
            }
        }
        // A Thor or Odin pad that Android lists as external now arrives under
        // its own descriptor: its mode's keys follow it there.
        for key in &variants {
            let pad = pads.remove(key).unwrap_or(Value::Null);
            let descriptor = &key["builtin#".len()..];
            if !descriptor.is_empty() && !pads.contains_key(descriptor) && !pad.is_null() {
                pads.insert(descriptor.to_owned(), pad);
            }
            changed = true;
        }
    }
    if swap {
        top.insert("menu_swap_ab".to_owned(), Value::Bool(true));
        changed = true;
    }
    if !changed { return bytes.into(); }
    serde_json::to_vec(&root).map(Into::into).unwrap_or_else(|_| bytes.into())
}

impl Controls {
    /// A hand-edited file can't leave Port 1 empty or one controller on both.
    pub fn sanitized(mut self) -> Self {
        if self.ports[0].is_empty() { self.ports[0] = BUILTIN.to_owned(); }
        if self.ports[1] == self.ports[0] { self.ports[1].clear(); }
        // One-time repair of ports a rescan-emptied controller list could have swapped.
        // Only with Follow Menu Pad on (off, no press could have moved them). Keys, hotkeys
        // and the known pads stay; the next menu press from a pad takes Port 1 again.
        if self.ports_repaired < PORTS_REPAIR_VERSION {
            self.ports_repaired = PORTS_REPAIR_VERSION;
            if self.follow_menu_pad {
                self.ports = [BUILTIN.to_owned(), String::new()];
            }
        }
        // 2.1.0 let A be cleared, which locked its players out of the menus.
        for pad in self.pads.values_mut() { pad.keep_essentials(); }
        // Every other controller stays known, even with default keys: a
        // known controller never takes Port 2 by itself again.
        if self.pads.get(BUILTIN).is_some_and(Pad::is_default) { self.pads.remove(BUILTIN); }
        self
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn clearing_port_2_leaves_port_1_alone() {
        let mut c = Controls::default();
        c.assign(1, "pad");
        c.clear_port(1);
        c.clear_port(0);
        assert_eq!(c.on_port(1), None);
        assert_eq!(c.on_port(0), Some(BUILTIN));
    }

    use super::*;

    const PAD: &str = "8bitdo";

    #[test]
    fn a_new_install_plays_exactly_as_before() {
        let controls = Controls::default();
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert_eq!(controls.on_port(1), None);
        for (_, code) in BUTTONS {
            assert_eq!(controls.slot_code(BUILTIN, code, false), Some(code));
        }
        assert_eq!(controls.slot_code(BUILTIN, MODE, false), Some(MODE));
        assert_eq!(controls.slot_code(BUILTIN, 98, false), Some(98), "BUTTON_C is slot.'s C");
        assert_eq!(controls.slot_code(BUILTIN, 101, false), Some(101), "BUTTON_Z is slot.'s Z");
        assert_eq!(controls.slot_code(BUILTIN, 188, false), None, "Button 1 isn't a slot. button");
    }

    #[test]
    fn mapping_a_key_already_used_swaps_the_two_buttons() {
        let mut pad = Pad::default();
        pad.map(4, 97); // A <- the B key
        assert_eq!(pad.bind(4), Some(97));
        assert_eq!(pad.bind(5), Some(96), "B takes A's old key");
        assert_eq!(pad.button_for(96), Some(5));
        pad.map(4, 96);
        pad.map(5, 97);
        assert!(pad.is_default(), "mapping back to the defaults keeps nothing");
    }

    #[test]
    fn a_cleared_button_has_no_key_and_mapping_it_elsewhere_frees_nothing() {
        let mut pad = Pad::default();
        pad.clear(6);
        assert_eq!(pad.bind(6), None);
        assert_eq!(pad.button_for(99), None, "the X key does nothing now");
        pad.map(7, 99); // Y <- the X key: X had no key, so it stays empty
        assert_eq!(pad.bind(7), Some(99));
        assert_eq!(pad.bind(6), None);
    }

    #[test]
    fn a_up_and_down_can_never_be_left_without_a_key() {
        let mut pad = Pad::default();
        for button in ESSENTIAL {
            assert!(!pad.clear(button), "{} can't be cleared", BUTTONS[button].0);
            assert!(pad.bind(button).is_some());
        }
        assert!(pad.clear(7), "Y can");
        assert!(!pad.map(7, 96), "Y has no key to give A for its own");
        assert_eq!((pad.bind(4), pad.bind(7)), (Some(96), None));
        assert!(pad.map(7, 100));
        assert!(pad.map(7, 96), "with a key of its own Y swaps with A");
        assert_eq!((pad.bind(4), pad.bind(7)), (Some(100), Some(96)));
        assert!(pad.map(4, 96) && pad.map(4, 103), "A itself can move to any key");
        assert_eq!(pad.bind(4), Some(103));
    }

    #[test]
    fn a_saved_controller_without_a_gets_it_back_on_load() {
        // What 2.1.0 could save: A cleared, and then the A key given to X.
        let json = r#"{"pads":{"builtin":{"binds":{"A":0,"X":96,"Down":0}}}}"#;
        let controls = serde_json::from_str::<Controls>(json).unwrap().sanitized();
        let pad = controls.pad(BUILTIN);
        assert_eq!(pad.bind(4), Some(96), "A has its key again");
        assert_eq!(pad.bind(6), None, "X gave it back");
        assert_eq!(pad.bind(1), Some(20), "Down too");
        assert_eq!(controls.slot_code(BUILTIN, 96, false), Some(96));
        let fine = Controls::default().sanitized();
        assert_eq!(fine, Controls::default(), "nothing changes for everyone else");
    }

    #[test]
    fn mapping_follows_the_controller_not_the_port() {
        let mut controls = Controls::default();
        controls.assign(1, PAD);
        controls.pad_mut(PAD).map(4, 97);
        controls.assign(0, PAD);
        assert_eq!(controls.on_port(0), Some(PAD));
        assert_eq!(controls.on_port(1), Some(BUILTIN), "the two controllers swapped");
        assert_eq!(controls.slot_code(PAD, 97, false), Some(96));
        assert_eq!(controls.slot_code(BUILTIN, 97, false), Some(97));
    }

    #[test]
    fn port_one_is_never_left_empty() {
        let mut controls = Controls::default();
        controls.assign(1, BUILTIN);
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert_eq!(controls.on_port(1), None);
        let mut hand_edited = Controls::default();
        hand_edited.ports = [String::new(), PAD.into()];
        let fixed = hand_edited.sanitized();
        assert_eq!(fixed.on_port(0), Some(BUILTIN));
        assert_eq!(fixed.on_port(1), Some(PAD));
    }

    #[test]
    fn cycling_port_two_goes_round_the_same_stops_both_ways() {
        let mut controls = Controls::default();
        let connected = vec![BUILTIN.to_owned(), PAD.to_owned(), "pro".to_owned()];
        assert_eq!(controls.candidates(1, &connected),
            vec!["".to_owned(), PAD.into(), "pro".into(), BUILTIN.into()]);
        controls.cycle(1, true, &connected);
        assert_eq!(controls.on_port(1), Some(PAD));
        controls.cycle(1, true, &connected);
        assert_eq!(controls.on_port(1), Some("pro"));
        controls.cycle(1, true, &connected);
        assert_eq!(controls.on_port(1), Some(BUILTIN), "taken from Port 1 by swapping");
        assert_eq!(controls.on_port(0), Some("pro"));
        controls.cycle(1, true, &connected);
        assert_eq!(controls.on_port(1), None, "then None, never a short loop");
        assert_eq!(controls.candidates(0, &connected)[0], BUILTIN, "Port 1 lists the handheld first");
    }

    #[test]
    fn port_two_takes_the_handhelds_controls_only_if_port_one_has_another() {
        let mut alone = Controls::default();
        alone.cycle(1, false, &[BUILTIN.into()]);
        assert_eq!(alone.on_port(0), Some(BUILTIN));
        assert_eq!(alone.on_port(1), None, "nothing else could take Port 1");
        let mut two = Controls::default();
        two.cycle(1, false, &[BUILTIN.into(), PAD.into()]);
        assert_eq!(two.on_port(1), Some(BUILTIN));
        assert_eq!(two.on_port(0), Some(PAD));
    }

    #[test]
    fn a_controller_that_is_off_stays_on_its_port() {
        let mut controls = Controls::default();
        controls.assign(1, PAD);
        assert!(controls.candidates(1, &[BUILTIN.into()]).contains(&PAD.to_owned()));
        controls.cycle(1, false, &[BUILTIN.into()]);
        assert_eq!(controls.on_port(1), None);
    }

    #[test]
    fn the_first_bluetooth_controller_takes_a_free_port_two() {
        let mut controls = Controls::default();
        assert!(!controls.claim_free_port(BUILTIN));
        assert!(controls.claim_free_port(PAD));
        assert_eq!(controls.on_port(1), Some(PAD));
        assert!(!controls.claim_free_port("pro"), "Port 2 is taken");
    }

    #[test]
    fn menu_follow_runs_before_claim_free_port_and_moves_the_handheld_to_port_two() {
        let mut controls = Controls::default();
        let connected = vec![BUILTIN.into(), PAD.into()];
        assert!(controls.follow_menu_pad);
        assert!(controls.follow_menu_pad(PAD, &connected, 0));
        assert_eq!(controls.on_port(0), Some(PAD));
        assert_eq!(controls.on_port(1), Some(BUILTIN));
        assert!(!controls.claim_free_port(PAD), "follow already met and placed the pad");
    }

    #[test]
    fn menu_follow_off_keeps_claim_free_port_exactly_as_3_0_15() {
        let mut controls = Controls::default();
        controls.follow_menu_pad = false;
        let connected = vec![BUILTIN.into(), PAD.into()];
        assert!(!controls.follow_menu_pad(PAD, &connected, 0));
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert!(controls.claim_free_port(PAD), "the old first-seen rule still runs next");
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert_eq!(controls.on_port(1), Some(PAD));
    }

    #[test]
    fn a_game_pause_controls_page_listen_multiplayer_or_stick_press_never_follows() {
        let menu = Moment { playing: false, second_player: false };
        let game = Moment { playing: true, second_player: true };
        assert!(follow_menu_button(menu, false, false, false, false, false));
        for (moment, game_loaded, controls_page, listening, multiplayer, stick) in [
            (game, true, false, false, false, false),
            (menu, false, false, true, false, false),
            (menu, false, false, false, true, false),
            (menu, false, false, false, false, true),
            // A paused game: a menu is up, but the game is still loaded.
            (menu, true, false, false, false, false),
            // Settings > Controls and its pages, from the shelf.
            (menu, false, true, false, false, false),
        ] {
            let mut controls = Controls::default();
            let before = controls.clone();
            let connected = vec![BUILTIN.into(), PAD.into()];
            if follow_menu_button(moment, game_loaded, controls_page, listening, multiplayer, stick) {
                controls.follow_menu_pad(PAD, &connected, 0);
            }
            assert_eq!(controls, before, "the ineligible press changes no port");
        }
    }

    #[test]
    fn menu_follow_never_displaces_a_deliberate_port_two_choice() {
        let mut controls = Controls::default();
        controls.assign(0, "old-p1");
        controls.assign(1, "deliberate-p2");
        let connected = vec!["old-p1".into(), "deliberate-p2".into(), PAD.into()];
        assert!(controls.follow_menu_pad(PAD, &connected, 0));
        assert_eq!(controls.on_port(0), Some(PAD));
        assert_eq!(controls.on_port(1), Some("deliberate-p2"));
        assert_eq!(controls.port_of("old-p1"), None, "old Port 1 still works in menus, on no port");
    }

    #[test]
    fn a_port_two_pad_takes_port_one_and_the_old_owner_swaps_to_port_two() {
        let mut controls = Controls::default();
        controls.assign(0, "old-p1");
        controls.assign(1, PAD);
        let connected = vec!["old-p1".into(), PAD.into()];
        assert!(controls.follow_menu_pad(PAD, &connected, 0));
        assert_eq!(controls.on_port(0), Some(PAD));
        assert_eq!(controls.on_port(1), Some("old-p1"), "a swap: the old Port 1 owner keeps a port");
    }

    #[test]
    fn the_handhelds_controls_keep_a_port_when_a_port_two_pad_takes_port_one() {
        // 4c37cbd's symptom: the handheld's own controls on no port, dead in game.
        let mut controls = Controls::default();
        assert!(controls.claim_free_port(PAD));
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some(BUILTIN), Some(PAD)));
        let connected = vec![BUILTIN.into(), PAD.into()];
        assert!(controls.follow_menu_pad(PAD, &connected, 0));
        assert_eq!(controls.on_port(0), Some(PAD));
        assert_eq!(controls.port_of(BUILTIN), Some(1), "the built-in pad is Player 2, not off");
        // And back: the two keep swapping, nobody is ever left off.
        assert!(controls.follow_menu_pad(BUILTIN, &connected, FOLLOW_COOLDOWN_MS));
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some(BUILTIN), Some(PAD)));
    }

    #[test]
    fn the_handhelds_menu_press_takes_port_one_back() {
        let mut controls = Controls::default();
        controls.assign(0, PAD);
        let connected = vec![BUILTIN.into(), PAD.into()];
        assert!(controls.follow_menu_pad(BUILTIN, &connected, 0));
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert_eq!(controls.on_port(1), Some(PAD), "Port 2 was empty before the press");
        assert!(!controls.follow_menu_pad(BUILTIN, &connected, 0), "already Port 1: no change");
        assert!(!controls.follow_menu_pad(PAD, &[BUILTIN.into()], 10_000), "a disconnected pad cannot follow");
    }

    #[test]
    fn the_handhelds_own_controls_take_port_one_back_even_when_android_does_not_list_them() {
        let mut controls = Controls::default();
        let listed = vec!["xbox-fp".to_owned()];
        assert!(controls.follow_menu_pad("xbox-fp", &listed, 0));
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some("xbox-fp"), Some(BUILTIN)));
        assert!(!controls.follow_menu_pad(BUILTIN, &listed, 1), "within 3 s of the pad's press: no");
        assert!(controls.follow_menu_pad(BUILTIN, &listed, FOLLOW_COOLDOWN_MS), "then yes, unlisted or not");
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some(BUILTIN), Some("xbox-fp")));
    }

    #[test]
    fn port_one_stays_put_while_its_controller_pressed_a_menu_button_in_the_last_3_s() {
        // One handheld listed twice (the Thor's "Xbox" pad and its gpio keys):
        // presses arriving from both must not swap Port 1 press by press.
        let mut controls = Controls::default();
        controls.assign(0, "a");
        let connected = vec!["a".into(), "b".into()];
        let t = 50_000;
        assert!(!controls.follow_menu_pad("a", &connected, t), "A already has Port 1");
        assert!(!controls.follow_menu_pad("b", &connected, t + 1), "A pressed 1 ms ago");
        assert!(!controls.follow_menu_pad("b", &connected, t + FOLLOW_COOLDOWN_MS - 1));
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some("a"), None));
        assert!(controls.follow_menu_pad("b", &connected, t + FOLLOW_COOLDOWN_MS), "3 s on: B follows");
        assert_eq!((controls.on_port(0), controls.on_port(1)), (Some("b"), Some("a")));
        // B pressed just now, so A's press right after moves nothing back.
        assert!(!controls.follow_menu_pad("a", &connected, t + FOLLOW_COOLDOWN_MS + 500));
        assert_eq!(controls.on_port(0), Some("b"));
        // The presses are not a setting: never saved, never compared.
        let saved = serde_json::to_string(&controls).unwrap();
        assert!(!saved.contains("menu_presses"));
        assert_eq!(serde_json::from_str::<Controls>(&saved).unwrap(), controls);
    }

    #[test]
    fn follow_the_controller_i_use_is_append_only_and_defaults_on_when_loading() {
        let old = br#"{"ports":["builtin",""],"pads":{},"menu_swap_ab":true}"#;
        let mut controls: Controls = serde_json::from_slice(&migrate_legacy(old)).unwrap();
        assert!(controls.follow_menu_pad, "a 3.0.15 file has no key, so the new default is ON");
        assert!(controls.menu_swap_ab, "the existing setting still migrates unchanged");
        controls.follow_menu_pad = false;
        let saved = serde_json::to_vec(&controls).unwrap();
        let follow_at = saved.windows(b"follow_menu_pad".len()).rposition(|w| w == b"follow_menu_pad").unwrap();
        let sticks_at = saved.windows(b"builtin_sticks".len()).rposition(|w| w == b"builtin_sticks").unwrap();
        assert!(follow_at > sticks_at, "the new saved key is appended after the existing fields");
        let loaded: Controls = serde_json::from_slice(&saved).unwrap();
        assert!(!loaded.follow_menu_pad, "an explicit OFF survives a save/load round trip");
        controls.reset_all();
        assert!(controls.follow_menu_pad, "Reset to Default restores the default ON");
    }

    #[test]
    fn a_controller_set_aside_never_takes_port_two_again() {
        let mut controls = Controls::default();
        assert!(controls.claim_free_port(PAD));
        controls.cycle(1, false, &[BUILTIN.into(), PAD.into()]);
        assert_eq!(controls.on_port(1), None, "the player chose None");
        assert!(!controls.claim_free_port(PAD), "its next button doesn't undo that");
        // Nor after slot. restarts.
        let mut reloaded = controls.clone().sanitized();
        assert!(!reloaded.claim_free_port(PAD));
        // A controller only ever picked by hand is known too.
        let mut picked = Controls::default();
        picked.assign(1, "pro");
        picked.cycle(1, false, &[BUILTIN.into(), "pro".into()]);
        assert!(!picked.claim_free_port("pro"));
    }

    #[test]
    fn port_two_plays_only_in_games_that_take_a_second_player() {
        let menus = Moment { playing: false, second_player: false };
        let nes = Moment { playing: true, second_player: true };
        let gba = Moment { playing: true, second_player: false };
        assert_eq!(sink(Some(1), 96, nes), Sink::Port2(96));
        assert_eq!(sink(Some(1), 96, gba), Sink::Nowhere);
        assert_eq!(sink(Some(1), 96, menus), Sink::Slot(96), "menus answer Port 2");
        assert_eq!(sink(Some(1), MODE, menus), Sink::Nowhere, "Port 2 can't eject");
        assert_eq!(sink(Some(0), 96, nes), Sink::Slot(96));
        assert_eq!(sink(None, MODE, nes), Sink::Slot(MODE), "the handheld keeps its slot. button");
        assert_eq!(sink(None, 96, nes), Sink::Nowhere);
        assert_eq!(sink(None, 96, menus), Sink::Slot(96));
    }

    #[test]
    fn a_release_goes_where_its_press_went() {
        let mut held = Held::default();
        held.press(7, 96, Sink::Port2(96));
        assert_eq!(held.release(7, 96), Some(Sink::Port2(96)));
        assert_eq!(held.release(7, 96), None, "an unseen press is ignored");
        held.press(7, 96, Sink::Slot(96));
        held.press(7, 97, Sink::Port2(97));
        held.press(8, 96, Sink::Slot(96));
        let mut dropped = held.drop_device(7);
        dropped.sort_by_key(|s| format!("{s:?}"));
        assert_eq!(dropped, vec![Sink::Port2(97), Sink::Slot(96)]);
        assert!(held.holds(8, 96));
    }

    #[test]
    fn the_stick_follows_the_d_pad_unless_it_is_off() {
        let mut controls = Controls::default();
        controls.pad_mut(PAD).map(0, 96); // Up <- the A key
        assert_eq!(controls.slot_code(PAD, 19, true), Some(19), "the stick's up is still Up");
        assert_eq!(controls.slot_code(PAD, 19, false), Some(96), "the D-pad's up key is now A");
        controls.pad_mut(PAD).stick_off = true;
        assert_eq!(controls.slot_code(PAD, 19, true), None);
    }

    #[test]
    fn old_files_get_their_ports_repaired_once() {
        let old = br#"{"ports":["builtin","xbox"],"pads":{"xbox":{"a_bottom":true}},"follow_menu_pad":true}"#;
        let loaded = serde_json::from_slice::<Controls>(old).unwrap().sanitized();
        assert_eq!(loaded.ports, [BUILTIN.to_owned(), String::new()]);
        assert!(loaded.pads.contains_key("xbox"), "the pad stays known");
        assert_eq!(loaded.ports_repaired, PORTS_REPAIR_VERSION);
        // A file saved after the repair keeps what the player chose.
        let mut chosen = loaded.clone();
        chosen.assign(0, "xbox");
        let again = serde_json::from_slice::<Controls>(&serde_json::to_vec(&chosen).unwrap())
            .unwrap().sanitized();
        assert_eq!(again.on_port(0), Some("xbox"));
        // Follow Menu Pad off: nothing could have moved the ports, so they stay.
        let off = br#"{"ports":["builtin","xbox"],"pads":{},"follow_menu_pad":false}"#;
        let kept = serde_json::from_slice::<Controls>(off).unwrap().sanitized();
        assert_eq!(kept.on_port(1), Some("xbox"));
    }

    #[test]
    fn reset_to_default_keeps_the_ports() {
        let mut controls = Controls::default();
        controls.assign(1, PAD);
        controls.pad_mut(PAD).map(4, 97);
        controls.pad_mut(BUILTIN).stick_off = true;
        controls.reset_all();
        assert_eq!(controls.on_port(1), Some(PAD));
        assert!(controls.pad(PAD).is_default());
        assert!(controls.pad(BUILTIN).is_default());
    }

    #[test]
    fn names_are_remembered_only_for_controllers_slot_keeps() {
        let mut controls = Controls::default();
        let device = Device { id: 9, name: "8BitDo SN30 Pro".into(), fp: PAD.into(), sticks: true, cz: false };
        assert!(!controls.remember(&device), "a controller on no port leaves no trace");
        controls.assign(1, PAD);
        assert!(controls.remember(&device));
        assert_eq!(controls.pad(PAD).name, "8BitDo SN30 Pro");
        assert!(!controls.remember(&device), "unchanged");
    }

    /// The Neo Geo name of the button a physical key plays on a calibrated pad.
    fn neogeo_name(pad: &Pad, key: i32) -> &'static str {
        let slot = [bit::UP, bit::DOWN, bit::LEFT, bit::RIGHT, bit::A, bit::B, bit::X, bit::Y,
            bit::L, bit::R, 0, 0, 0, 0, bit::SELECT, bit::START][pad.button_for(key).unwrap()];
        let layout = Controls::default().resolve("neogeo", None, 0, XyRole::TurboAB);
        let core = layout.apply(slot, 0);
        console_buttons("neogeo").iter().find(|b| b.core == core).unwrap().name
    }

    #[test]
    fn neogeo_diamond_is_a_bottom_b_right_c_left_d_top_on_every_pad() {
        // Nintendo-layout pad (KONKR): right sends A (96), bottom B (97), top X (99), left Y (100).
        let nintendo = Pad::default();
        assert_eq!([neogeo_name(&nintendo, 97), neogeo_name(&nintendo, 96),
            neogeo_name(&nintendo, 100), neogeo_name(&nintendo, 99)], ["A", "B", "C", "D"]);
        // Xbox-style pad (Thor, RG Rotate, Odin 3): bottom sends A (96), right B (97),
        // left X (99), top Y (100). Face Layout "Swap A-B X-Y" puts it on the same diamond.
        let mut xbox = Pad::default();
        assert!(!xbox.face_swapped());
        xbox.set_face_swapped(true);
        assert!(xbox.face_swapped());
        assert_eq!([neogeo_name(&xbox, 96), neogeo_name(&xbox, 97),
            neogeo_name(&xbox, 99), neogeo_name(&xbox, 100)], ["A", "B", "C", "D"]);
        // Start is Start, Select is Coin (Geolith: coin on MVS / Universe, P1 Select on AES).
        let pad = Pad::default();
        assert_eq!(neogeo_name(&pad, 108), "START");
        assert_eq!(neogeo_name(&pad, 109), "Coin");
    }

    #[test]
    fn old_controls_files_migrate_to_the_menu_swap() {
        // 3.0.3 to 3.0.9: Face Buttons per pad (a_bottom), the keys as binds.
        let v309 = r#"{"ports":["builtin",""],"pads":{
            "builtin":{"binds":{"A":97,"B":96},"stick_off":false,"face_asked":true,"a_bottom":true},
            "xbox":{"binds":{},"stick_off":true,"face_asked":true,"a_bottom":false}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(v309.as_bytes())).unwrap();
        assert!(c.menu_swap_ab, "a pad with a_bottom turns the global swap on");
        assert_eq!(c.pad(BUILTIN).binds.get("A"), Some(&97), "the key maps are kept");
        assert!(c.pad("xbox").stick_off);
        // The same file with no a_bottom anywhere leaves the swap off.
        let plain = r#"{"pads":{"builtin":{"binds":{"A":97},"face_asked":true}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(plain.as_bytes())).unwrap();
        assert!(!c.menu_swap_ab);
        // 3.0.10 to 3.0.13: the handheld's keys per controller mode.
        let v3010 = r#"{"ports":["builtin","pad2"],"own":["d1"],"not_own":[],"pads":{
            "builtin#a":{"binds":{},"stick_off":false},
            "builtin#b":{"binds":{"A":97},"stick_off":false,"a_bottom":true},
            "builtin#c":{"binds":{"B":99},"stick_off":false},
            "pad2":{"binds":{"X":96}}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(v3010.as_bytes())).unwrap();
        assert!(c.menu_swap_ab);
        assert_eq!(c.pad(BUILTIN).binds.get("A"), Some(&97), "the first non-default mode becomes builtin");
        assert!(c.pad(BUILTIN).binds.get("B").is_none());
        assert!(c.pads.keys().all(|k| !k.starts_with("builtin#")), "{:?}", c.pads.keys());
        // builtin#<d> follows an external pad listed under <d>; an existing <d> wins.
        assert_eq!(c.pad("b").binds.get("A"), Some(&97), "the mode's keys follow the descriptor");
        assert_eq!(c.pad("c").binds.get("B"), Some(&99));
        assert_eq!(c.pad("pad2").binds.get("X"), Some(&96));
        assert_eq!(c.on_port(1), Some("pad2"));
        // Only an external pad has a_bottom: the handheld's menus stay as they were.
        let ext = r#"{"ports":["builtin","xbox"],"pads":{
            "builtin":{"binds":{},"stick_off":true,"a_bottom":false},
            "xbox":{"binds":{},"stick_off":false,"a_bottom":true}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(ext.as_bytes())).unwrap();
        assert!(!c.menu_swap_ab, "an external pad's Face Buttons never swap the handheld's menus");
        let ext_only = r#"{"ports":["builtin",""],"pads":{"xbox":{"a_bottom":true}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(ext_only.as_bytes())).unwrap();
        assert!(!c.menu_swap_ab);
        // A plain builtin entry wins over a mode's.
        let both = r#"{"pads":{"builtin":{"binds":{"Y":96}},"builtin#a":{"binds":{"A":97}}}}"#;
        let c: Controls = serde_json::from_slice(&migrate_legacy(both.as_bytes())).unwrap();
        assert_eq!(c.pad(BUILTIN).binds.get("Y"), Some(&96));
        assert!(c.pad(BUILTIN).binds.get("A").is_none());
        assert!(!c.pads.contains_key("builtin#a"));
        // A current file, an empty one and garbage come back untouched.
        let current = serde_json::to_vec(&Controls::default()).unwrap();
        assert_eq!(&*migrate_legacy(&current), &current[..]);
        assert_eq!(&*migrate_legacy(b"{}"), b"{}");
        assert_eq!(&*migrate_legacy(b"not json"), b"not json");
    }

    #[test]
    fn face_layout_moves_only_that_pads_keys() {
        let mut thor = Pad::default();
        thor.set_face_swapped(true);
        assert_eq!(thor.button_for(97), Some(4), "the right button is the game's A");
        assert_eq!(thor.button_for(96), Some(5));
        assert_eq!(thor.button_for(100), Some(6), "top is X");
        assert_eq!(thor.button_for(99), Some(7), "left is Y");
        assert_eq!(thor.bind(8), Some(102), "other buttons untouched");
        let konkr = Pad::default();
        assert!(!konkr.face_swapped() && konkr.binds.is_empty(), "another pad is independent");
        // Back to As Sent: the defaults, nothing stored.
        thor.set_face_swapped(false);
        assert!(thor.binds.is_empty() && !thor.face_swapped());
        // Swap Menu A/B is a separate global switch (flips A/B in menus on top of any Face Layout).
        let mut c = Controls::default();
        c.pad_mut(BUILTIN).set_face_swapped(true);
        assert!(!c.menu_swap_ab);
        // Reset to Default clears it.
        c.reset_all();
        assert!(!c.pad(BUILTIN).face_swapped());
    }

    #[test]
    fn port_pages_scroll_with_the_selection() {
        assert_eq!(port_rows(false), vec![PortRow::Controller]);
        let rows = port_rows(true).len();
        assert_eq!(rows, 22);
        assert_eq!(scroll_offset(0, rows), 0);
        assert_eq!(scroll_offset(2, rows), 0);
        assert_eq!(scroll_offset(3, rows), 1);
        assert_eq!(scroll_offset(21, rows), rows - VISIBLE_ROWS);
        assert_eq!(scroll_offset(3, 4), 0, "a short page never scrolls");
    }

    #[test]
    fn countdown_shows_whole_seconds() {
        let listen = Listen::Key { port: 0, button: 4, until: 10_000 };
        assert_eq!(listen.seconds_left(5_000), 5);
        assert_eq!(listen.seconds_left(5_001), 5);
        assert_eq!(listen.seconds_left(9_999), 1);
        assert_eq!(listen.seconds_left(12_000), 1);
    }

    #[test]
    fn key_names_read_like_the_buttons() {
        assert_eq!(key_name(96), "A");
        assert_eq!(key_name(19), "D-Pad Up");
        assert_eq!(key_name(188), "Button 1");
        assert_eq!(key_name(203), "Button 16");
        assert_eq!(key_name(1234), "Key 1234");
    }

    // ---- Systems > Controls and the in-game Controls ----

    const NES: Scope = Scope::System("nes");
    fn game() -> Scope { Scope::Game { system: "nes", game: "mario".into() } }

    #[test]
    fn untouched_systems_play_exactly_as_before() {
        let controls = Controls::default();
        // The systems before the Neo Geo Pocket and WonderSwan (their own
        // pads have no "before"; see the tests below).
        for system in &SYSTEMS[..9] {
            for turbo in [true, false] {
                let default_xy = if turbo { XyRole::TurboAB } else { XyRole::BA };
                let layout = controls.resolve(system, None, 0, default_xy);
                for frame in 0..12u32 {
                    for slot in 0..(1u16 << 12) {
                        assert_eq!(layout.apply(slot, frame), old_pad(system, slot, turbo, frame),
                            "{system} {slot:#x} turbo={turbo} frame={frame}");
                    }
                }
            }
        }
    }

    /// game.rs's pad_buttons before Controls, for the comparison above.
    fn old_pad(system: &str, slot: u16, turbo: bool, frame: u32) -> u16 {
        if matches!(system, "snes" | "md" | "psx") { return slot; }
        // The Neo Geo pad takes X / Y as C / D, but L1 / R1 stay slot.'s.
        if system == "neogeo" { return slot & !(bit::L | bit::R); }
        let mut mapped = slot & !(bit::X | bit::Y);
        if turbo {
            if (frame / 3) % 2 == 0 {
                if slot & bit::X != 0 { mapped |= bit::A; }
                if slot & bit::Y != 0 { mapped |= bit::B; }
            }
        } else {
            if slot & bit::Y != 0 { mapped |= bit::A; }
            if slot & bit::X != 0 { mapped |= bit::B; }
        }
        // L1/R1 resized the screen and never reached Game Boy or NES cores.
        if system != "gba" { mapped &= !(bit::L | bit::R); }
        mapped
    }

    #[test]
    fn a_neo_geo_pocket_pad_plays_a_b_and_option() {
        let layout = Controls::default().resolve("ngp", None, 0, XyRole::TurboAB);
        // A, B and Option as RetroArch maps them; SELECT, L1 / R1 not the game's.
        assert_eq!(layout.apply(bit::A | bit::B | bit::START | bit::UP, 0),
            bit::A | bit::B | bit::START | bit::UP);
        assert_eq!(layout.apply(bit::SELECT | bit::L | bit::R, 0), 0);
        // X / Y are turbo B / A by default, as on the Game Boys.
        assert_eq!(layout.apply(bit::X, 0), bit::A);
        assert!(!takes_port2("ngp") && spare_xy("ngp") && spare_shoulders("ngp"));
        let names: Vec<&str> = console_buttons("ngp").iter().map(|b| b.name).collect();
        assert_eq!(names, ["Up", "Down", "Left", "Right", "A", "B", "Option"]);
    }

    #[test]
    fn a_sideways_wonderswan_plays_its_y_pad_from_x_y_and_the_shoulders() {
        let layout = Controls::default().resolve("ws", None, 0, XyRole::TurboAB);
        // Y1 (core R2) on X and Y3 (core L2) on Y: slot. keeps L2 / R2.
        assert_eq!(layout.apply(bit::X, 0), bit::R2);
        assert_eq!(layout.apply(bit::Y, 0), bit::L2);
        assert_eq!(layout.apply(bit::R, 0), bit::R);
        assert_eq!(layout.apply(bit::L, 0), bit::L);
        assert_eq!(layout.apply(bit::L2 | bit::R2, 0), 0, "L2 / R2 never reach the core");
        assert_eq!(layout.apply(bit::A | bit::B | bit::START | bit::LEFT, 0),
            bit::A | bit::B | bit::START | bit::LEFT);
        assert!(!takes_port2("ws") && !spare_xy("ws") && !spare_shoulders("ws"));
        // The page shows Y1 on X by default, and moving it works as any button.
        let y1 = console_buttons("ws").iter().position(|b| b.name == "Y1").unwrap();
        let mut controls = Controls::default();
        let scope = Scope::System("ws");
        assert_eq!(controls.bind(&scope, 0, y1), (bit::X, false));
        controls.map_console(&scope, 0, y1, bit::SELECT);
        let layout = controls.resolve("ws", None, 0, XyRole::TurboAB);
        assert_eq!(layout.apply(bit::SELECT, 0), bit::R2);
        assert_eq!(layout.apply(bit::X, 0), 0);
    }

    #[test]
    fn an_upright_wonderswan_game_has_its_own_turned_controls() {
        assert_eq!(WS_UPRIGHT_SYSTEM, "wsv");
        assert!(SYSTEMS.contains(&"wsv") && SYSTEMS.contains(&"ws") && SYSTEMS.contains(&"ngp"));
        let layout = Controls::default().resolve("wsv", None, 0, XyRole::TurboAB);
        // Every slot. button plays the core bit of the same name: Beetle
        // Cygne's Auto mapping turns them with the picture.
        for b in [bit::UP, bit::DOWN, bit::LEFT, bit::RIGHT, bit::A, bit::B, bit::X, bit::Y,
            bit::L, bit::R, bit::START] {
            assert_eq!(layout.apply(b, 0), b);
        }
        assert_eq!(layout.apply(bit::SELECT, 0), 0);
        // Its own file: changing "wsv" leaves "ws" alone.
        let mut controls = Controls::default();
        controls.map_console(&Scope::System("wsv"), 0, 0, bit::B);
        assert_eq!(controls.resolve("ws", None, 0, XyRole::TurboAB).apply(bit::X, 0), bit::R2);
        assert_ne!(controls.resolve("wsv", None, 0, XyRole::TurboAB).apply(bit::B, 0), bit::B);
    }

    #[test]
    fn a_playstation_pad_plays_l2_and_r2() {
        let layout = Controls::default().resolve("psx", None, 0, XyRole::TurboAB);
        assert_eq!(layout.apply(bit::L2 | bit::R2 | bit::Y, 0), bit::L2 | bit::R2 | bit::Y);
        assert!(takes_port2("psx") && !spare_xy("psx") && !spare_shoulders("psx"));
        let names: Vec<&str> = console_buttons("psx").iter().map(|b| b.name).collect();
        assert!(names.contains(&"Cross") && names.contains(&"L2") && names.contains(&"R2"));
        assert_eq!(slot_button_name(bit::R2), "R2");
    }

    #[test]
    fn on_a_playstation_game_fast_forward_and_rewind_take_the_hotkey_button() {
        let mut hk = Hotkeys::default();
        assert_eq!(hk.action_for(false, 105, false), Some(Action::FastForward));
        hk.disc = true;
        assert_eq!(hk.action_for(false, 105, false), None, "R2 is the game's");
        assert_eq!(hk.action_for(false, 104, false), None, "L2 is the game's");
        assert_eq!(hk.action_for(true, 105, false), Some(Action::FastForward));
        assert_eq!(hk.action_for(true, 104, false), Some(Action::Rewind));
        assert_eq!(hk.label(Action::FastForward), "SELECT + R2 (hold)");
    }

    #[test]
    fn mapping_a_console_button_swaps_and_shows_where_it_was_chosen() {
        let mut controls = Controls::default();
        let a = 4; // NES A
        controls.map_console(&NES, 0, a, bit::B);
        assert_eq!(controls.bind(&NES, 0, a), (bit::B, true));
        assert_eq!(controls.bind(&NES, 0, 5), (bit::A, true), "B took A's old button");
        let layout = controls.resolve("nes", None, 0, XyRole::TurboAB);
        assert_eq!(layout.apply(bit::B, 0), bit::A);
        // A game sees the system's choice, not as its own.
        assert_eq!(controls.bind(&game(), 0, a), (bit::B, false));
        controls.map_console(&game(), 0, a, bit::A);
        assert_eq!(controls.bind(&game(), 0, a), (bit::A, true));
        assert_eq!(controls.resolve("nes", Some("mario"), 0, XyRole::TurboAB).apply(bit::A, 0), bit::A);
        controls.reset_game("mario");
        assert_eq!(controls.bind(&game(), 0, a), (bit::B, false));
        controls.reset_layout(&NES, 0);
        assert!(controls.systems.is_empty(), "nothing left to keep");
    }

    #[test]
    fn x_y_roles_cycle_and_follow_the_old_setting_until_changed() {
        let mut controls = Controls::default();
        assert_eq!(controls.xy(&NES, 0, XyRole::BA), (XyRole::BA, false));
        controls.cycle_xy(&NES, 0, true, XyRole::BA);
        assert_eq!(controls.xy(&NES, 0, XyRole::BA), (XyRole::Off, true));
        let layout = controls.resolve("nes", None, 0, XyRole::BA);
        assert_eq!(layout.apply(bit::X | bit::Y, 0), 0, "X and Y do nothing now");
    }

    #[test]
    fn swapped_shoulders_move_rewind_and_fast_forward_to_l1_r1() {
        let mut hk = Hotkeys { shoulders: true, ..Hotkeys::default() };
        assert_eq!(hk.action_for(false, 103, false), Some(Action::FastForward));
        assert_eq!(hk.action_for(false, 102, false), Some(Action::Rewind));
        assert_eq!(hk.action_for(false, 105, false), None, "R2 sizes the screen");
        assert_eq!(hk.label(Action::FastForward), "R1 (hold)");
        assert_eq!(hk.label(Action::Rewind), "L1 (hold)");
        hk.shoulders = false;
        assert_eq!(hk.label(Action::FastForward), "R2 (hold)");
    }

    #[test]
    fn shoulder_roles_are_port_one_shortcuts_or_buttons() {
        let mut controls = Controls::default();
        // Rewind / Fast Forward until chosen otherwise (Andrew, 2026-11-27).
        assert_eq!(controls.shoulders(&NES, 0), (ShoulderRole::Rewind, false));
        assert_eq!(controls.shoulders(&NES, 1), (ShoulderRole::Off, false));
        assert_eq!(controls.resolve("gb", None, 0, XyRole::BA).shoulders, Some(ShoulderRole::Rewind));
        assert_eq!(controls.resolve("gba", None, 0, XyRole::BA).shoulders, None, "GBA plays L / R");
        assert!(!ShoulderRole::choices("nes", 1).contains(&ShoulderRole::States));
        assert!(ShoulderRole::choices("gb", 0).contains(&ShoulderRole::Palette));
        assert!(!ShoulderRole::choices("nes", 0).contains(&ShoulderRole::Palette));
        // L1 / R1 Rewind / Fast Forward: Port 1's, on every spare-shoulder system.
        for system in ["gb", "gbc", "nes", "tgcd"] {
            assert!(ShoulderRole::choices(system, 0).contains(&ShoulderRole::Rewind), "{system}");
        }
        assert!(!ShoulderRole::choices("nes", 1).contains(&ShoulderRole::Rewind));
        assert_eq!(ShoulderRole::Rewind.label(), "Rewind / Fast Forward");
        controls.cycle_shoulders(&NES, 0, true);
        assert_eq!(controls.shoulders(&NES, 0), (ShoulderRole::Off, true));
        controls.cycle_shoulders(&NES, 0, true);
        assert_eq!(controls.shoulders(&NES, 0).0, ShoulderRole::ScreenSize, "a choice of his own stays");
        controls.cycle_shoulders(&NES, 0, true);
        controls.cycle_shoulders(&NES, 0, true);
        assert_eq!(controls.shoulders(&NES, 0).0, ShoulderRole::TurboAB);
        let layout = controls.resolve("nes", None, 0, XyRole::TurboAB);
        assert_eq!(layout.apply(bit::L, 0), bit::A);
        assert_eq!(layout.apply(bit::R, 3), 0, "turbo is off on frames 3-5");
        // L1 playing a console button: the role steps aside.
        controls.map_console(&NES, 0, 4, bit::L);
        assert_eq!(controls.resolve("nes", None, 0, XyRole::TurboAB).shoulders, None);
    }

    #[test]
    fn mega_drive_buttons_have_their_own_names() {
        let names: Vec<&str> = console_buttons("md").iter().map(|b| b.name).collect();
        assert_eq!(&names[4..], &["A", "B", "C", "X", "Y", "Z", "Mode", "START"]);
        assert!(layout_rows("md", true).iter()
            .all(|r| !matches!(r, LayoutRow::Xy | LayoutRow::Cz | LayoutRow::Shoulders)));
        assert!(layout_rows("gba", false).contains(&LayoutRow::Xy));
        assert!(!layout_rows("gba", false).contains(&LayoutRow::Shoulders));
        assert!(takes_port2("nes") && !takes_port2("gbc"));
    }

    // ---- Hotkeys ----

    #[test]
    fn default_hotkeys_are_slots_shortcuts() {
        let hk = Hotkeys::default();
        assert!(hk.is_default());
        assert_eq!(hk.action_for(true, 103, false), Some(Action::SaveState));
        assert_eq!(hk.action_for(false, 105, false), Some(Action::FastForward));
        assert_eq!(hk.action_for(true, MODE, false), Some(Action::Multiplayer));
        assert_eq!(hk.action_for(false, 96, false), None, "A alone is the game's");
        assert_eq!(hk.label(Action::SaveState), "SELECT + R1");
        assert_eq!(hk.label(Action::FastForward), "R2 (hold)");
        assert_eq!(hk.label(Action::Multiplayer), "SELECT + slot.");
        assert_eq!(hk.label(Action::SunDown), "L3 or SELECT + L2");
    }

    #[test]
    fn select_l2_is_the_palette_but_the_sun_in_boktai() {
        let hk = Hotkeys::default();
        assert_eq!(hk.action_for(true, 104, false), Some(Action::PalettePrev));
        assert_eq!(hk.action_for(true, 104, true), Some(Action::SunDown));
        assert_eq!(hk.action_for(false, 106, false), Some(Action::SunDown));
    }

    #[test]
    fn game_buttons_always_go_with_the_hotkey_button() {
        let hk = Hotkeys::default();
        assert_eq!(hk.combo_for_key(false, 100), Combo { modifier: true, key: 100 });
        assert_eq!(hk.combo_for_key(false, 105), Combo { modifier: false, key: 105 });
        assert_eq!(hk.combo_for_key(true, 105), Combo { modifier: true, key: 105 });
    }

    #[test]
    fn a_taken_hotkey_moves_and_fixed_keys_stay_fixed() {
        let mut hk = Hotkeys::default();
        let lost = hk.set(Action::LoadState, Combo { modifier: true, key: 103 });
        assert_eq!(lost, Ok(Some(Action::SaveState)));
        assert_eq!(hk.label(Action::SaveState), "None");
        assert_eq!(hk.action_for(true, 103, false), Some(Action::LoadState));
        assert_eq!(hk.action_for(true, 102, false), None, "SELECT + L1 is free now");
        assert_eq!(hk.set(Action::SaveState, Combo { modifier: false, key: 105 }),
            Err(Action::FastForward), "R2 alone is Fast Forward's");
        assert_eq!(hk.set(Action::SaveState, Combo { modifier: false, key: 107 }),
            Err(Action::SunUp));
        assert_eq!(hk.set(Action::FastForward, Combo { modifier: true, key: 99 }),
            Err(Action::FastForward), "Fast Forward can't change");
        assert!(!hk.is_default());
    }

    #[test]
    fn any_allowed_button_can_be_the_hotkey_button() {
        let mut hk = Hotkeys::default();
        assert!(hk.set_button(108), "START");
        assert_eq!(hk.hotkey_button(), 108);
        assert_eq!(hk.label(Action::GameMenu), "START + X");
        // START's own hotkey takes SELECT, free now.
        assert_eq!(hk.label(Action::SaveEject), "START + SELECT");
        assert_eq!(hk.action_for(true, 109, false), Some(Action::SaveEject));
        assert!(hk.set_button(100), "Y");
        assert_eq!(hk.label(Action::SaveEject), "Y + START");
        assert_eq!(hk.label(Action::Screen), "Y + SELECT");
        assert!(hk.set_button(98), "C");
        assert_eq!(hk.label(Action::GameMenu), "C + X");
        for key in [19, 20, 21, 22, 96, 104, 105, MODE, 0, 42] {
            assert!(!hk.set_button(key), "{key} can't be the Hotkey Button");
            assert_eq!(hk.hotkey_button(), 98);
        }
        // Left / Right go back to the presets from a mapped button.
        hk.cycle_button(true);
        assert_eq!(hk.hotkey_button(), 106);
        assert!(hk.set_button(109));
        assert!(hk.is_default());
    }

    #[test]
    fn an_old_controls_file_loads_and_keeps_c_where_it_was_mapped() {
        // Saved before C, Z and the C / Z row existed: C played L1.
        let json = br#"{"pads":{"builtin":{"binds":{"L1":98}}},
            "systems":{"snes":{"ports":[{"binds":{},"xy":null,"shoulders":"States"},{}]}},
            "hotkeys":{"button":106,"binds":{}}}"#;
        let old: Controls = serde_json::from_slice(&migrate_legacy(json)).unwrap();
        let old = old.sanitized();
        assert_eq!(old.hotkeys.button, 106);
        let pad = &old.pads[BUILTIN];
        let index = |name| BUTTONS.iter().position(|(n, _)| *n == name).unwrap();
        assert_eq!(pad.bind(index("L1")), Some(98));
        assert_eq!(pad.bind(index("C")), None, "L1 keeps the C key");
        assert_eq!(pad.bind(index("Z")), Some(101));
        let snes = Scope::System("snes");
        assert_eq!(old.shoulders(&snes, 0).0, ShoulderRole::States);
        assert_eq!(old.cz(&snes, 0), (ShoulderRole::Triggers, false));
    }

    #[test]
    fn mega_drive_c_and_z_can_be_a_six_button_pads_own() {
        let mut controls = Controls::default();
        let scope = Scope::System("md");
        let index = |name: &str| console_buttons("md").iter().position(|b| b.name == name).unwrap();
        // A four-button pad's defaults: C is played by A, Z by R1.
        assert_eq!(controls.bind(&scope, 0, index("C")), (bit::A, false));
        assert_eq!(controls.bind(&scope, 0, index("Z")), (bit::R, false));
        controls.map_console(&scope, 0, index("C"), bit::C);
        controls.map_console(&scope, 0, index("Z"), bit::Z);
        let resolved = controls.resolve("md", None, 0, XyRole::BA);
        assert_eq!(resolved.apply(bit::C, 0), bit::A);
        assert_eq!(resolved.apply(bit::Z, 0), bit::R);
        for system in SYSTEMS {
            if cz_triggers(system) { continue; }
            let plain = Controls::default().resolve(system, None, 0, XyRole::BA);
            assert_eq!(plain.apply(bit::C | bit::Z, 0), 0, "{system}");
        }
    }

    #[test]
    fn c_and_z_take_a_role_only_where_spare_and_shown_with_the_pad() {
        use ShoulderRole::*;
        assert!(layout_rows("gb", true).contains(&LayoutRow::Cz));
        for (system, six) in [("gb", false), ("md", true)] {
            assert!(!layout_rows(system, six).contains(&LayoutRow::Cz), "{system}");
        }
        let mut controls = Controls::default();
        let snes = Scope::System("snes");
        let mut seen = Vec::new();
        for _ in 0..ShoulderRole::cz_choices("snes", 0).len() {
            controls.cycle_cz(&snes, 0, true);
            seen.push(controls.cz(&snes, 0).0);
        }
        assert_eq!(seen, [ScreenSize, States, TurboAB, AB, Shader, Off, Triggers]);
        controls.layout_mut(&snes).ports[0].cz = Some(AB);
        let layout = controls.resolve("snes", None, 0, XyRole::BA);
        assert_eq!((layout.apply(bit::C, 3), layout.apply(bit::Z, 3)), (bit::A, bit::B));
        controls.layout_mut(&snes).ports[0].cz = Some(States);
        let layout = controls.resolve("snes", None, 0, XyRole::BA);
        assert_eq!((layout.cz, layout.apply(bit::C | bit::Z, 0)), (Some(States), 0));
        controls.map_console(&snes, 0, 4, bit::C);
        assert_eq!(controls.resolve("snes", None, 0, XyRole::BA).cz, None);
    }

    #[test]
    fn a_six_button_pads_mega_drive_buttons_are_its_own() {
        let mut controls = Controls::default();
        controls.six = SixPorts([true, false]);
        let resolved = controls.resolve("md", None, 0, XyRole::BA);
        // pad button -> the Mega Drive button's joypad bit
        for (pad, core) in [(bit::A, bit::Y), (bit::B, bit::B), (bit::C, bit::A),
            (bit::X, bit::L), (bit::Y, bit::X), (bit::Z, bit::R)] {
            assert_eq!(resolved.apply(pad, 0), core);
        }
        // Port 2 has a four-button pad.
        assert_eq!(controls.resolve("md", None, 1, XyRole::BA).apply(bit::A, 0), bit::A);
        // A button the player mapped keeps its key; nothing plays twice.
        let scope = Scope::System("md");
        controls.systems.entry("md".into()).or_default().ports[0].binds.insert("A".into(), bit::C);
        let index = |name: &str| console_buttons("md").iter().position(|b| b.name == name).unwrap();
        assert_eq!(controls.bind(&scope, 0, index("C")).0, bit::A);
    }

    #[test]
    fn a_partly_mapped_six_button_pad_never_plays_two_buttons_at_once() {
        let names = ["A", "B", "C", "X", "Y", "Z"];
        let keys = [bit::A, bit::B, bit::C, bit::X, bit::Y, bit::Z, bit::L, bit::R];
        let scope = Scope::System("md");
        let index = |name: &str| console_buttons("md").iter().position(|b| b.name == name).unwrap();
        // Every single map a player can have made before (four-button
        // defaults) or after the pad was known to have six.
        for made_as_six in [false, true] {
            for name in names {
                for key in keys {
                    let mut controls = Controls::default();
                    controls.six = SixPorts([made_as_six, false]);
                    controls.map_console(&scope, 0, index(name), key);
                    controls.six = SixPorts([true, false]);
                    let pairs = controls.resolve("md", None, 0, XyRole::BA).pairs;
                    for (i, &(slot, _)) in pairs.iter().enumerate() {
                        assert!(!pairs[..i].iter().any(|&(other, _)| other == slot),
                            "{name} <- {key:#x}, six {made_as_six}: {slot:#x} twice");
                    }
                }
            }
        }
    }

    #[test]
    fn mapping_one_of_c_and_z_leaves_the_other_a_shoulder() {
        let mut controls = Controls::default();
        controls.map_console(&Scope::System("snes"), 0, 4, bit::C);
        let resolved = controls.resolve("snes", None, 0, XyRole::BA);
        assert_eq!(resolved.apply(bit::Z, 0), bit::L);
        assert_eq!(resolved.apply(bit::C, 0), bit::A);
    }

    #[test]
    fn z_and_c_are_the_heavy_punch_and_kick_shoulders() {
        let controls = Controls::default();
        for system in ["snes", "gba"] {
            let resolved = controls.resolve(system, None, 0, XyRole::BA);
            assert_eq!((resolved.apply(bit::Z, 0), resolved.apply(bit::C, 0)), (bit::L, bit::R));
            assert_eq!((resolved.apply(bit::L, 0), resolved.apply(bit::R, 0)), (bit::L, bit::R));
        }
        let psx = Scope::System("psx");
        assert_eq!(controls.cz(&psx, 0).0, ShoulderRole::Triggers);
        assert_eq!(ShoulderRole::Triggers.cz_label("psx"), "R2 / R1");
        assert!(layout_rows("psx", true).contains(&LayoutRow::Cz));
        for system in ["gb", "nes", "neogeo"] {
            assert_eq!(controls.resolve(system, None, 0, XyRole::BA).cz, None, "{system}");
        }
    }

    #[test]
    fn without_l3_r3_select_is_the_only_hotkey_button_and_the_sun_moves() {
        let mut hk = Hotkeys { sticks: false, ..Hotkeys::default() };
        hk.cycle_button(true);
        assert_eq!(hk.hotkey_button(), 109);
        assert_eq!(hk.label(Action::SunDown), "SELECT + L2");
        assert_eq!(hk.action_for(false, 106, true), None, "no L3 here");
        // A file made where L3 existed falls back to SELECT.
        let moved = Hotkeys { button: 106, sticks: false, ..Hotkeys::default() };
        assert_eq!(moved.hotkey_button(), 109);
    }

    #[test]
    fn the_hotkey_button_changes_every_combo_and_never_is_a_hotkey_itself() {
        let mut hk = Hotkeys::default();
        hk.cycle_button(true);
        assert_eq!(hk.hotkey_button(), 106);
        assert_eq!(hk.label(Action::SaveState), "L3 + R1");
        assert_eq!(hk.label(Action::SunDown), "L3 + L2", "L3 is the Hotkey Button now");
        assert_eq!(hk.action_for(true, 103, false), Some(Action::SaveState));
        hk.cycle_button(true);
        hk.cycle_button(true);
        assert!(hk.is_default(), "SELECT, L3, R3, then SELECT again");
    }

    #[test]
    fn hotkey_y_opens_the_screen_page_and_color_correction_has_none() {
        let mut hk = Hotkeys::default();
        assert_eq!(hk.action_for(true, 100, false), Some(Action::Screen));
        assert_eq!(hk.label(Action::Screen), "SELECT + Y");
        assert_eq!(hk.label(Action::Color), "None");
        assert!(hk.is_default());
        assert_eq!(hk.set(Action::Color, Combo { modifier: true, key: 100 }), Ok(Some(Action::Screen)));
        assert_eq!(hk.action_for(true, 100, false), Some(Action::Color));
        assert_eq!(hk.label(Action::Screen), "None");
    }

    #[test]
    fn hotkeys_page_lists_every_action() {
        assert_eq!(hotkey_rows().len(), Action::ALL.len() + 2);
        let mut controls = Controls::default();
        controls.hotkeys.clear(Action::ShaderNext);
        controls.reset_all();
        assert!(controls.hotkeys.is_default(), "Reset to Default resets the hotkeys too");
    }
}
