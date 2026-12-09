//! Settings > Controls: which controller plays on each port, and what each
//! of its keys is to slot.
//!
//! Every controller Android reports is known by a fingerprint: "builtin" for
//! the handheld's own controls (all of its internal input devices are one
//! controller), otherwise Android's input-device descriptor, which stays the
//! same when a Bluetooth controller reconnects. A controller's bindings
//! belong to it, not to its port: they follow it from Port 2 to Port 1.
//!
//! slot. itself only ever sees its own sixteen buttons (BUTTONS, as the
//! Android key codes it has always read) plus the slot. button (MODE), which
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
/// Face Buttons gives time to read its prompt.
pub const FACE_LISTEN_MS: u64 = 10_000;
pub const FILE: &str = "slot-konkr-controls.json";

/// slot.'s own buttons, in the Port page's order, with the Android key code
/// each has always been read as.
pub const BUTTONS: [(&str, i32); 16] = [
    ("Up", 19), ("Down", 20), ("Left", 21), ("Right", 22),
    ("A", 96), ("B", 97), ("X", 99), ("Y", 100),
    ("L1", 102), ("R1", 103), ("L2", 104), ("R2", 105),
    ("L3", 106), ("R3", 107), ("SELECT", 109), ("START", 108),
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
    /// Its face buttons were set up (Face Buttons, or the prompt the first
    /// time it pressed one in a menu): never asked again.
    pub face_asked: bool,
    /// The button printed "A" is the bottom one (Xbox / Odin 3 labels). Games
    /// still read the buttons by position (A on the right); menus swap A/B
    /// and X/Y back so the printed A confirms (Andrew, 2026-12-01).
    pub a_bottom: bool,
}

impl Pad {
    pub fn bind(&self, button: usize) -> Option<i32> {
        let (name, default) = BUTTONS[button];
        match self.binds.get(name).copied().unwrap_or(default) {
            0 => None,
            code => Some(code),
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

    pub fn is_default(&self) -> bool {
        self.binds.is_empty() && !self.stick_off && !self.face_asked && !self.a_bottom
    }

    pub fn reset(&mut self) {
        self.binds.clear();
        self.stick_off = false;
        self.face_asked = false;
        self.a_bottom = false;
    }

    /// Face Buttons set-up: `right` is the key code of the controller's right
    /// face button, `printed_a` of the button printed "A". Games read A on the
    /// right and B at the bottom whatever a controller sends (an Xbox-style
    /// pad sends Android's "A" for its bottom button, as the Thor, RG Rotate
    /// and Odin 3 do), so A/B and X/Y are swapped when the right button sends
    /// "B". Err with the reason when a press wasn't A or B.
    pub fn set_face(&mut self, right: i32, printed_a: i32) -> Result<(), &'static str> {
        const A: i32 = 96;
        const B: i32 = 97;
        if !matches!(right, A | B) || !matches!(printed_a, A | B) {
            return Err("Press the buttons printed A or B.");
        }
        let swapped = right == B;
        // BUTTONS' A, B, X, Y (indices 4..=7); map() swaps a key away from
        // the button that had it, so no key is ever on two buttons.
        let (a, b, x, y) = if swapped { (B, A, 100, 99) } else { (A, B, 99, 100) };
        for (button, code) in [(4, a), (5, b), (6, x), (7, y)] {
            self.map(button, code);
        }
        self.face_asked = true;
        self.a_bottom = printed_a != right;
        Ok(())
    }

    /// The key slot.'s menus read for `slot`: the printed A confirms and the
    /// printed Y clears on every controller (games keep the position).
    pub fn menu_code(&self, slot: i32) -> i32 {
        if !self.a_bottom { return slot; }
        match slot { 96 => 97, 97 => 96, 99 => 100, 100 => 99, other => other }
    }
}

/// A controller Android reports right now.
#[derive(Clone, Debug, Default, PartialEq, Eq, Deserialize)]
pub struct Device {
    pub id: i32,
    pub name: String,
    pub fp: String,
    /// Android says it has L3 and R3.
    #[serde(default)]
    pub sticks: bool,
    /// The handheld's own controls ("builtin") only: Android's descriptor
    /// of this device now. The Thor's Controller style changes it, and the
    /// keys its face buttons send, so keys and face layout are kept per
    /// variant (pads["builtin#<variant>"]). Empty from older builds.
    #[serde(default)]
    pub variant: String,
    /// The handheld's own controls only: every descriptor MainActivity has
    /// learned they can be listed under.
    #[serde(default)]
    pub own: Vec<String>,
}

/// Where the keys and face layout of one Controller style of the handheld's
/// own controls are kept in Controls::pads.
pub fn variant_key(variant: &str) -> String { format!("{BUILTIN}#{variant}") }

impl Device {
    /// Its entry in Controls::pads: per variant for the handheld's own
    /// controls (when the variant is known), else its fingerprint. Ports
    /// always use `fp`.
    pub fn pad_key(&self) -> String {
        if self.fp == BUILTIN && !self.variant.is_empty() { variant_key(&self.variant) }
        else { self.fp.clone() }
    }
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
    /// The handheld's own controls sent L3 or R3 once: they exist.
    pub builtin_sticks: bool,
    /// Port 1 went to the first controller pressed because Android listed
    /// no built-in controls yet (the Thor, RG Rotate and Odin 3 start with
    /// their own pad as an "Xbox controller"). When the built-in controls
    /// do appear, Port 1 goes back to them. Picking a controller clears it.
    pub auto_port1: bool,
    /// Every descriptor Android has listed the handheld's own controls
    /// under (the Thor's Controller style changes it): such a device is
    /// "builtin", never a controller of its own.
    pub own: Vec<String>,
    /// Descriptors the player said are not the handheld's own (Settings >
    /// Controls > a port > Handheld's Own): never taken for it again.
    pub not_own: Vec<String>,
}

impl Default for Controls {
    fn default() -> Self {
        Self {
            ports: [BUILTIN.to_owned(), String::new()], pads: BTreeMap::new(),
            systems: BTreeMap::new(), games: BTreeMap::new(), hotkeys: Hotkeys::default(),
            builtin_sticks: false, auto_port1: false, own: Vec::new(), not_own: Vec::new(),
        }
    }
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

