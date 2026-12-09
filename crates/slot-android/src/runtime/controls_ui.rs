//! Settings > Controls on the engine: controller keys routed to Port 1, to
//! the second player or to the menus, and the Controls pages themselves.
use super::*;
use crate::controls::{self, Action, Combo, Device, HotkeyRow, LayoutRow, Listen, PortRow, Scope, Sink, XyRole, BUILTIN, MODE, PORTS};

/// A Held key for a stick direction, apart from the same device's D-pad.
const STICK_KEY: i32 = 1 << 20;

/// One prepared row of a Controls page.
pub(super) struct ControlsLine {
    label: String,
    value: String,
    /// ◀▶ changes it: carets around the selected value.
    cycles: bool,
    /// Bright: chosen on this very page. Dim: what the level below gives.
    lit: bool,
}

/// What a Controls page shows this frame; its faces are in `controls_faces`.
#[derive(Default)]
pub(super) struct ControlsView {
    heading: String,
    lines: Vec<ControlsLine>,
    selected: usize,
    offset: usize,
    hints: Vec<(slot_gfx::TexId, u32)>,
}

/// What Android's own pages (Apps, slot.'s dialogs, the RetroAchievements
/// account) need to read a controller key as the shelf does: Settings >
/// Controls and the controllers connected. The engine keeps it current;
/// `menu_key` reads it from Android's UI thread (issue #123).
pub(crate) struct MenuKeys {
    rev: u64,
    devices: Vec<(i32, String)>,
    /// The keys of the handheld's current Controller style: what a device
    /// the engine doesn't list plays as (as on the shelf).
    fallback: String,
    controls: crate::controls::Controls,
}

pub(crate) static MENU_KEYS: Mutex<Option<MenuKeys>> = Mutex::new(None);

/// The handheld's identities and the ones the player set apart, as JSON
/// {"own": [...], "notOwn": [...]}, for MainActivity's controller push
/// (nativeOwnControllers). None until the engine has loaded its controls.
pub(crate) static OWN_CONTROLLERS: Mutex<Option<String>> = Mutex::new(None);

pub(super) fn publish_own_controllers(controls: &crate::controls::Controls) {
    let json = serde_json::json!({ "own": controls.own, "notOwn": controls.not_own }).to_string();
    *OWN_CONTROLLERS.lock().unwrap_or_else(|e| e.into_inner()) = Some(json);
}

/// The slot. button (its Android code) a controller key is in the menus, or
/// -1 when Settings > Controls gives that key no button. Unchanged before
/// the engine has published its controls.
pub(crate) fn menu_key(device: i32, code: i32) -> i32 {
    let keys = MENU_KEYS.lock().unwrap_or_else(|e| e.into_inner());
    let Some(keys) = keys.as_ref() else { return code };
    let menu = menu_key_in(keys, device, code);
    // Gamepad buttons only (A/B/X/Y, shoulders, thumbs, START/SELECT/MODE),
    // not D-pad or stick motion.
    if (96..=110).contains(&code) {
        let key = menu_pad_key(keys, device);
        let slot = keys.controls.slot_code(key, code, false).map_or(-1, |s| s);
        crate::debug_log::log(crate::debug_log::Level::Debug, "keys", &format!(
            "android page key: device {device} key {key} code {code} -> slot {slot} -> menu {menu}"));
    }
    menu
}

/// The keys `device` plays with: its own, else the handheld's current style.
fn menu_pad_key(keys: &MenuKeys, device: i32) -> &str {
    keys.devices.iter().find(|(id, _)| *id == device)
        .map_or(keys.fallback.as_str(), |(_, key)| key.as_str())
}

/// `menu_key` for given keys. The shelf's menus read the printed letters
/// (Face Buttons: a pad whose bottom button is printed A swaps A/B and X/Y,
/// `Pad::menu_code`), so Android's own pages must too, or the right-hand
/// button confirms in Apps while slot. says A (Odin 3).
pub(super) fn menu_key_in(keys: &MenuKeys, device: i32, code: i32) -> i32 {
    keys.controls.menu_slot(menu_pad_key(keys, device), code).unwrap_or(-1)
}

#[cfg(test)]
mod menu_key_tests {
    use super::*;
    use crate::controls::{Controls, Pad, BUILTIN};

    fn keys(pads: &[(&str, Option<(i32, i32)>)], fallback: &str) -> MenuKeys {
        let mut controls = Controls::default();
        let mut devices = Vec::new();
        for (i, (key, face)) in pads.iter().enumerate() {
            if let Some((right, printed)) = face { controls.pad_mut(key).set_face(*right, *printed).unwrap(); }
            devices.push((i as i32 + 1, (*key).to_owned()));
        }
        MenuKeys { rev: 1, devices, fallback: fallback.to_owned(), controls }
    }

    fn read(k: &MenuKeys, device: i32) -> [i32; 4] {
        [96, 97, 99, 100].map(|c| menu_key_in(k, device, c))
    }

    /// Issue #123: with A and B swapped in Settings > Controls, Android's
    /// pages read the keys as the shelf does.
    #[test]
    fn android_pages_read_swapped_a_and_b_as_the_shelf_does() {
        let mut controls = Controls::default();
        let mut pad = Pad::default();
        assert!(pad.map(4, 97)); // slot. A on the key Android calls B
        controls.pads.insert(BUILTIN.to_owned(), pad);
        let k = MenuKeys { rev: 1, devices: vec![(7, BUILTIN.to_owned())], fallback: BUILTIN.to_owned(), controls };
        assert_eq!(menu_key_in(&k, 7, 97), 96, "B key is slot.'s A");
        assert_eq!(menu_key_in(&k, 7, 96), 97, "A key is slot.'s B");
        assert_eq!(menu_key_in(&k, 7, 108), 108, "START unchanged");
        assert_eq!(menu_key_in(&k, 99, 97), 96, "unlisted device plays as the handheld");
    }

    #[test]
    fn face_buttons_layouts_read_as_printed() {
        // Odin 3: bottom button sends A, printed A; right sends B (a_bottom).
        let k = keys(&[("builtin#odin", Some((97, 96)))], "builtin#odin");
        assert_eq!(read(&k, 1), [96, 97, 99, 100]);
        // Thor: the printed A is the right button.
        let k = keys(&[("builtin#thor", Some((97, 97)))], "builtin#thor");
        assert_eq!(read(&k, 1), [97, 96, 100, 99]);
        // Default and Android-trusting pads.
        let k = keys(&[("builtin#konkr", None), ("xbox-fp", Some((96, 96)))], "builtin#konkr");
        assert_eq!(read(&k, 1), [96, 97, 99, 100]);
        assert_eq!(read(&k, 2), [96, 97, 99, 100]);
        // External Xbox set up like the Odin.
        let k = keys(&[("xbox-fp", Some((97, 96)))], "builtin#odin");
        assert_eq!(read(&k, 1), [96, 97, 99, 100]);
    }

    #[test]
    fn unknown_device_uses_the_fallback_pad_and_other_keys_are_unchanged() {
        let k = keys(&[("builtin#thor", Some((97, 97)))], "builtin#thor");
        assert_eq!(read(&k, 99), [97, 96, 100, 99]);
        let k = keys(&[("builtin#odin", Some((97, 96)))], "builtin#odin");
        assert_eq!(read(&k, 99), [96, 97, 99, 100]);
        for c in [108, 109, 19, 20, 21, 22] {
            assert_eq!(menu_key_in(&k, 1, c), menu_key_in(&keys(&[("x", None)], "x"), 1, c));
        }
        assert_eq!(menu_key_in(&k, 1, 108), 108, "START");
        assert_eq!(menu_key_in(&k, 1, 21), 21, "D-pad left");
    }
}

impl Engine {
    fn controls_now(&self) -> u64 { self.born.elapsed().as_millis() as u64 }