    /// What a controller key is in slot.'s menus: `slot_code` read through
    /// the pad's Face Buttons layout (the printed letters). Stick codes
    /// (19-22) pass through `menu_code` unchanged.
    pub fn menu_slot(&self, key: &str, code: i32) -> Option<i32> {
        self.slot_code(key, code, false).map(|s| self.pad(key).menu_code(s))
    }

    /// Put `fp` on `port`. A controller already on the other port swaps
    /// with this one; Port 1 is never left empty.
    pub fn assign(&mut self, port: usize, fp: &str) {
        if port >= PORTS { return; }
        self.auto_port1 = false;
        let old = std::mem::take(&mut self.ports[port]);
        if let Some(other) = self.port_of(fp) {
            self.ports[other] = if other == 0 && old.is_empty() { BUILTIN.to_owned() } else { old };
        }
        self.ports[port] = fp.to_owned();
        self.know(fp);
        if self.ports[0].is_empty() { self.ports[0] = BUILTIN.to_owned(); }
        if self.ports[1] == self.ports[0] { self.ports[1].clear(); }
    }

    /// After a swap on the Controller row only (cycle): Port 1 never ends on
    /// a remembered controller that is not connected; it goes back to the
    /// handheld's own controls. Its settings are kept; Port 2 is untouched.
    /// Never run on a controller-list change: a Bluetooth pad that has not
    /// reconnected yet (cold start, sleep) keeps Port 1 (review 2026-12-08).
    /// `connected` as for candidates(). True when Port 1 moved.
    pub fn park_port1(&mut self, connected: &[String]) -> bool {
        let owner = self.ports[0].clone();
        if owner.is_empty() || owner == BUILTIN || connected.iter().any(|fp| *fp == owner) {
            return false;
        }
        self.auto_port1 = false;
        self.ports[0] = BUILTIN.to_owned();
        if self.ports[1] == BUILTIN { self.ports[1].clear(); }
        true
    }

    /// Android's controller list, with every identity of the handheld's own
    /// controls as "builtin" (variant: the descriptor it has now), and the
    /// saved controls moved over to it. `previous` is the list before:
    /// Android keeps a device's id when the Thor's Controller style changes
    /// its descriptor, so an id that was "builtin" under one descriptor and
    /// is listed under another (or the reverse) is the handheld's in both.
    /// A real Bluetooth controller never shares the handheld's id and never
    /// is "builtin", so it is never taken for it. True when the controls
    /// changed (to be saved).
    pub fn adopt_devices(&mut self, previous: &[Device], devices: Vec<Device>) -> (Vec<Device>, bool) {
        let mut own = self.own.clone();
        let not_own = &self.not_own;
        let mut learn = |fp: &str| if !fp.is_empty() && fp != BUILTIN && !own.iter().any(|o| o == fp)
            && !not_own.iter().any(|o| o == fp)
        {
            own.push(fp.to_owned());
        };
        for device in &devices {
            let before = previous.iter().find(|d| d.id == device.id);
            if let Some(before) = before.filter(|d| d.fp == BUILTIN) { learn(&before.variant); }
            if device.fp == BUILTIN {
                learn(&device.variant);
                for fp in &device.own { learn(fp); }
                if let Some(before) = before.filter(|d| d.fp != BUILTIN) { learn(&before.fp); }
            } else if before.is_some_and(|d| d.fp == BUILTIN) {
                learn(&device.fp);
            }
        }
        let mut changed = own != self.own;
        self.own = own;
        let devices = self.classify(devices);
        changed |= self.migrate_own(&devices);
        (devices, changed)
    }

    /// The list with the handheld's identities (`own`) as "builtin" and the
    /// ones the player set apart (`not_own`) as controllers of their own.
    pub fn classify(&self, mut devices: Vec<Device>) -> Vec<Device> {
        for device in devices.iter_mut() {
            if device.fp != BUILTIN && self.own.iter().any(|o| *o == device.fp) {
                device.variant = std::mem::replace(&mut device.fp, BUILTIN.to_owned());
            } else if device.fp == BUILTIN && !device.variant.is_empty()
                && self.not_own.iter().any(|o| *o == device.variant)
            {
                device.fp = std::mem::take(&mut device.variant);
                device.own.clear();
            }
        }
        devices
    }

    /// Settings > Controls > a port > Handheld's Own: the player says a
    /// descriptor is (or is not) one of the handheld's own identities, for
    /// an identity no rule caught the first time. On: its port and its
    /// keys become the handheld's (that variant's). Off: it is a controller
    /// of its own again, with that variant's keys, and takes Port 1 if the
    /// handheld's controls had it. `devices`: the list now, reclassified.
    pub fn set_own(&mut self, fp: &str, yes: bool, devices: Vec<Device>) -> Vec<Device> {
        if fp.is_empty() || fp == BUILTIN { return devices; }
        self.own.retain(|o| o != fp);
        self.not_own.retain(|o| o != fp);
        if yes {
            self.own.push(fp.to_owned());
            let devices = self.classify(devices);
            self.migrate_own(&devices);
            devices
        } else {
            self.not_own.push(fp.to_owned());
            if let Some(pad) = self.pads.remove(&variant_key(fp)) { self.pads.insert(fp.to_owned(), pad); }
            self.pads.entry(fp.to_owned()).or_default();
            let devices = self.classify(devices);
            if self.ports[0] == BUILTIN && devices.iter().any(|d| d.fp == fp)
                && !devices.iter().any(|d| d.fp == BUILTIN)
            {
                self.assign(0, fp);
            }
            devices
        }
    }

    /// Saved controls from before the handheld's identities were one: a
    /// port holding one of its descriptors holds "builtin"; that
    /// descriptor's keys and face layout become its variant's; the old
    /// "builtin" entry goes to the connected variants that have none yet
    /// (Andrew's Nintendo-style set-up), never copied over one that has.
    /// Idempotent. True when anything changed.
    fn migrate_own(&mut self, devices: &[Device]) -> bool {
        let mut changed = false;
        for fp in self.own.clone() {
            for port in 0..PORTS {
                if self.ports[port] == fp {
                    self.ports[port] = BUILTIN.to_owned();
                    if port == 0 { self.auto_port1 = false; }
                    changed = true;
                }
            }
            if let Some(pad) = self.pads.remove(&fp) {
                self.pads.entry(variant_key(&fp)).or_insert(pad);
                changed = true;
            }
        }
        if let Some(old) = self.pads.get(BUILTIN).cloned() {
            let mut given = false;
            for device in devices.iter().filter(|d| d.fp == BUILTIN && !d.variant.is_empty()) {
                let key = variant_key(&device.variant);
                if !self.pads.contains_key(&key) {
                    self.pads.insert(key, old.clone());
                    given = true;
                }
            }
            if given { self.pads.remove(BUILTIN); changed = true; }
        }
        if self.ports[0].is_empty() { self.ports[0] = BUILTIN.to_owned(); }
        if self.ports[1] == self.ports[0] { self.ports[1].clear(); changed = true; }
        changed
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

    /// The controllers ◀▶ goes through on `port`, in order. `connected` is
    /// every connected controller's fingerprint (built-in included).
    /// The same order whatever is chosen now, so ◀▶ always goes round the
    /// same stops: Port 1 starts with the handheld's own controls, Port 2
    /// with None and ends with them.
    pub fn candidates(&self, port: usize, connected: &[String]) -> Vec<String> {
        let mut list: Vec<String> = Vec::new();
        let mut push = |fp: &str| if !list.iter().any(|f| f == fp) { list.push(fp.to_owned()); };
        if port == 1 { push(""); } else { push(BUILTIN); }
        // Connected controllers only: a remembered one that is off is no stop.
        for fp in connected.iter().filter(|fp| fp.as_str() != BUILTIN) { push(fp); }
        // Except the one that holds this port now, so it can be cycled away from.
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
            // Swapping must not hand Port 1 to an offline remembered pad.
            self.park_port1(connected);
            return;
        }
    }