    /// Hand `menu_key` the controls when they or the controllers changed.
    pub(super) fn menu_keys_now(&self) -> MenuKeys {
        MenuKeys {
            rev: self.controls_rev,
            devices: self.pad_devices.iter().map(|d| (d.id, d.pad_key())).collect(),
            fallback: self.port_key(BUILTIN),
            controls: self.controls.clone(),
        }
    }

    pub(super) fn publish_menu_keys(&self) {
        let mut keys = MENU_KEYS.lock().unwrap_or_else(|e| e.into_inner());
        let fallback = self.port_key(BUILTIN);
        let same = keys.as_ref().is_some_and(|k| k.rev == self.controls_rev && k.fallback == fallback
            && k.devices.len() == self.pad_devices.len()
            && k.devices.iter().zip(&self.pad_devices).all(|((id, key), d)| *id == d.id && *key == d.pad_key()));
        if same { return; }
        *keys = Some(self.menu_keys_now());
        drop(keys);
        publish_own_controllers(&self.controls);
    }

    pub(super) fn persist_controls(&mut self) {
        self.controls_rev = self.controls_rev.wrapping_add(1);
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = self.controls.save(root) {
                set_error_message("Couldn't save controls.", &error);
            }
        }
    }

    fn device_fp(&self, device: i32) -> String {
        self.pad_devices.iter().find(|d| d.id == device)
            .map_or_else(|| BUILTIN.to_owned(), |d| d.fp.clone())
    }

    /// Where a device's keys and face layout are kept: per Controller style
    /// (variant) for the handheld's own controls, else its fingerprint.
    fn device_key(&self, device: i32) -> String {
        // An id slot. doesn't list (Android re-listed it) plays as the
        // handheld's current Controller style, as Android's pages read it.
        self.pad_devices.iter().find(|d| d.id == device)
            .map_or_else(|| self.port_key(BUILTIN), controls::Device::pad_key)
    }

    /// The handheld's own controls as listed now: the one pressed last, else
    /// the first with a known variant, else the first.
    fn builtin_device(&self) -> Option<&Device> {
        let own = || self.pad_devices.iter().filter(|d| d.fp == BUILTIN);
        self.builtin_pressed.and_then(|id| own().find(|d| d.id == id))
            .or_else(|| own().find(|d| !d.variant.is_empty()))
            .or_else(|| own().next())
    }

    /// The keys a port's page shows and changes for `fp`: the handheld's
    /// current Controller style for "builtin".
    fn port_key(&self, fp: &str) -> String {
        if fp != BUILTIN { return fp.to_owned(); }
        self.builtin_device().map_or_else(|| BUILTIN.to_owned(), Device::pad_key)
    }

    fn connected_fps(&self) -> Vec<String> {
        let mut fps: Vec<String> = Vec::new();
        for device in &self.pad_devices {
            if !fps.contains(&device.fp) { fps.push(device.fp.clone()); }
        }
        fps
    }

    fn pad_connected(&self, fp: &str) -> bool {
        fp == BUILTIN || self.pad_devices.iter().any(|d| d.fp == fp)
    }

    fn builtin_name() -> &'static str {
        if is_konkr() { "KONKR Controls" } else { "Built-in Controls" }
    }

    /// A controller's name as the Controls pages show it.
    fn pad_name(&self, fp: Option<&str>) -> String {
        let Some(fp) = fp else { return "None".into() };
        if fp == BUILTIN { return Self::builtin_name().into(); }
        let name = self.pad_devices.iter().find(|d| d.fp == fp).map(|d| d.name.clone())
            .or_else(|| Some(self.controls.pad(fp).name).filter(|n| !n.is_empty()))
            .unwrap_or_else(|| "Controller".into());
        let mut short: String = name.chars().take(22).collect();
        if !self.pad_connected(fp) { short.push_str(" (off)"); }
        short
    }

    pub(super) fn controls_moment(&self) -> controls::Moment {
        let playing = self.game.is_some() && matches!(self.overlay, ShelfOverlay::None);
        controls::Moment {
            playing,
            second_player: playing && self.game.as_ref().is_some_and(GameSession::takes_port2),
        }
    }

    /// The name a system's controls are filed under.
    pub(super) fn system_key(platform: Platform) -> &'static str {
        match platform {
            Platform::Gba => "gba", Platform::Gbc => "gbc", Platform::Gb => "gb",
            Platform::Nes => "nes", Platform::Snes => "snes", Platform::Md => "md",
            Platform::Psx => "psx",
            Platform::Tgcd => "tgcd",
            Platform::NeoGeo => "neogeo",
            // The Disk System is a NES with a drive: the NES controls.
            Platform::Fds => "nes",
            Platform::Psp => "psp",
            Platform::N64 => "n64",
            Platform::Ps2 => "ps2",
            Platform::Saturn => "saturn",
            Platform::Dreamcast => "dreamcast",
        }
    }

    /// The game being played, as its Controls are filed: its library URI.
    fn game_key(&self) -> Option<String> {
        self.game.as_ref().and(self.requested_uri.clone())
    }

    fn layout_scope(&self, platform: Platform, game: bool) -> Scope {
        let system = Self::system_key(platform);
        match self.game_key().filter(|_| game) {
            Some(game) => Scope::Game { system, game },
            None => Scope::System(system),
        }
    }

    /// The old X/Y Buttons setting: X/Y's role until a page chooses one.
    /// A game's page starts from the game's own X/Y Buttons, if it had one.
    fn default_xy(&self, game: bool) -> XyRole {
        let turbo = if game { self.live_game_options().turbo } else { self.settings.turbo };
        if turbo { XyRole::TurboAB } else { XyRole::BA }
    }

    /// Give the game being played its ports' Controls when they changed.
    pub(super) fn apply_layouts(&mut self, turbo: bool) {
        let Some(game) = self.game.as_ref() else { return };
        let wanted = (self.controls_rev, turbo);
        if game.has_layouts() && self.layouts_for == Some(wanted) { return; }
        let system = Self::system_key(self.current_cart_platform());
        let key = self.game_key();
        let default_xy = if turbo { XyRole::TurboAB } else { XyRole::BA };
        let layouts = [0, 1].map(|port| self.controls.resolve(system, key.as_deref(), port, default_xy));
        if let Some(game) = self.game.as_mut() { game.set_layouts(layouts); }
        self.layouts_for = Some(wanted);
    }

    /// Controls of a system (or of the game played): straight to Port 1's
    /// buttons where there is only one port (Game Boys).
    pub(super) fn layout_entry(platform: Platform, game: bool) -> ShelfOverlay {
        if controls::takes_port2(Self::system_key(platform)) {
            ShelfOverlay::LayoutPorts { platform, game, row: 0 }
        } else {
            ShelfOverlay::LayoutPort { platform, game, port: 0, row: 0 }
        }
    }

    /// Where B leaves a system's (or the game's) Controls for.
    fn layout_exit(platform: Platform, game: bool) -> ShelfOverlay {
        if game { ShelfOverlay::PauseSettings { row: 3 } }
        else { ShelfOverlay::ScreenSystemSettings { platform, row: Self::system_page_rows(platform).len() - 1 } }
    }

    fn slot_bit(&mut self, mask: u16, pressed: bool) {
        if pressed {
            self.buttons |= mask;
            self.unseen_presses |= mask;
            self.held_releases &= !mask;
        } else if self.unseen_presses & mask != 0 {
            self.held_releases |= mask;
        } else {
            self.buttons &= !mask;
        }
    }

    /// Changed hotkeys, in a game: true when the key was a hotkey's (or the
    /// Hotkey Button), so it doesn't reach the game.
    pub(super) fn custom_hotkey(&mut self, code: i32, pressed: bool) -> bool {
        let button = self.controls.hotkeys.hotkey_button();
        if !pressed {
            if let Some(action) = self.hk_releases.remove(&code) {
                self.run_hotkey(action, false);
                return true;
            }
            if button != 0 && code == button {
                self.hk_mod_down = false;
                if button == 109 {
                    // A SELECT that made no hotkey is the game's: a tap.
                    if !self.hk_chorded && !self.hk_forwarded {
                        self.buttons |= ButtonMask::SELECT;
                        self.select_tap_frames = super::select_tap_frames_for(
                            self.select_tap_held.elapsed());
                    } else {
                        self.buttons &= !ButtonMask::SELECT;
                    }
                }
                return true;
            }
            if code == 109 { self.slot_bit(ButtonMask::SELECT, false); return true; }
            // A PlayStation game's L2 / R2 release reaches it below.
            return matches!(code, 104..=107) && !(self.controls.hotkeys.disc && matches!(code, 104..=107));
        }
        if !matches!(self.overlay, ShelfOverlay::None) { return false; }
        if button != 0 && code == button {
            self.hk_mod_down = true;
            self.select_tap_held = std::time::Instant::now();
            self.hk_chorded = false;
            self.hk_forwarded = false;
            return true;
        }
        // Another Hotkey Button: SELECT is only the game's button.
        if code == 109 { self.slot_bit(ButtonMask::SELECT, true); return true; }
        let boktai = self.game.as_ref().is_some_and(GameSession::solar);
        let action = self.controls.hotkeys.action_for(self.hk_mod_down, code, boktai)
            // A+B+START+SELECT is the Game Boy soft reset: leave it to the game.
            .filter(|a| !(*a == Action::SaveEject && self.buttons & (ButtonMask::A | ButtonMask::B) != 0));
        if let Some(action) = action {
            if self.hk_mod_down {
                self.hk_chorded = true;
                if button == 109 { self.buttons &= !ButtonMask::SELECT; }
            }
            self.hk_releases.insert(code, action);
            self.run_hotkey(action, true);
            return true;
        }
        if self.hk_mod_down && button == 109 && !self.hk_chorded && !self.hk_forwarded {
            // SELECT + a button that is no hotkey: both reach the game.
            self.hk_forwarded = true;
            self.buttons |= ButtonMask::SELECT;
        }
        // L2, R2, L3 and R3 are slot.'s keys, never a game's (but a
        // PlayStation game plays L2 and R2).
        matches!(code, 104..=107) && !(self.controls.hotkeys.disc && matches!(code, 104..=107))
    }

    pub(super) fn run_hotkey(&mut self, action: Action, pressed: bool) {
        let linked = self.game.as_ref().is_some_and(GameSession::linked);
        match action {
            // A Link's frames belong to both players: no time travel.
            Action::FastForward => if !linked { self.fast_forward_key(pressed) },
            Action::Rewind => if !linked { self.rewind_key(pressed) },
            _ if !pressed => {}
            Action::GameMenu => self.slot_button_tap(),
            Action::Screen => self.open_screen_shortcut(),
            Action::SaveEject => {
                self.mode_last_tap = None;
                self.mode_down_at = None;
                crate::game::log_launch_timing("Exit requested by the Save and Eject hotkey");
                self.handle(Input::Exit);
            }
            Action::Multiplayer => self.open_multiplayer_shortcut(),
            Action::SaveState => self.shortcut(103),
            Action::LoadState => self.shortcut(102),
            Action::ShaderPrev => self.shortcut(97),
            Action::ShaderNext => self.shortcut(96),
            Action::Color => self.shortcut(100),
            Action::PalettePrev => self.shortcut(104),
            Action::PaletteNext => self.shortcut(105),
            Action::Bigger => self.shortcut(19),
            Action::Smaller => self.shortcut(20),
            Action::RunAheadDown => self.shortcut(21),
            Action::RunAheadUp => self.shortcut(22),
            Action::Screenshot => self.screenshot_requested = true,
            Action::SunDown | Action::SunUp => {
                if !linked && self.game.as_ref().is_some_and(GameSession::solar) {
                    self.nudge_sun(action == Action::SunUp);
                } else if !linked && self.game.as_ref().is_some_and(GameSession::motion) {
                    self.nudge_motion(action == Action::SunUp);
                }
            }
        }
    }

    /// Port 1 follows the hands (Andrew, 2026-11-29: the Thor lost its
    /// controls in a Game Boy game until slot. restarted). In a game, a
    /// controller pressing while not on Port 1 takes it when Port 1's
    /// controller is gone (the Thor's own controls can come back under a
    /// new name after sleep), or - the handheld's own controls only, in a
    /// one-player game - when Port 1's controller hasn't pressed a thing
    /// since slot. started. A connected controller in use keeps Port 1.
    pub(super) fn reclaim_port1(&mut self, fp: &str, stick: bool) {
        if self.controls.port_of(fp) == Some(0) { return; }
        let owner = self.controls.on_port(0).unwrap_or("").to_owned();
        let owner_gone = owner.is_empty() || !self.pad_connected(&owner);
        // Still for PORT1_IDLE: since its last press, or, never pressed
        // yet, since slot. started (review 2026-11-30: a pad not pressed
        // yet this run used to count as idle at once).
        let owner_idle = match self.pressed_fps.iter().find(|(p, _)| *p == owner) {
            Some((_, at)) => at.elapsed() >= controls::PORT1_IDLE,
            None => self.controls_started.elapsed() >= controls::PORT1_IDLE,
        };
        let Some(why) = controls::port1_takeover(self.controls_moment(), fp, stick, owner_gone, owner_idle)
            else { return };
        crate::game::log_launch_timing(&format!("Controller 1 reassigned: {owner:?} ({why}) -> {fp:?}"));
        self.controls.assign(0, fp);
        // A controller that isn't there doesn't keep Port 2 either.
        if owner_gone && self.controls.on_port(1) == Some(owner.as_str()) {
            self.controls.clear_port(1);
        }
        if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
            self.controls.remember(&found);
        }
        self.persist_controls();
        set_message(format!("Controller 1: {}", self.pad_name(Some(fp))));
    }

    /// Whether the handheld has L3 and R3: Android says so (but the KONKR's
    /// Xbox-like pad claims them without sticks), or slot. saw one pressed.
    pub(super) fn refresh_sticks(&mut self) {
        let reported = !is_konkr()
            && self.pad_devices.iter().any(|d| d.fp == BUILTIN && d.sticks);
        self.controls.hotkeys.sticks = reported || self.controls.builtin_sticks;
    }

    /// A key from one of Android's input devices.
    pub(super) fn pad_key(&mut self, device: i32, code: i32, pressed: bool, stick: bool) {
        let held = if stick { code | STICK_KEY } else { code };
        if !self.game.as_ref().is_some_and(GameSession::port2_is_remote) {
            self.port2_remote_noticed = false;
        }
        if !pressed {
            if matches!(self.controls_listen, Some(Listen::Hotkey { .. })) && !stick {
                let key = self.device_key(device);
                if self.controls.slot_code(&key, code, false) == Some(self.controls.hotkeys.hotkey_button()) {
                    self.hk_listen_mod = false;
                }
            }
            match self.pad_held.release(device, held) {
                Some(Sink::Slot(slot)) => self.handle(Input::Key(slot, false)),
                Some(Sink::Port2(slot)) => self.release_port2(slot),
                Some(Sink::Nowhere) | None => {}
            }
            return;
        }
        if self.pad_held.holds(device, held) { return; }
        let fp = self.device_fp(device);
        // Keys and face layout: per Controller style for the handheld's own.
        let key = self.device_key(device);
        if fp == BUILTIN && self.pad_devices.iter().any(|d| d.id == device) {
            self.builtin_pressed = Some(device);
        }
        if fp == BUILTIN && !stick && matches!(code, 106 | 107) && !self.controls.builtin_sticks {
            self.controls.builtin_sticks = true;
            self.refresh_sticks();
            self.persist_controls();
        }
        if self.controls_listen.is_some() {
            self.pad_held.press(device, held, Sink::Nowhere);
            if !stick { self.listened(&fp, &key, code); }
            return;
        }
        // A handheld whose own controls Android doesn't report as built-in
        // (or none at all): the first controller pressed plays on Port 1.
        if fp == BUILTIN { self.builtin_seen = true; }
        let builtin_here = self.builtin_seen || self.pad_devices.iter().any(|d| d.fp == BUILTIN);
        if !builtin_here && fp != BUILTIN && self.controls.on_port(0) == Some(BUILTIN)
            && self.controls.port_of(&fp).is_none()
        {
            self.controls.assign(0, &fp);
            self.controls.auto_port1 = true;
            if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                self.controls.remember(&found);
            }
            self.persist_controls();
        } else if self.controls.claim_free_port(&fp) {
            if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                self.controls.remember(&found);
            }
            self.persist_controls();
            set_message(format!("Controller 2: {}", self.pad_name(Some(fp.as_str()))));
        }
        self.reclaim_port1(&fp, stick);
        match self.pressed_fps.iter_mut().find(|(p, _)| *p == fp) {
            Some(entry) => entry.1 = std::time::Instant::now(),
            None => self.pressed_fps.push((fp.clone(), std::time::Instant::now())),
        }
        let port = self.controls.port_of(&fp);
        // A DualShock game reads the left stick itself (pad_analog): its
        // D-pad copy would press the D-pad too. Menus still use it.
        if stick && self.sticks_are_analog() && self.controls_moment().playing {
            self.pad_held.press(device, held, Sink::Nowhere);
            return;
        }
        let Some(slot) = self.controls.slot_code(&key, code, stick) else {
            self.pad_held.press(device, held, Sink::Nowhere);
            return;
        };
        let moment = self.controls_moment();
        // The first face-button press of a controller never set up opens
        // Face Buttons on its port's page (once: cancel keeps the layout).
        // Never for the handheld's own controls: Android's codes are
        // trusted (its A confirms) in every Controller style; Face Buttons
        // stays there as a per-style override.
        if !stick && !moment.playing && fp != BUILTIN && matches!(code, 96 | 97 | 99 | 100) {
            if let Some(port) = port {
                if !self.controls.pad(&key).face_asked {
                    self.pad_held.press(device, held, Sink::Nowhere);
                    self.start_face_setup(port, true);
                    return;
                }
            }
        }
        // Menus read the printed letters (Xbox-labelled pads swap A/B, X/Y);
        // games read positions.
        let slot = if moment.playing { slot } else {
            // Stick codes (19-22) pass through menu_code unchanged.
            let menu = if stick { slot } else { self.controls.menu_slot(&key, code).unwrap_or(slot) };
            if !stick {
                crate::debug_log::log(crate::debug_log::Level::Debug, "keys", &format!(
                    "menu key: device {device} ({}) code {code} -> slot {slot} -> menu {menu}{}",
                    if fp == BUILTIN { "builtin" } else { "external" },
                    if menu != slot { " (Face Buttons: A bottom)" } else { "" }));
            }
            menu
        };
        let sink = controls::sink(port, slot, moment);
        self.pad_held.press(device, held, sink);
        match sink {
            Sink::Slot(slot) => self.handle(Input::Key(slot, true)),
            Sink::Port2(slot) => self.press_port2(slot),
            Sink::Nowhere => {
                if port == Some(1) && self.controls_moment().playing
                    && self.game.as_ref().is_some_and(GameSession::port2_is_remote)
                    && !self.port2_remote_noticed
                {
                    self.port2_remote_noticed = true;
                    set_message("Controller 2 is off during Multiplayer.".into());
                }
            }
        }
    }

    /// Whether the game in play reads analog sticks (a PlayStation disc with
    /// the DualShock pad).
    pub(super) fn sticks_are_analog(&self) -> bool {
        self.game.is_some() && self.current_cart_platform() == Platform::Psx
            && self.settings.psx_dualshock
    }

    /// A controller's two sticks (left x, y, right x, y; -1..1), for the
    /// port it plays on.
    pub(super) fn pad_analog(&mut self, device: i32, sticks: [f32; 4]) {
        if !self.sticks_are_analog() { return; }
        let fp = self.device_fp(device);
        let Some(port) = self.controls.port_of(&fp) else { return };
        // Sticks only reach the game while it plays, centred otherwise.
        let sticks = if self.controls_moment().playing { sticks } else { [0.0; 4] };
        if let Some(game) = self.game.as_mut() { game.set_analog(port, sticks); }
    }

    /// The button pressed while a Map or Detect waited for one.
    /// `key`: where the pressing device's keys are kept (Device::pad_key).
    fn listened(&mut self, fp: &str, key: &str, code: i32) {
        let Some(listen) = self.controls_listen.take() else { return };
        // The slot. button only cancels (but Hotkey Button + slot. is a hotkey).
        let hotkey_with_mod = matches!(listen, Listen::Hotkey { .. }) && self.hk_listen_mod;
        if code == MODE && !hotkey_with_mod { self.hk_listen_mod = false; return; }
        match listen {
            Listen::Controller { port, .. } => {
                self.controls.assign(port, fp);
                if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                    self.controls.remember(&found);
                }
                self.persist_controls();
            }
            Listen::Face { port, right, auto, .. } => {
                if self.controls.on_port(port) != Some(fp) {
                    self.controls_listen = Some(listen);
                    return;
                }
                if right == 0 {
                    if !matches!(code, 96 | 97) {
                        set_message("Press the right one of the four face buttons.".into());
                        self.controls_listen = Some(listen);
                        return;
                    }
                    self.controls_listen = Some(Listen::Face {
                        port, right: code, auto,
                        until: self.controls_now() + controls::FACE_LISTEN_MS,
                    });
                    return;
                }
                match self.controls.pad_mut(key).set_face(right, code) {
                    Ok(()) => {
                        self.persist_controls();
                        let pad = self.controls.pad(key);
                        set_message(if pad.a_bottom {
                            "Set up: menus confirm with A (bottom); games read A on the right.".into()
                        } else {
                            "Set up: A is on the right, in menus and games.".into()
                        });
                    }
                    Err(why) => {
                        set_message(why.into());
                        self.controls_listen = Some(Listen::Face {
                            port, right, auto,
                            until: self.controls_now() + controls::FACE_LISTEN_MS,
                        });
                    }
                }
            }
            Listen::Key { port, button, .. } => {
                if self.controls.on_port(port) != Some(fp) {
                    // Another controller: keep waiting for this port's.
                    self.controls_listen = Some(listen);
                    return;
                }
                let pad = self.controls.pad_mut(key);
                let holder = pad.button_for(code);
                if pad.map(button, code) {
                    self.persist_controls();
                } else if let Some(holder) = holder {
                    let holder = controls::BUTTONS[holder].0;
                    set_message(format!("Menus need this key for {holder}. Move {holder} first."));
                }
            }
            Listen::Console { port, button, .. } => {
                if self.controls.on_port(port) != Some(fp) {
                    self.controls_listen = Some(listen);
                    return;
                }
                let ShelfOverlay::LayoutPort { platform, game, .. } = self.overlay else { return };
                // The key as slot. reads it (Settings > Controls), then its
                // joypad bit: L2, R2, L3 and R3 are slot.'s, not the game's
                // (a PlayStation game plays L2 and R2).
                let slot = self.controls.slot_code(key, code, false)
                    .map_or(0, |slot| super::game_controls(slot, platform == Platform::Psx));
                if slot == 0 {
                    set_message("This button can't play in games.".into());
                    return;
                }
                let scope = self.layout_scope(platform, game);
                self.controls.map_console(&scope, port, button, slot);
                self.persist_controls();
            }
            Listen::Hotkey { action, .. } => {
                // Hotkeys are Port 1's.
                let Some(slot) = self.controls.slot_code(key, code, false)
                    .filter(|_| self.controls.on_port(0) == Some(fp)) else {
                    self.controls_listen = Some(listen);
                    return;
                };
                let hotkeys = &self.controls.hotkeys;
                if slot == hotkeys.hotkey_button() {
                    // The Hotkey Button: now the key that goes with it.
                    self.hk_listen_mod = true;
                    self.controls_listen = Some(listen);
                    return;
                }
                // Game buttons always go with the Hotkey Button.
                let combo = hotkeys.combo_for_key(self.hk_listen_mod, slot);
                let button = hotkeys.button_name();
                self.hk_listen_mod = false;
                match self.controls.hotkeys.set(action, combo) {
                    Err(owner) => set_message(format!("{} is {}'s.",
                        controls::hotkey_key_name(slot), owner.label())),
                    Ok(lost) => {
                        if let Some(lost) = lost {
                            set_message(format!("{}: none", lost.label()));
                        } else if combo.modifier && matches!(slot, 104 | 105) {
                            set_message(format!("In Boktai, {button} + {} sets the sun.",
                                controls::hotkey_key_name(slot)));
                        }
                        self.persist_controls();
                    }
                }
            }
        }
    }

    fn press_port2(&mut self, slot: i32) {
        let mask = super::game_controls(slot, self.current_cart_platform() == Platform::Psx);
        self.buttons2 |= mask;
        self.unseen2 |= mask;
        self.held_releases2 &= !mask;
    }

    fn release_port2(&mut self, slot: i32) {
        let mask = super::game_controls(slot, self.current_cart_platform() == Platform::Psx);
        if self.unseen2 & mask != 0 { self.held_releases2 |= mask; }
        else { self.buttons2 &= !mask; }
    }

    /// After a real frame read Port 2: apply its releases.
    pub(super) fn port2_frame_done(&mut self) {
        self.unseen2 = 0;
        self.buttons2 &= !self.held_releases2;
        self.held_releases2 = 0;
    }

    /// Android's controller list changed: a controller came or went.
    pub(super) fn controllers_changed(&mut self, devices: Vec<Device>) {
        let gone: Vec<Device> = self.pad_devices.iter()
            .filter(|old| !devices.iter().any(|d| d.id == old.id)).cloned().collect();
        // Every identity of the handheld's own controls is "builtin" (a
        // Controller style switch re-lists the same device id under another
        // descriptor), and saved controls from before move over to it.
        let (devices, adopted) = self.controls.adopt_devices(&self.pad_devices, devices);
        if adopted {
            crate::game::log_launch_timing(&format!("Controls: handheld identities {:?}; ports {:?}",
                self.controls.own, self.controls.ports));
            self.persist_controls();
        }
        let mut remembered = false;
        for device in &devices { remembered |= self.controls.remember(device); }
        if remembered { self.persist_controls(); }
        let moment = self.controls_moment();
        self.pad_devices = devices;
        self.refresh_sticks();
        // Port 1 was only lent to a controller while the handheld's own
        // controls weren't listed: now they are, they take it back.
        if self.controls.auto_port1 && self.pad_devices.iter().any(|d| d.fp == BUILTIN)
            && self.controls.on_port(0) != Some(BUILTIN)
        {
            self.controls.assign(0, BUILTIN);
            self.persist_controls();
            set_message(format!("Controller 1: {}", Self::builtin_name()));
        }
        for device in gone {
            for sink in self.pad_held.drop_device(device.id) {
                match sink {
                    Sink::Slot(slot) => self.handle(Input::Key(slot, false)),
                    Sink::Port2(slot) => self.release_port2(slot),
                    Sink::Nowhere => {}
                }
            }
            if self.pad_connected(&device.fp) { continue; }
            let Some(port) = self.controls.port_of(&device.fp) else { continue };
            if !moment.playing || (port == 1 && !moment.second_player) { continue; }
            // Pause, as the slot. button does: nobody plays on without a controller.
            self.buttons = 0;
            self.buttons2 = 0;
            self.game_accum = 0.0;
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
            self.reset_time_controls();
            RUMBLE_STRENGTH.store(0, Ordering::Release);
            self.overlay = ShelfOverlay::GameMenu { row: 0 };
            set_message(format!("Controller {} disconnected.", port + 1));
        }
    }

    /// Handheld's Own on a port's page. A controller of its own (an identity
    /// of the handheld no rule caught, e.g. a vendor controller mode seen
    /// for the first time) becomes one of the handheld's; on the handheld's
    /// own controls, the Controller style in use now stops being one.
    /// MainActivity reads the lists back (nativeOwnControllers) on its next
    /// controller push.
    fn toggle_own(&mut self, fp: &str) {
        let (target, yes) = if fp == BUILTIN {
            match self.builtin_device().map(|d| d.variant.clone()).filter(|v| !v.is_empty()) {
                Some(variant) => (variant, false),
                None => {
                    set_message("Android lists these as the handheld's own.".into());
                    return;
                }
            }
        } else {
            (fp.to_owned(), true)
        };
        let devices = std::mem::take(&mut self.pad_devices);
        self.pad_devices = self.controls.set_own(&target, yes, devices);
        publish_own_controllers(&self.controls);
        crate::game::log_launch_timing(&format!("Controls: Handheld's Own {} for {target}", if yes { "on" } else { "off" }));
        self.persist_controls();
        self.refresh_sticks();
        set_message(if yes { "This controller is now the handheld's own.".into() }
            else { "This controller is now one of its own.".into() });
    }

    /// Face Buttons on `port`'s page: listen for its right face button, then
    /// the one printed A. `auto` (a controller never set up pressed a face
    /// button in a menu): it is marked asked first, so a cancel or timeout
    /// keeps the layout it has and the prompt never comes back on its own.
    pub(super) fn start_face_setup(&mut self, port: usize, auto: bool) {
        if auto {
            if let Some(fp) = self.controls.on_port(port).map(str::to_owned) {
                self.controls.pad_mut(&fp).face_asked = true;
                self.persist_controls();
            }
            let row = controls::port_rows(true).iter().position(|r| *r == PortRow::Face).unwrap_or(0);
            self.overlay = ShelfOverlay::ControlsPort { port, row };
            set_message(format!("New controller on Port {}: let's set up its face buttons.", port + 1));
        }
        self.controls_listen = Some(Listen::Face {
            port, right: 0, auto, until: self.controls_now() + controls::FACE_LISTEN_MS,
        });
    }

    /// Keys of Settings > Controls and its Port pages.
    pub(super) fn controls_menu_key(&mut self, code: i32) {
        // A Map or Detect takes the next button itself (pad_key).
        if self.controls_listen.is_some() { return; }
        let now = self.controls_now();
        match self.overlay {
            ShelfOverlay::ControlsSettings { row } => match code {
                19 | 20 => self.overlay = ShelfOverlay::ControlsSettings {
                    row: move_menu_row(row, code, 4),
                },
                96 if row < PORTS => self.overlay = ShelfOverlay::ControlsPort { port: row, row: 0 },
                96 if row == PORTS => self.overlay = ShelfOverlay::Hotkeys { row: 0 },
                96 => {
                    self.controls.reset_all();
                    self.persist_controls();
                    set_message("Controls reset to default.".into());
                }
                97 => self.overlay = ShelfOverlay::Settings { row: 4 },
                108 => self.overlay = ShelfOverlay::None,
                _ => {}
            },
            ShelfOverlay::ControlsPort { port, row } => {
                let fp = self.controls.on_port(port).map(str::to_owned);
                let rows = controls::port_rows(fp.is_some());
                let line = rows.get(row).copied().unwrap_or(PortRow::Controller);
                match (code, line) {
                    (19 | 20, _) => self.overlay = ShelfOverlay::ControlsPort {
                        port, row: move_menu_row(row, code, rows.len()),
                    },
                    (21 | 22, PortRow::Controller) => {
                        let connected = self.connected_fps();
                        self.controls.cycle(port, code == 22, &connected);
                        self.persist_controls();
                        let rows = controls::port_rows(self.controls.on_port(port).is_some());
                        self.overlay = ShelfOverlay::ControlsPort { port, row: row.min(rows.len() - 1) };
                    }
                    (96, PortRow::Controller) => {
                        self.controls_listen = Some(Listen::Controller {
                            port, until: now + controls::LISTEN_MS,
                        });
                    }
                    (96, PortRow::Face) => match fp.as_deref() {
                        Some(fp) if self.pad_connected(fp) => self.start_face_setup(port, false),
                        _ => set_message("Turn on the controller first.".into()),
                    },
                    (96, PortRow::Button(button)) => match fp.as_deref() {
                        Some(fp) if self.pad_connected(fp) => {
                            self.controls_listen = Some(Listen::Key {
                                port, button, until: now + controls::LISTEN_MS,
                            });
                        }
                        _ => set_message("Turn on the controller first.".into()),
                    },
                    (100, PortRow::Button(button)) => if let Some(fp) = fp.as_deref() {
                        let key = self.port_key(fp);
                        if self.controls.pad_mut(&key).clear(button) {
                            self.persist_controls();
                        } else {
                            set_message(format!("Menus need {}. Map it to another key.",
                                controls::BUTTONS[button].0));
                        }
                    },
                    (21 | 22 | 96, PortRow::Stick) => if let Some(fp) = fp.as_deref() {
                        let key = self.port_key(fp);
                        let pad = self.controls.pad_mut(&key);
                        pad.stick_off = !pad.stick_off;
                        self.persist_controls();
                    },
                    (21 | 22 | 96, PortRow::Own) => if let Some(fp) = fp.as_deref() {
                        self.toggle_own(fp);
                        let rows = controls::port_rows(self.controls.on_port(port).is_some());
                        self.overlay = ShelfOverlay::ControlsPort { port, row: row.min(rows.len() - 1) };
                    },
                    (96, PortRow::Reset) => if let Some(fp) = fp.as_deref() {
                        let key = self.port_key(fp);
                        self.controls.pad_mut(&key).reset();
                        self.persist_controls();
                        set_message(format!("Port {} reset to default.", port + 1));
                    },
                    (97, _) => self.overlay = ShelfOverlay::ControlsSettings { row: port },
                    (108, _) => self.overlay = ShelfOverlay::None,
                    _ => {}
                }
            }
            ShelfOverlay::LayoutPorts { platform, game, row } => {
                let system = Self::system_key(platform);
                let ports = if controls::takes_port2(system) { 2 } else { 1 };
                match code {
                    19 | 20 => self.overlay = ShelfOverlay::LayoutPorts {
                        platform, game, row: move_menu_row(row, code, ports + 1),
                    },
                    96 if row < ports => self.overlay = ShelfOverlay::LayoutPort {
                        platform, game, port: row, row: 0,
                    },
                    96 => {
                        match (game, self.game_key()) {
                            (true, Some(key)) => self.controls.reset_game(&key),
                            _ => for port in 0..PORTS {
                                self.controls.reset_layout(&Scope::System(system), port);
                            },
                        }
                        self.persist_controls();
                        set_message("Controls reset to default.".into());
                    }
                    97 => self.overlay = Self::layout_exit(platform, game),
                    108 if !game => self.overlay = ShelfOverlay::None,
                    _ => {}
                }
            }
            ShelfOverlay::LayoutPort { platform, game, port, row } => {
                let scope = self.layout_scope(platform, game);
                let rows = controls::layout_rows(scope.system());
                let line = rows.get(row).copied().unwrap_or(LayoutRow::Reset);
                let default_xy = self.default_xy(game);
                match (code, line) {
                    (19 | 20, _) => self.overlay = ShelfOverlay::LayoutPort {
                        platform, game, port, row: move_menu_row(row, code, rows.len()),
                    },
                    (96, LayoutRow::Button(button)) => match self.controls.on_port(port) {
                        Some(fp) if self.pad_connected(fp) => {
                            self.controls_listen = Some(Listen::Console {
                                port, button, until: now + controls::LISTEN_MS,
                            });
                        }
                        _ => set_message(format!("Choose Port {}'s controller first.", port + 1)),
                    },
                    (100, LayoutRow::Button(button)) => {
                        self.controls.clear_console(&scope, port, button);
                        self.persist_controls();
                    }
                    (21 | 22 | 96, LayoutRow::Xy) => {
                        self.controls.cycle_xy(&scope, port, code != 21, default_xy);
                        self.persist_controls();
                    }
                    (21 | 22 | 96, LayoutRow::Shoulders) => {
                        self.controls.cycle_shoulders(&scope, port, code != 21);
                        self.persist_controls();
                    }
                    (96, LayoutRow::Reset) => {
                        self.controls.reset_layout(&scope, port);
                        self.persist_controls();
                        set_message(format!("Port {} reset to default.", port + 1));
                    }
                    (97, _) if !controls::takes_port2(scope.system()) =>
                        self.overlay = Self::layout_exit(platform, game),
                    (97, _) => self.overlay = ShelfOverlay::LayoutPorts { platform, game, row: port },
                    (108, _) if !game => self.overlay = ShelfOverlay::None,
                    _ => {}
                }
            }
            ShelfOverlay::Hotkeys { row } => {
                let rows = controls::hotkey_rows();
                match (code, rows.get(row).copied().unwrap_or(HotkeyRow::Reset)) {
                    (19 | 20, _) => self.overlay = ShelfOverlay::Hotkeys {
                        row: move_menu_row(row, code, rows.len()),
                    },
                    (21 | 22 | 96, HotkeyRow::Button) => {
                        self.controls.hotkeys.cycle_button(code != 21);
                        self.persist_controls();
                    }
                    (96 | 100, HotkeyRow::Action(action)) if action.fixed() => {
                        set_message(format!("{} is always {}.", action.label(),
                            self.controls.hotkeys.label(action)));
                    }
                    (96, HotkeyRow::Action(action)) => {
                        self.hk_listen_mod = false;
                        self.controls_listen = Some(Listen::Hotkey { action, until: now + controls::LISTEN_MS });
                    }
                    (100, HotkeyRow::Action(action)) => {
                        self.controls.hotkeys.clear(action);
                        self.persist_controls();
                    }
                    (96, HotkeyRow::Reset) => {
                        self.controls.hotkeys = Default::default();
                        self.persist_controls();
                        set_message("Hotkeys reset to default.".into());
                    }
                    (97, _) => self.overlay = ShelfOverlay::ControlsSettings { row: PORTS },
                    (108, _) => self.overlay = ShelfOverlay::None,
                    _ => {}
                }
            }
            _ => {}
        }
    }

    /// Rows, selection and scroll of the Controls page on screen, if any.
    fn controls_lines(&self) -> Option<(String, Vec<ControlsLine>, usize, Vec<(&'static str, &'static str)>)> {
        let now = self.controls_now();
        let line = |label: &str, value: String, cycles: bool| ControlsLine {
            label: label.to_owned(), value, cycles, lit: true,
        };
        let dim = |mut line: ControlsLine, lit: bool| { line.lit = lit; line };
        match self.overlay {
            ShelfOverlay::ControlsSettings { row } => Some(("CONTROLS".into(), vec![
                line("Port 1", self.pad_name(self.controls.on_port(0)), false),
                line("Port 2", self.pad_name(self.controls.on_port(1)), false),
                line("Hotkeys", String::new(), false),
                line("Reset to Default", String::new(), false),
            ], row, vec![("A", "Select"), ("B", "Back")])),
            ShelfOverlay::ControlsPort { port, row } => {
                let fp = self.controls.on_port(port);
                let pad = fp.map(|fp| self.controls.pad(&self.port_key(fp))).unwrap_or_default();
                let listen = self.controls_listen;
                let lines: Vec<ControlsLine> = controls::port_rows(fp.is_some()).into_iter().map(|item| match item {
                    PortRow::Controller => line("Controller", match listen {
                        Some(l @ Listen::Controller { .. }) =>
                            format!("Press any button... {}", l.seconds_left(now)),
                        _ => self.pad_name(fp),
                    }, true),
                    PortRow::Face => line("Face Buttons", match listen {
                        Some(l @ Listen::Face { right: 0, .. }) =>
                            format!("Press the RIGHT face button... {}", l.seconds_left(now)),
                        Some(l @ Listen::Face { .. }) =>
                            format!("Now press the one printed A... {}", l.seconds_left(now)),
                        _ if !pad.face_asked => "Set Up".into(),
                        _ if pad.a_bottom => "A at the bottom".into(),
                        _ => "A on the right".into(),
                    }, false),
                    PortRow::Button(button) => line(controls::BUTTONS[button].0, match listen {
                        Some(l @ Listen::Key { button: b, .. }) if b == button =>
                            format!("Press a button... {}", l.seconds_left(now)),
                        _ => pad.bind(button).map_or_else(|| "None".into(), controls::key_name),
                    }, false),
                    PortRow::Stick => line("Left Stick",
                        if pad.stick_off { "Off".into() } else { "D-Pad".into() }, true),
                    PortRow::Own => line("Handheld's Own",
                        if fp == Some(BUILTIN) { "Yes".into() } else { "No".into() }, true),
                    PortRow::Reset => line("Reset to Default", String::new(), false),
                }).collect();
                let item = controls::port_rows(fp.is_some()).get(row).copied();
                let hints = match (listen, item) {
                    (Some(_), _) => vec![("SLOT", "Cancel")],
                    (None, Some(PortRow::Controller)) => vec![("SWAP", "Change"), ("A", "Detect"), ("B", "Back")],
                    (None, Some(PortRow::Button(_))) => vec![("A", "Map"), ("Y", "Clear"), ("B", "Back")],
                    (None, Some(PortRow::Face)) => vec![("A", "Set Up"), ("B", "Back")],
                    (None, Some(PortRow::Stick | PortRow::Own)) => vec![("SWAP", "Change"), ("B", "Back")],
                    _ => vec![("A", "Select"), ("B", "Back")],
                };
                Some((format!("PORT {}", port + 1), lines, row, hints))
            }
            ShelfOverlay::LayoutPorts { platform, game, row } => {
                let system = Self::system_key(platform);
                let mut lines = vec![line("Port 1", String::new(), false)];
                if controls::takes_port2(system) { lines.push(line("Port 2", String::new(), false)); }
                lines.push(line("Reset to Default", String::new(), false));
                let heading = if game { "GAME CONTROLS".to_owned() }
                    else { format!("{} CONTROLS", platform.name().to_uppercase()) };
                Some((heading, lines, row, vec![("A", "Select"), ("B", "Back")]))
            }
            ShelfOverlay::LayoutPort { platform, game, port, row } => {
                let scope = self.layout_scope(platform, game);
                let system = scope.system();
                let listen = self.controls_listen;
                let default_xy = self.default_xy(game);
                let rows = controls::layout_rows(system);
                let lines: Vec<ControlsLine> = rows.iter().map(|item| match *item {
                    LayoutRow::Button(button) => {
                        let (slot, own) = self.controls.bind(&scope, port, button);
                        let name = controls::console_buttons(system)[button].name;
                        match listen {
                            Some(l @ Listen::Console { button: b, .. }) if b == button =>
                                line(name, format!("Press a button... {}", l.seconds_left(now)), false),
                            _ => dim(line(name, controls::slot_button_name(slot).into(), false), own),
                        }
                    }
                    LayoutRow::Xy => {
                        let (role, own) = self.controls.xy(&scope, port, default_xy);
                        dim(line("X / Y", role.label().into(), true), own)
                    }
                    LayoutRow::Shoulders => {
                        let (role, own) = self.controls.shoulders(&scope, port);
                        dim(line("L1 / R1", role.label().into(), true), own)
                    }
                    LayoutRow::Reset => line("Reset to Default", String::new(), false),
                }).collect();
                let hints = match (listen, rows.get(row)) {
                    (Some(_), _) => vec![("SLOT", "Cancel")],
                    (None, Some(LayoutRow::Button(_))) => vec![("A", "Map"), ("Y", "Clear"), ("B", "Back")],
                    (None, Some(LayoutRow::Xy | LayoutRow::Shoulders)) => vec![("SWAP", "Change"), ("B", "Back")],
                    _ => vec![("A", "Select"), ("B", "Back")],
                };
                let single = !controls::takes_port2(system);
                let heading = match (game, single) {
                    (true, true) => "GAME CONTROLS".to_owned(),
                    (true, false) => format!("GAME PORT {}", port + 1),
                    (false, true) => format!("{} CONTROLS", platform.name().to_uppercase()),
                    (false, false) => format!("{} PORT {}", platform.name().to_uppercase(), port + 1),
                };
                Some((heading, lines, row, hints))
            }
            ShelfOverlay::Hotkeys { row } => {
                let hk = &self.controls.hotkeys;
                let listen = self.controls_listen;
                let rows = controls::hotkey_rows();
                let lines: Vec<ControlsLine> = rows.iter().map(|item| match *item {
                    HotkeyRow::Button => line("Hotkey Button", hk.button_name().into(), true),
                    HotkeyRow::Action(action) if action.fixed() =>
                        dim(line(action.label(), hk.label(action), false), false),
                    HotkeyRow::Action(action) => line(action.label(), match listen {
                        Some(l @ Listen::Hotkey { action: a, .. }) if a == action =>
                            if self.hk_listen_mod {
                                format!("{} + ... {}", hk.button_name(), l.seconds_left(now))
                            } else {
                                format!("Press the keys... {}", l.seconds_left(now))
                            },
                        _ => hk.label(action),
                    }, false),
                    HotkeyRow::Reset => line("Reset to Default", String::new(), false),
                }).collect();
                let hints = match (listen, rows.get(row)) {
                    (Some(_), _) => vec![("SLOT", "Cancel")],
                    (None, Some(HotkeyRow::Button)) => vec![("SWAP", "Change"), ("B", "Back")],
                    (None, Some(HotkeyRow::Action(a))) if a.fixed() => vec![("B", "Back")],
                    (None, Some(HotkeyRow::Action(_))) => vec![("A", "Map"), ("Y", "Clear"), ("B", "Back")],
                    _ => vec![("A", "Select"), ("B", "Back")],
                };
                Some(("HOTKEYS".to_owned(), lines, row, hints))
            }
            ShelfOverlay::Cheats { row } => {
                use super::cheats_ui::{short_name, CheatRow};
                let rows = self.cheat_rows();
                let source = self.cheat_sources.get(self.cheat_source);
                let lines: Vec<ControlsLine> = rows.iter().map(|item| match *item {
                    CheatRow::Cheat(index) => {
                        let name = source.and_then(|s| s.cheats.get(index))
                            .map_or_else(String::new, |c| short_name(&c.desc));
                        let on = self.cheat_is_on(index);
                        dim(line(&name, if on { "ON" } else { "OFF" }.into(), false), on)
                    }
                    CheatRow::Empty => dim(line("No cheats for this game", String::new(), false), false),
                }).collect();
                let any_on = self.game.as_ref().is_some_and(|game| !game.cheats().is_empty());
                let mut hints = match rows.get(row) {
                    Some(CheatRow::Cheat(_)) => vec![("A", "On / Off")],
                    _ => Vec::new(),
                };
                if self.cheat_sources.len() > 1 { hints.push(("L1 R1", "File")); }
                if any_on { hints.push(("Y", "All Off")); }
                hints.push(("B", "Back"));
                // The file shown, in the title: "CHEATS · GAME GENIE".
                let heading = match source {
                    Some(source) if self.cheat_sources.len() > 1 =>
                        format!("CHEATS  ·  {}", source.label.to_uppercase()),
                    _ => "CHEATS".to_owned(),
                };
                Some((heading, lines, row, hints))
            }
            _ => None,
        }
    }

    /// The cache key of a face: dim text is another face.
    pub(super) fn face_key(text: &str, lit: bool) -> String {
        if lit { text.to_owned() } else { format!("\u{1}{text}") }
    }

    pub(super) fn controls_face(&mut self, text: &str, lit: bool) {
        let key = Self::face_key(text, lit);
        if text.is_empty() || self.controls_faces.contains_key(&key) { return; }
        // Countdowns and names make a few dozen faces at most; start over
        // rather than grow if a session somehow makes many more.
        if self.controls_faces.len() > 400 {
            let reuse: Vec<slot_gfx::TexId> = self.controls_faces.drain().map(|(_, (tex, _, _))| tex).collect();
            self.controls_spare_faces.extend(reuse);
        }
        let face = quick_value_face(text, lit);
        let tex = match self.controls_spare_faces.pop() {
            Some(tex) => { self.gpu.update_face(tex, &face); tex }
            None => self.gpu.create_face(&face),
        };
        self.controls_faces.insert(key, (tex, face.w, face.h));
    }

    pub(super) fn controls_hint(&mut self, key: &'static str, label: &'static str) -> (slot_gfx::TexId, u32) {
        if let Some(&hint) = self.controls_hint_faces.get(&(key, label)) { return hint; }
        let face = if key == "SWAP" { arrows_hint_face(label) } else { hint_face(key, label) };
        let hint = (self.gpu.create_face(&face), face.w);
        self.controls_hint_faces.insert((key, label), hint);
        hint
    }

    /// Before drawing: end a Map or Detect that waited too long, and make
    /// the faces of the Controls page on screen.
    pub(super) fn prepare_controls(&mut self) {
        let now = self.controls_now();
        if self.controls_listen.is_some_and(|l| now >= l.until()) { self.controls_listen = None; }
        if !matches!(self.overlay, ShelfOverlay::ControlsSettings { .. } | ShelfOverlay::ControlsPort { .. }
            | ShelfOverlay::LayoutPort { .. } | ShelfOverlay::Hotkeys { .. }) {
            self.controls_listen = None;
        }
        let Some((heading, lines, selected, hint_keys)) = self.controls_lines() else {
            self.controls_view = ControlsView::default();
            return;
        };
        self.controls_face(&heading, true);
        for line in &lines {
            self.controls_face(&line.label, true);
            self.controls_face(&line.value, line.lit);
        }
        let mut hints: Vec<(slot_gfx::TexId, u32)> = hint_keys.iter().map(|&(k, l)| self.controls_hint(k, l)).collect();
        // A narrow screen drops B, then A: Cheats keeps A On / Off
        // (Siham 2026-11-09).
        let mut keys = hint_keys.clone();
        for dropped in ["B", "A"] {
            if !legend_too_wide(&hints) { break; }
            while let Some(i) = keys.iter().position(|&(k, _)| k == dropped) { keys.remove(i); hints.remove(i); }
        }
        let offset = controls::scroll_offset(selected, lines.len());
        self.controls_view = ControlsView { heading, lines, selected, offset, hints };
    }

    /// The menu cursor's page kind, selected visible row and visible rows.
    pub(super) fn controls_cursor(&self) -> Option<(u8, usize, usize)> {
        let rows = self.controls_view.lines.len();
        match self.overlay {
            ShelfOverlay::ControlsSettings { row } => Some((18, row, 4)),
            ShelfOverlay::Hotkeys { row } if rows > 0 => {
                let offset = controls::scroll_offset(row, rows);
                Some((24, row - offset, rows.min(controls::VISIBLE_ROWS)))
            }
            ShelfOverlay::ControlsPort { port, row } if rows > 0 => {
                let offset = controls::scroll_offset(row, rows);
                Some((19 + port as u8, row - offset, rows.min(controls::VISIBLE_ROWS)))
            }
            ShelfOverlay::LayoutPorts { row, .. } => Some((21, row, rows)),
            ShelfOverlay::LayoutPort { port, row, .. } if rows > 0 => {
                let offset = controls::scroll_offset(row, rows);
                Some((22 + port as u8, row - offset, rows.min(controls::VISIBLE_ROWS)))
            }
            ShelfOverlay::Cheats { row } if rows > 0 => {
                let offset = controls::scroll_offset(row, rows);
                Some((26, row - offset, rows.min(controls::VISIBLE_ROWS)))
            }
            _ => None,
        }
    }

    pub(super) fn draw_controls(&self, out: &mut Vec<Draw>) {
        let view = &self.controls_view;
        let shown = view.lines.len().saturating_sub(view.offset).min(controls::VISIBLE_ROWS);
        let top = settings_row_top(shown);
        // Opaque on the shelf; the paused game and the slot in a game.
        self.draw_menu_ground(top, out);
        let fade = slot_ui::ease((self.menu_opened.elapsed().as_secs_f32() / 0.16).clamp(0.0, 1.0));
        let cursor = if self.menu_cursor_y.is_finite() { self.menu_cursor_y }
            else { top + view.selected.saturating_sub(view.offset) as f32 * QUICK_PITCH };
        out.push(Draw::Rect {
            x: 0.0, y: cursor + 4.0, w: out_w() as f32, h: QUICK_PITCH - 8.0,
            colour: { let mut c = edge(); c[3] *= fade; c },
        });
        let face = |text: &str, lit: bool| self.controls_faces.get(&Self::face_key(text, lit)).copied();
        let width = out_w() as f32;
        if let Some((tex, w, h)) = face(&view.heading, true) {
            let scale = 0.79f32.min((width - 70.0) / w.max(1) as f32);
            out.push(Draw::Tex { x: 32.0, y: 33.0, w: w as f32 * scale, h: h as f32 * scale,
                tex, alpha: 0.68 * fade });
        }
        for (i, line) in view.lines.iter().enumerate().skip(view.offset).take(shown) {
            let visible = i - view.offset;
            let y = top + visible as f32 * QUICK_PITCH + 8.0 + (1.0 - fade) * 8.0;
            let chosen = i == view.selected;
            let mut label_room = width - 70.0;
            let right = width - 34.0;
            if let Some((tex, w, h)) = face(&line.value, line.lit) {
                let carets = chosen && line.cycles;
                let scale = 0.79f32.min((width * 0.55) / w.max(1) as f32);
                let vw = w as f32 * scale;
                let x = right - vw - if carets { 22.0 } else { 0.0 };
                label_room = (x - 37.0 - 16.0 - if carets { 20.0 } else { 0.0 }).max(80.0);
                out.push(Draw::Tex { x, y, w: vw, h: h as f32 * scale, tex,
                    alpha: if chosen { fade } else { 0.62 * fade } });
                if carets {
                    let (left, lw, lh) = self.setting_carets[0];
                    let (right_tex, rw, rh) = self.setting_carets[1];
                    out.push(Draw::Tex { x: x - lw as f32 - 8.0, y, w: lw as f32, h: lh as f32,
                        tex: left, alpha: fade });
                    out.push(Draw::Tex { x: right - rw as f32, y, w: rw as f32, h: rh as f32,
                        tex: right_tex, alpha: fade });
                }
            }
            if let Some((tex, w, h)) = face(&line.label, true) {
                let scale = 0.79f32.min(label_room / w.max(1) as f32);
                out.push(Draw::Tex { x: 37.0, y, w: w as f32 * scale, h: h as f32 * scale,
                    tex, alpha: fade });
            }
        }
        // The legend, under its own band.
        out.push(Draw::Rect { x: 0.0, y: 420.0, w: width, h: 60.0, colour: opening() });
        for (tex, w, x) in centred_hints(&view.hints, LEGEND_GAP) {
            out.push(Draw::Tex { x, y: self.legend_y(), w: w as f32, h: HINT_H as f32, tex, alpha: fade });
        }
    }
}