    /// Settings > Controls > Reset to Default: every controller's keys back
    /// to the defaults, and the hotkeys too. Who is on which port stays.
    pub fn reset_all(&mut self) {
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

/// How long Port 1's controller must have been still before another one
/// pressing in a one-player game takes Port 1.
pub const PORT1_IDLE: std::time::Duration = std::time::Duration::from_secs(10);

/// Whether a controller pressing in game, not on Port 1, takes Port 1 from
/// its controller (`owner_gone`: not connected; `owner_idle`: not pressed
/// for PORT1_IDLE), and why. Port 1 follows the hands when its controller is
/// gone, or in a one-player game when its controller has been still: the
/// Thor's own pad can flip between being listed as built-in and as an Xbox
/// pad, and whichever name it presses under must play (Andrew, 2026-11-29:
/// controls dead in game until a restart). Two-player games only move it
/// when Port 1's controller is gone. Only a button takes it (`stick`: a
/// stick's D-pad copy, which a drifting or bumped stick sends unasked;
/// review 2026-11-30).
pub fn port1_takeover(moment: Moment, fp: &str, stick: bool, owner_gone: bool, owner_idle: bool)
    -> Option<&'static str>
{
    if !moment.playing || fp.is_empty() || stick { return None; }
    if owner_gone { return Some("not connected"); }
    (!moment.second_player && owner_idle).then_some("idle")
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
    /// Face Buttons: first the right face button (`right` 0), then the one
    /// printed A. `auto`: the first-time prompt (a cancel keeps the layout).
    Face { port: usize, right: i32, auto: bool, until: u64 },
    Controller { port: usize, until: u64 },
    /// A console button of a system's or a game's Port page.
    Console { port: usize, button: usize, until: u64 },
    /// A hotkey: the Hotkey Button (optional) then a key.
    Hotkey { action: Action, until: u64 },
}

impl Listen {
    pub fn until(self) -> u64 {
        match self {
            Listen::Key { until, .. } | Listen::Controller { until, .. }
            | Listen::Console { until, .. } | Listen::Hotkey { until, .. }
            | Listen::Face { until, .. } => until,
        }
    }
    pub fn port(self) -> usize {
        match self {
            Listen::Key { port, .. } | Listen::Controller { port, .. }
            | Listen::Console { port, .. } | Listen::Face { port, .. } => port,
            Listen::Hotkey { .. } => 0,
        }
    }
    /// Whole seconds left, for the countdown: 5 .. 1.
    pub fn seconds_left(self, now: u64) -> u64 {
        self.until().saturating_sub(now).div_ceil(1000).max(1)
    }
}

/// A row of a Port page.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PortRow { Controller, Face, Button(usize), Stick,
    /// Handheld's Own: this controller is one of the handheld's own
    /// identities (a Controller style no rule caught).
    Own, Reset }

/// A port with no controller only offers its Controller row.
pub fn port_rows(has_controller: bool) -> Vec<PortRow> {
    let mut rows = vec![PortRow::Controller];
    if has_controller {
        rows.push(PortRow::Face);
        rows.extend((0..BUTTONS.len()).map(PortRow::Button));
        rows.push(PortRow::Stick);
        rows.push(PortRow::Own);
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
}

/// The name of one of slot.'s buttons, by its bit; "None" for no button.
pub fn slot_button_name(slot: u16) -> &'static str {
    match slot {
        bit::UP => "Up", bit::DOWN => "Down", bit::LEFT => "Left", bit::RIGHT => "Right",
        bit::A => "A", bit::B => "B", bit::X => "X", bit::Y => "Y",
        bit::L => "L1", bit::R => "R1", bit::SELECT => "SELECT", bit::START => "START",
        bit::L2 => "L2", bit::R2 => "R2",
        _ => "None",
    }
}

/// A button of the console. `core` is the joypad bit the core reads it
/// from; slot.'s button with that same bit plays it by default.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ConsoleButton { pub name: &'static str, pub core: u16 }

const fn cb(name: &'static str, core: u16) -> ConsoleButton { ConsoleButton { name, core } }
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

/// Systems, by the names slot. files their controls under.
pub const SYSTEMS: [&str; 9] = ["gba", "gbc", "gb", "nes", "snes", "md", "psx", "tgcd", "neogeo"];

pub fn console_buttons(system: &str) -> &'static [ConsoleButton] {
    match system {
        "gba" => &GBA,
        "snes" => &SNES,
        "md" => &MD,
        "psx" => &PSX,
        "tgcd" => &TGCD,
        "neogeo" => &NEOGEO,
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
    Rewind }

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
        }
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
pub fn spare_xy(system: &str) -> bool { matches!(system, "gba" | "gb" | "gbc" | "nes" | "tgcd") }
pub fn spare_shoulders(system: &str) -> bool { matches!(system, "gb" | "gbc" | "nes" | "tgcd" | "neogeo") }

/// One port's choices at one level. Only what was changed there is kept.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct PortLayout {
    /// Console button name -> slot.'s button bit; 0 = none.
    pub binds: BTreeMap<String, u16>,
    pub xy: Option<XyRole>,
    pub shoulders: Option<ShoulderRole>,
}

impl PortLayout {
    fn is_empty(&self) -> bool { self.binds.is_empty() && self.xy.is_none() && self.shoulders.is_none() }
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
        (below.unwrap_or(button.core), false)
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
        let pairs: Vec<(u16, u16)> = (0..buttons.len())
            .map(|i| (self.bind(&scope, port, i).0, buttons[i].core))
            .filter(|&(slot, _)| slot != 0)
            .collect();
        let used = |b: u16| pairs.iter().any(|&(slot, _)| slot & b != 0);
        let xy = (spare_xy(system) && !used(bit::X | bit::Y))
            .then(|| self.xy(&scope, port, default_xy).0);
        let shoulders = (spare_shoulders(system) && !used(bit::L | bit::R))
            .then(|| self.shoulders(&scope, port).0);
        Resolved { pairs, xy, shoulders }
    }
}

/// A row of a system's (or a game's) Port page.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LayoutRow { Button(usize), Xy, Shoulders, Reset }

pub fn layout_rows(system: &str) -> Vec<LayoutRow> {
    let mut rows: Vec<LayoutRow> = (0..console_buttons(system).len()).map(LayoutRow::Button).collect();
    if spare_xy(system) { rows.push(LayoutRow::Xy); }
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

/// The Hotkey Button choices: SELECT, then L3 and R3 where the handheld has them.
pub const HOTKEY_BUTTONS: [i32; 3] = [109, 106, 107];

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
        if self.sticks && HOTKEY_BUTTONS.contains(&self.button) { self.button } else { 109 }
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
        let combo = self.binds.get(&action).copied().unwrap_or(action.default_combo())?;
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

    fn put(&mut self, action: Action, combo: Option<Combo>) {
        if combo == action.default_combo() { self.binds.remove(&action); }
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

impl Controls {
    /// A hand-edited file can't leave Port 1 empty or one controller on both.
    pub fn sanitized(mut self) -> Self {
        if self.ports[0].is_empty() { self.ports[0] = BUILTIN.to_owned(); }
        if self.ports[1] == self.ports[0] { self.ports[1].clear(); }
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
    fn port_1_follows_the_hands_only_when_its_controller_is_gone_or_unused() {
        let one = Moment { playing: true, second_player: false };
        let two = Moment { playing: true, second_player: true };
        let menu = Moment { playing: false, second_player: false };
        // Port 1's pad gone (the Thor's own controls back under a new name).
        assert_eq!(port1_takeover(one, "new-pad", false, true, true), Some("not connected"));
        assert_eq!(port1_takeover(two, "new-pad", false, true, true), Some("not connected"));
        // One player: whoever presses while Port 1's controller is still
        // (the Thor's pad back under its other name included).
        assert_eq!(port1_takeover(one, BUILTIN, false, false, true), Some("idle"));
        assert_eq!(port1_takeover(one, "xbox-pad", false, false, true), Some("idle"));
        assert_eq!(port1_takeover(two, BUILTIN, false, false, true), None);
        // A pad in use keeps Port 1.
        assert_eq!(port1_takeover(one, BUILTIN, false, false, false), None);
        assert_eq!(port1_takeover(one, "other-pad", false, false, false), None);
        // Menus never move anything.
        assert_eq!(port1_takeover(menu, BUILTIN, false, true, true), None);
        // A stick (drift, a bump) never takes it, even from a pad that's gone.
        assert_eq!(port1_takeover(one, "xbox-pad", true, false, true), None);
        assert_eq!(port1_takeover(one, "new-pad", true, true, true), None);
    }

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
        assert_eq!(controls.slot_code(BUILTIN, 98, false), None, "BUTTON_C isn't a slot. button");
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
    fn port_one_goes_back_to_the_handheld_when_its_controller_is_off() {
        let mut controls = Controls::default();
        controls.assign(0, PAD);
        controls.pad_mut(PAD).binds.insert("Start".into(), 0);
        controls.ports[1] = "pro".into();
        let before = controls.pad(PAD);
        assert!(!controls.park_port1(&[BUILTIN.into(), PAD.into()]), "never while it is connected");
        assert_eq!(controls.on_port(0), Some(PAD));
        assert!(controls.park_port1(&[BUILTIN.into()]));
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert_eq!(controls.on_port(1), Some("pro"), "Port 2 untouched");
        assert_eq!(controls.pad(PAD), before, "its settings are kept");
        assert!(!controls.park_port1(&[BUILTIN.into()]), "nothing more to do");
    }

    #[test]
    fn offline_controllers_are_no_stop_except_the_one_on_the_port() {
        let mut controls = Controls::default();
        controls.pad_mut("xbox");
        controls.pad_mut(PAD);
        controls.ports[1] = PAD.into();
        let connected = vec![BUILTIN.to_owned()];
        assert_eq!(controls.candidates(0, &connected), vec![BUILTIN.to_owned()]);
        assert_eq!(controls.candidates(1, &connected), vec!["".to_owned(), PAD.into(), BUILTIN.into()]);
        controls.cycle(1, true, &connected);
        assert_eq!(controls.on_port(0), Some(BUILTIN), "the swap never gives Port 1 an offline pad");
        assert_eq!(controls.on_port(1), None);
        assert!(!controls.candidates(1, &connected).contains(&"xbox".to_owned()));
    }

    fn dev(id: i32, fp: &str, variant: &str) -> Device {
        Device { id, name: "pad".into(), fp: fp.into(), variant: variant.into(), ..Default::default() }
    }

    #[test]
    fn face_layout_is_kept_per_controller_style_and_never_copied() {
        // The Thor's Controller style changes which key the bottom button
        // sends and the pad's descriptor: each style keeps its own layout,
        // recalled when the style comes back.
        let mut controls = Controls::default();
        let xbox = dev(10, BUILTIN, "thor-xbox");
        let nintendo = dev(10, BUILTIN, "thor-nintendo");
        controls.pad_mut(&xbox.pad_key()).set_face(97, 97).unwrap();
        assert_eq!(xbox.pad_key(), "builtin#thor-xbox");
        assert!(!controls.pad(&nintendo.pad_key()).face_asked, "not copied to another style");
        assert_eq!(controls.slot_code(&nintendo.pad_key(), 96, false), Some(96), "Android's A is A");
        assert_eq!(controls.slot_code(&xbox.pad_key(), 96, false), Some(97), "its own swap");
        assert_eq!(controls.pad(&xbox.pad_key()).menu_code(96), 96);
        // Flipping back and forth: both recalled, the port never moves.
        let (devices, _) = controls.adopt_devices(&[nintendo.clone()], vec![xbox.clone()]);
        assert_eq!(devices[0].pad_key(), "builtin#thor-xbox");
        assert!(controls.pad("builtin#thor-xbox").face_asked);
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        // An older build sends no variant: the plain "builtin" entry.
        assert_eq!(dev(3, BUILTIN, "").pad_key(), BUILTIN);
        assert_eq!(dev(4, "bt", "").pad_key(), "bt");
    }

    #[test]
    fn a_style_switch_keeps_the_same_device_on_port_one() {
        // The review's hole: style switched mid-session, device 10 listed by
        // a descriptor no rule knows. Same id: still the handheld's, so a
        // two-player game keeps Player 1's input.
        let mut controls = Controls::default();
        let before = vec![dev(10, BUILTIN, "thor-nintendo")];
        let (devices, changed) = controls.adopt_devices(&before, vec![dev(10, "thor-xbox", "")]);
        assert!(changed);
        assert_eq!(devices[0].fp, BUILTIN);
        assert_eq!(devices[0].variant, "thor-xbox");
        assert_eq!(controls.on_port(0), Some(BUILTIN));
        assert!(controls.own.contains(&"thor-xbox".to_owned()) && controls.own.contains(&"thor-nintendo".to_owned()));
        let moment = Moment { playing: true, second_player: true };
        assert_eq!(sink(controls.port_of(&devices[0].fp), 96, moment), Sink::Slot(96));
        // A later cold start in that style, with no history: learned.
        let (cold, _) = controls.adopt_devices(&[], vec![dev(11, "thor-xbox", "")]);
        assert_eq!(cold[0].fp, BUILTIN);
        // And the reverse: listed by descriptor first, then "builtin" under
        // the same id: the descriptor seen before is the handheld's too.
        let mut fresh = Controls::default();
        let (_, _) = fresh.adopt_devices(&[dev(10, "rotate-x", "")], vec![dev(10, BUILTIN, "rotate-n")]);
        assert!(fresh.own.contains(&"rotate-x".to_owned()));
    }

    #[test]
    fn saved_controls_move_to_the_handhelds_styles() {
        // 3.0.9: Port 1 holds the Thor's Xbox-style descriptor (calibrated,
        // swapped) and "builtin" has the Nintendo-style set-up.
        let mut controls = Controls::default();
        controls.ports = ["thor-xbox".into(), "pro".into()];
        controls.pad_mut("thor-xbox").set_face(97, 97).unwrap();
        controls.pad_mut(BUILTIN).set_face(96, 96).unwrap();
        controls.pad_mut(BUILTIN).binds.insert("START".into(), 4);
        controls.pad_mut("pro");
        let xbox = Device { own: vec!["thor-xbox".into()], ..dev(10, BUILTIN, "thor-xbox") };
        let (_, changed) = controls.adopt_devices(&[], vec![xbox.clone()]);
        assert!(changed);
        assert_eq!(controls.ports, [BUILTIN.to_owned(), "pro".to_owned()]);
        assert!(!controls.auto_port1);
        assert!(!controls.pads.contains_key("thor-xbox"));
        assert!(controls.pad("builtin#thor-xbox").face_asked && !controls.pad("builtin#thor-xbox").a_bottom);
        assert!(controls.pads.contains_key(BUILTIN), "kept for the first style with no set-up");
        assert!(controls.pads.contains_key("pro"), "a real pad is untouched");
        // Then Nintendo style: the old "builtin" set-up is its.
        let (_, changed) = controls.adopt_devices(&[xbox], vec![dev(10, BUILTIN, "thor-nintendo")]);
        assert!(changed);
        assert!(!controls.pads.contains_key(BUILTIN));
        assert_eq!(controls.pad("builtin#thor-nintendo").binds.get("START"), Some(&4));
        assert!(controls.pad("builtin#thor-xbox").face_asked, "never overwritten");
        // Idempotent.
        let again = controls.clone();
        let (_, changed) = controls.adopt_devices(&[dev(10, BUILTIN, "thor-nintendo")],
            vec![dev(10, BUILTIN, "thor-nintendo")]);
        assert!(!changed);
        assert_eq!(controls, again);
        // A descriptor learned while it is off (style switched away) still
        // frees the port it held: no "(off)" handheld on Port 1.
        let mut stuck = Controls::default();
        stuck.ports[0] = "thor-xbox".into();
        stuck.pad_mut("thor-xbox");
        let nintendo = Device { own: vec!["thor-xbox".into()], ..dev(10, BUILTIN, "thor-nintendo") };
        stuck.adopt_devices(&[], vec![nintendo]);
        assert_eq!(stuck.on_port(0), Some(BUILTIN));
        assert!(stuck.pads.contains_key("builtin#thor-xbox"));
    }

    #[test]
    fn old_files_and_old_builds_still_load() {
        let old = r#"{"ports":["thor-xbox",""],"pads":{"thor-xbox":{"face_asked":true}},"auto_port1":true}"#;
        let controls: Controls = serde_json::from_str(old).unwrap();
        assert!(controls.own.is_empty() && controls.not_own.is_empty());
        let devices: Vec<Device> = serde_json::from_str(r#"[{"id":10,"name":"x","fp":"builtin"}]"#).unwrap();
        assert_eq!(devices[0].variant, "");
        let devices: Vec<Device> = serde_json::from_str(
            r#"[{"id":10,"name":"x","fp":"builtin","variant":"d","own":["d","e"],"sticks":true}]"#).unwrap();
        assert_eq!(devices[0].own, vec!["d".to_owned(), "e".to_owned()]);
    }

    #[test]
    fn a_real_bluetooth_pad_is_never_taken_for_the_handheld() {
        let mut controls = Controls::default();
        controls.assign(0, "bt-xbox");
        let before = vec![dev(10, BUILTIN, "thor-n"), dev(20, "bt-xbox", "")];
        let (devices, _) = controls.adopt_devices(&before,
            vec![dev(10, BUILTIN, "thor-x"), dev(20, "bt-xbox", ""), dev(21, "bt-2", "")]);
        assert_eq!(devices[1].fp, "bt-xbox");
        assert_eq!(devices[2].fp, "bt-2");
        assert!(!controls.own.contains(&"bt-xbox".to_owned()));
        assert_eq!(controls.on_port(0), Some("bt-xbox"));
    }

    #[test]
    fn a_real_pad_that_is_off_keeps_port_one_across_a_push() {
        // Cold start or sleep: the Bluetooth pad isn't back yet. Port 1 stays
        // its (the review's blocker against parking it).
        let mut controls = Controls::default();
        controls.assign(0, "bt-xbox");
        let (_, changed) = controls.adopt_devices(&[], vec![dev(10, BUILTIN, "thor-n")]);
        assert_eq!(controls.on_port(0), Some("bt-xbox"));
        assert!(changed, "only the handheld's style was learned");
        let (_, changed) = controls.adopt_devices(&[dev(10, BUILTIN, "thor-n")], vec![dev(10, BUILTIN, "thor-n")]);
        assert!(!changed);
        assert_eq!(controls.on_port(0), Some("bt-xbox"));
    }

    #[test]
    fn handhelds_own_can_be_set_by_hand_and_undone() {
        // A first-time vendor mode no rule knows, listed under a new id.
        let mut controls = Controls::default();
        controls.pad_mut("odin-mode").set_face(97, 96).unwrap();
        controls.ports[1] = "odin-mode".into();
        let devices = vec![dev(3, "odin-mode", ""), dev(20, "bt", "")];
        let devices = controls.set_own("odin-mode", true, devices);
        assert_eq!(devices[0].fp, BUILTIN);
        assert_eq!(devices[0].variant, "odin-mode");
        assert_eq!(devices[1].fp, "bt");
        assert_eq!(controls.ports, [BUILTIN.to_owned(), String::new()], "Port 2 no longer holds it");
        assert!(controls.pad("builtin#odin-mode").face_asked, "its set-up goes with it");
        // Learned: the next push from Android (still by descriptor) agrees.
        let (next, _) = controls.adopt_devices(&devices, vec![dev(3, "odin-mode", ""), dev(20, "bt", "")]);
        assert_eq!(next[0].fp, BUILTIN);
        // Undone: a controller of its own again, even when Android (or the
        // id it shares) says "builtin"; it keeps its set-up and Port 1.
        let devices = controls.set_own("odin-mode", false, next);
        assert_eq!(devices[0].fp, "odin-mode");
        assert!(controls.pad("odin-mode").face_asked);
        assert_eq!(controls.on_port(0), Some("odin-mode"), "the handheld's Port 1 goes with it");
        let (again, _) = controls.adopt_devices(&devices,
            vec![Device { own: vec!["odin-mode".into()], ..dev(3, BUILTIN, "odin-mode") }, dev(20, "bt", "")]);
        assert_eq!(again[0].fp, "odin-mode", "the player's word beats learning");
        assert!(!controls.own.contains(&"odin-mode".to_owned()));
        // Never for "builtin" itself or nothing.
        let unchanged = controls.clone();
        controls.set_own(BUILTIN, false, Vec::new());
        controls.set_own("", true, Vec::new());
        assert_eq!(controls, unchanged);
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
        let device = Device { id: 9, name: "8BitDo SN30 Pro".into(), fp: PAD.into(), sticks: true, ..Default::default() };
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
        let mut nintendo = Pad::default();
        nintendo.set_face(96, 96).unwrap();
        assert_eq!([neogeo_name(&nintendo, 97), neogeo_name(&nintendo, 96),
            neogeo_name(&nintendo, 100), neogeo_name(&nintendo, 99)], ["A", "B", "C", "D"]);
        // Xbox-style pad (Thor, RG Rotate, Odin 3): bottom sends A (96), right B (97),
        // left X (99), top Y (100). Same positions after Face Buttons.
        for printed_a in [97, 96] {
            let mut xbox = Pad::default();
            xbox.set_face(97, printed_a).unwrap();
            assert_eq!([neogeo_name(&xbox, 96), neogeo_name(&xbox, 97),
                neogeo_name(&xbox, 99), neogeo_name(&xbox, 100)], ["A", "B", "C", "D"]);
        }
        // Start is Start, Select is Coin (Geolith: coin on MVS / Universe, P1 Select on AES).
        let pad = Pad::default();
        assert_eq!(neogeo_name(&pad, 108), "START");
        assert_eq!(neogeo_name(&pad, 109), "Coin");
    }

    #[test]
    fn face_buttons_map_games_by_position_and_menus_by_label() {
        // KONKR-style: the right button sends Android's A, printed A.
        let mut konkr = Pad::default();
        konkr.set_face(96, 96).unwrap();
        assert!(konkr.binds.is_empty() && konkr.face_asked && !konkr.a_bottom);
        assert_eq!(konkr.button_for(96), Some(4));
        assert_eq!(konkr.menu_code(96), 96);
        // Thor / RG Rotate: Nintendo labels, but an Xbox-style pad (the bottom
        // button sends A). Printed A (right) sends B.
        let mut thor = Pad::default();
        thor.set_face(97, 97).unwrap();
        assert_eq!(thor.button_for(97), Some(4), "the right button is the game's A");
        assert_eq!(thor.button_for(96), Some(5), "the bottom button is the game's B");
        assert_eq!(thor.button_for(100), Some(6), "top is X");
        assert_eq!(thor.button_for(99), Some(7), "left is Y");
        assert!(!thor.a_bottom);
        assert_eq!(thor.menu_code(96), 96, "printed A (right) confirms");
        // Odin 3: Xbox labels and codes: printed A is the bottom button (96).
        let mut odin = Pad::default();
        odin.set_face(97, 96).unwrap();
        assert_eq!(odin.button_for(97), Some(4), "games: A on the right as on a SNES");
        assert!(odin.a_bottom);
        // Pressing printed A (bottom) gives the game's B, menus read it as A.
        assert_eq!(odin.menu_code(BUTTONS[odin.button_for(96).unwrap()].1), 96);
        assert_eq!(odin.menu_code(99), 100);
        // Set up again the other way round: back to the defaults.
        thor.set_face(96, 96).unwrap();
        assert!(thor.binds.is_empty());
        assert!(odin.clone().set_face(99, 96).is_err());
        let mut fresh = Pad::default();
        assert!(fresh.set_face(96, 100).is_err());
        assert!(!fresh.face_asked, "a refused set-up changes nothing");
        let mut reset = odin.clone();
        reset.reset();
        assert!(reset.is_default());
    }

    #[test]
    fn port_pages_scroll_with_the_selection() {
        assert_eq!(port_rows(false), vec![PortRow::Controller]);
        let rows = port_rows(true).len();
        assert_eq!(rows, 21);
        assert_eq!(scroll_offset(0, rows), 0);
        assert_eq!(scroll_offset(2, rows), 0);
        assert_eq!(scroll_offset(3, rows), 1);
        assert_eq!(scroll_offset(19, rows), rows - VISIBLE_ROWS);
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
        for system in SYSTEMS {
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
        assert!(layout_rows("md").iter().all(|r| !matches!(r, LayoutRow::Xy | LayoutRow::Shoulders)));
        assert!(layout_rows("gba").contains(&LayoutRow::Xy));
        assert!(!layout_rows("gba").contains(&LayoutRow::Shoulders));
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
