//! Settings > Controls on the engine: controller keys routed to Port 1, to
//! the second player or to the menus, and the Controls pages themselves.
use super::*;
use crate::controls::{self, Action, Combo, Device, HotkeyRow, LayoutRow, Listen, PortRow, Scope, Sink, XyRole, BUILTIN, MODE, PORTS};

/// A Held key for a stick direction, apart from the same device's D-pad.
const STICK_KEY: i32 = 1 << 20;

/// One prepared row of a Controls page.
pub(super) struct ControlsLine {
    pub(super) label: String,
    pub(super) value: String,
    /// ◀▶ changes it: carets around the selected value.
    pub(super) cycles: bool,
    /// Bright: chosen on this very page. Dim: what the level below gives.
    pub(super) lit: bool,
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
    controls: crate::controls::Controls,
}

pub(crate) static MENU_KEYS: Mutex<Option<MenuKeys>> = Mutex::new(None);

/// The slot. button (its Android code) a controller key is in the menus, or
/// -1 when Settings > Controls gives that key no button. Unchanged before
/// the engine has published its controls.
pub(crate) fn menu_key(device: i32, code: i32) -> i32 {
    let keys = MENU_KEYS.lock().unwrap_or_else(|e| e.into_inner());
    let Some(keys) = keys.as_ref() else { return code };
    let fp = keys.devices.iter().find(|(id, _)| *id == device)
        .map_or(BUILTIN, |(_, fp)| fp.as_str());
    controls::menu_action(keys.controls.slot_code(fp, code, false).unwrap_or(-1),
        keys.controls.menu_swap_ab)
}

/// Whether the menus read A and B swapped (false before the engine has
/// published its controls).
pub(crate) fn menu_swap() -> bool {
    MENU_KEYS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
        .is_some_and(|keys| keys.controls.menu_swap_ab)
}

/// Settings > Controls and the pages under it: a press there sets controllers
/// up (Port 2 from the Port 2 pad), so it never moves Port 1 by itself.
pub(super) fn controls_page(overlay: &ShelfOverlay) -> bool {
    matches!(overlay, ShelfOverlay::ControlsSettings { .. } | ShelfOverlay::ControlsPort { .. }
        | ShelfOverlay::Hotkeys { .. } | ShelfOverlay::LayoutPorts { .. } | ShelfOverlay::LayoutPort { .. })
}

impl Engine {
    fn controls_now(&self) -> u64 { self.born.elapsed().as_millis() as u64 }

    /// Hand `menu_key` the controls when they or the controllers changed.
    pub(super) fn publish_menu_keys(&self) {
        let mut keys = MENU_KEYS.lock().unwrap_or_else(|e| e.into_inner());
        let same = keys.as_ref().is_some_and(|k| k.rev == self.controls_rev
            && k.devices.len() == self.pad_devices.len()
            && k.devices.iter().zip(&self.pad_devices).all(|((id, fp), d)| *id == d.id && *fp == d.fp));
        if same { return; }
        *keys = Some(MenuKeys {
            rev: self.controls_rev,
            devices: self.pad_devices.iter().map(|d| (d.id, d.fp.clone())).collect(),
            controls: self.controls.clone(),
        });
    }

    pub(super) fn persist_controls(&mut self) {
        self.controls_rev = self.controls_rev.wrapping_add(1);
        self.refresh_six();
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = self.controls.save(root) {
                set_error_message(text::controls(), &error);
            }
        }
    }

    fn device_fp(&self, device: i32) -> String {
        self.pad_devices.iter().find(|d| d.id == device)
            .map_or_else(|| BUILTIN.to_owned(), |d| d.fp.clone())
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
            Platform::Ngp => "ngp",
            Platform::Ws => "ws",
        }
    }

    /// The Controls a page of the game being played edits: an upright
    /// WonderSwan game's are filed apart ("wsv"), its buttons turned with
    /// it (upstream 3.0).
    fn game_system_key(&self, platform: Platform) -> &'static str {
        let upright = platform == Platform::Ws && self.game.as_ref().is_some_and(GameSession::upright);
        if upright { controls::WS_UPRIGHT_SYSTEM } else { Self::system_key(platform) }
    }

    /// The game being played, as its Controls are filed: its library URI.
    fn game_key(&self) -> Option<String> {
        self.game.as_ref().and(self.requested_uri.clone())
    }

    fn layout_scope(&self, platform: Platform, game: bool) -> Scope {
        let system = if game { self.game_system_key(platform) } else { Self::system_key(platform) };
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
        let system = self.game_system_key(self.current_cart_platform());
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
        // A Hotkey Button that is also a game button: its own joypad bit, 0
        // for L3 / R3, which stay slot.'s as a Hotkey Button.
        let mask = if matches!(button, 106 | 107) { 0 }
            else { self.port_mask(0, button, self.controls.hotkeys.disc) };
        if !pressed {
            if let Some(action) = self.hk_releases.remove(&code) {
                self.run_hotkey(action, false);
                return true;
            }
            if button != 0 && code == button {
                let was_down = std::mem::replace(&mut self.hk_mod_down, false);
                if button != 109 && mask != 0 {
                    // Pressed in a menu (B, START...): the menu's release.
                    if !was_down && !matches!(self.overlay, ShelfOverlay::None) { return false; }
                    // As SELECT: one that made no hotkey is the game's (a
                    // tap); one held into the game is let go there.
                    if was_down && !self.hk_chorded && !self.hk_forwarded { self.slot_bit(mask, true); }
                    self.slot_bit(mask, false);
                } else if button == 109 {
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
        let boktai = self.game.as_ref().is_some_and(GameSession::solar);
        let action = self.controls.hotkeys.action_for(self.hk_mod_down, code, boktai)
            // A+B+START+SELECT is the Game Boy soft reset: leave it to the game.
            .filter(|a| !(*a == Action::SaveEject && self.buttons & (ButtonMask::A | ButtonMask::B) != 0));
        if let Some(action) = action {
            if self.hk_mod_down {
                self.hk_chorded = true;
                if mask != 0 { self.buttons &= !mask; }
            }
            self.hk_releases.insert(code, action);
            self.run_hotkey(action, true);
            return true;
        }
        if self.hk_mod_down && mask != 0 && !self.hk_chorded && !self.hk_forwarded {
            // The Hotkey Button + a button that is no hotkey: both reach the game.
            self.hk_forwarded = true;
            if button == 109 { self.buttons |= ButtonMask::SELECT; } else { self.slot_bit(mask, true); }
        }
        // Another Hotkey Button: a SELECT that is no hotkey's (START + SELECT
        // can be one) is only the game's button.
        if code == 109 { self.slot_bit(ButtonMask::SELECT, true); return true; }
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

    /// Whether the handheld has L3 and R3: Android says so (but the KONKR's
    /// Xbox-like pad claims them without sticks), or slot. saw one pressed.
    pub(super) fn refresh_sticks(&mut self) {
        let reported = !is_konkr()
            && self.pad_devices.iter().any(|d| d.fp == BUILTIN && d.sticks);
        self.controls.hotkeys.sticks = reported || self.controls.builtin_sticks;
    }

    /// A controller with C and Z is connected (Android says so): the Systems'
    /// Controls offer a C / Z row.
    pub(super) fn six_buttons(&self) -> bool { self.pad_devices.iter().any(|d| d.cz) }

    /// Which ports hold a six-button pad: their Mega Drive buttons default
    /// to the pad's own. The handheld's own controls count once C or Z has
    /// been pressed on them.
    pub(super) fn refresh_six(&mut self) {
        let six = controls::SixPorts([0, 1].map(|port| self.controls.on_port(port).is_some_and(|fp| {
            (fp != BUILTIN || self.controls.builtin_cz)
                && self.pad_devices.iter().any(|d| d.fp == fp && d.cz)
        })));
        if six.0 != self.controls.six.0 {
            self.controls.six = six;
            self.controls_rev = self.controls_rev.wrapping_add(1);
        }
    }

    /// The joypad bits of a key slot. reads as `slot`, for `port`. A
    /// PlayStation game's Z and C are its R1 and R2 where Controls says so:
    /// they can't travel as their own bits, which are L3's and R3's there.
    pub(super) fn port_mask(&self, port: usize, slot: i32, disc: bool) -> u16 {
        let triggers = disc && matches!(slot, 98 | 101)
            && self.game.as_ref().and_then(|game| game.cz_role_on(port))
                == Some(controls::ShoulderRole::Triggers);
        match slot {
            98 if triggers => ButtonMask::R2,
            101 if triggers => ButtonMask::R,
            _ => super::game_controls(slot, disc),
        }
    }

    /// A key from one of Android's input devices.
    pub(super) fn pad_key(&mut self, device: i32, code: i32, pressed: bool, stick: bool) {
        let held = if stick { code | STICK_KEY } else { code };
        if !self.game.as_ref().is_some_and(GameSession::port2_is_remote) {
            self.port2_remote_noticed = false;
        }
        if !pressed {
            if matches!(self.controls_listen, Some(Listen::Hotkey { .. })) && !stick {
                let fp = self.device_fp(device);
                if self.controls.slot_code(&fp, code, false) == Some(self.controls.hotkeys.hotkey_button()) {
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
        if fp == BUILTIN && !stick && matches!(code, 106 | 107) && !self.controls.builtin_sticks {
            self.controls.builtin_sticks = true;
            self.refresh_sticks();
            self.persist_controls();
        }
        if fp == BUILTIN && !stick && matches!(code, 98 | 101) && !self.controls.builtin_cz {
            self.controls.builtin_cz = true;
            self.persist_controls();
        }
        if self.controls_listen.is_some() {
            self.pad_held.press(device, held, Sink::Nowhere);
            if !stick { self.listened(&fp, code); }
            return;
        }
        if fp == BUILTIN { self.builtin_seen = true; }
        let moment = self.controls_moment();
        let multiplayer = matches!(self.overlay, ShelfOverlay::Multiplayer)
            || self.game.as_ref().is_some_and(GameSession::in_multiplayer);
        // Only a key that is one of slot.'s buttons is a menu press: not a
        // volume key or a button Settings > Controls gives nothing. The slot.
        // button (MODE) never follows: on the Thor it arrives from the gpio
        // keys (the handheld's own identity), so a press after 3 s idle would
        // hand Port 1 back to the built-in pad while the Xbox-mode pad plays.
        // A game being inserted counts as loaded (the cartridge-insert hold,
        // before `game` is set), so a Port 2 press then cannot take Port 1.
        let game_loaded = self.game.is_some() || self.pending_game.is_some()
            || self.inserted || self.awaiting_game;
        let may_follow = self.controls.follow_menu_pad
            && self.controls.slot_code(&fp, code, stick).is_some_and(|s| s != MODE)
            && controls::follow_menu_button(moment, game_loaded, controls_page(&self.overlay),
                self.controls_listen.is_some(), multiplayer, stick);
        let followed = if may_follow {
            let connected = self.connected_fps();
            let now = self.controls_now();
            self.controls.follow_menu_pad(&fp, &connected, now)
        } else {
            false
        };
        if followed {
            crate::debug_log::log(crate::debug_log::Level::Info, "keys", &format!(
                "Follow Menu Pad: device {device} ({fp}) took Port 1; ports now {:?}", self.controls.ports));
            if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                self.controls.remember(&found);
            }
            self.persist_controls();
        } else {
            // 3.0.15's path, unchanged when Follow is OFF or this press is
            // ineligible: first a handheld Android did not list as built-in,
            // then a never-met pad's one-time free Port 2 claim.
            let builtin_here = self.builtin_seen || self.pad_devices.iter().any(|d| d.fp == BUILTIN);
            if !builtin_here && fp != BUILTIN && self.controls.on_port(0) == Some(BUILTIN)
                && self.controls.port_of(&fp).is_none()
            {
                self.controls.assign(0, &fp);
                if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                    self.controls.remember(&found);
                }
                self.persist_controls();
            } else if self.controls.claim_free_port(&fp) {
                if let Some(found) = self.pad_devices.iter().find(|d| d.fp == fp).cloned() {
                    self.controls.remember(&found);
                }
                self.persist_controls();
                notify(Notice::note("Controller 2")
                    .hint(cut(&self.pad_name(Some(fp.as_str())), notify::LINE)));
            }
        }
        let port = self.controls.port_of(&fp);
        // A DualShock game reads the left stick itself (pad_analog): its
        // D-pad copy would press the D-pad too. Menus still use it.
        if stick && self.sticks_are_analog() && self.controls_moment().playing {
            self.pad_held.press(device, held, Sink::Nowhere);
            return;
        }
        let Some(slot) = self.controls.slot_code(&fp, code, stick) else {
            self.pad_held.press(device, held, Sink::Nowhere);
            return;
        };
        // Swap Menu A/B (upstream issue #127): everywhere but in the game
        // itself, the shelf and its grids too, as Android's pages (menu_key).
        let menu = controls::menu_action(slot, !moment.playing && self.controls.menu_swap_ab);
        if !stick && !moment.playing && matches!(code, 96 | 97 | 99 | 100) {
            crate::debug_log::log(crate::debug_log::Level::Debug, "keys", &format!(
                "menu key: device {device} ({}) code {code} -> slot {slot} -> menu {menu}{}",
                if fp == BUILTIN { "builtin" } else { "external" },
                if menu != slot { " (Swap Menu A/B)" } else { "" }));
        }
        let slot = menu;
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
                    notify(Notice::problem("Controller 2 is off during Multiplayer."));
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
    fn listened(&mut self, fp: &str, code: i32) {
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
            Listen::Key { port, button, .. } => {
                if self.controls.on_port(port) != Some(fp) {
                    // Another controller: keep waiting for this port's.
                    self.controls_listen = Some(listen);
                    return;
                }
                let pad = self.controls.pad_mut(fp);
                let holder = pad.button_for(code);
                if pad.map(button, code) {
                    self.persist_controls();
                } else if let Some(holder) = holder {
                    let holder = controls::BUTTONS[holder].0;
                    notify(Notice::problem(format!("Menus need this key for {holder}"))
                        .hint(format!("Move {holder} first")));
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
                let slot = self.controls.slot_code(fp, code, false)
                    .map_or(0, |slot| super::game_controls(slot, platform == Platform::Psx));
                if slot == 0 {
                    if platform == Platform::Psx && self.controls.slot_code(fp, code, false)
                        .is_some_and(|slot| matches!(slot, 98 | 101))
                    {
                        notify(Notice::problem("C and Z are R2 and R1 here")
                            .hint("Use the C / Z row"));
                    } else {
                        notify(Notice::problem("This button can't be used in games"));
                    }
                    return;
                }
                let scope = self.layout_scope(platform, game);
                self.controls.map_console(&scope, port, button, slot);
                self.persist_controls();
            }
            Listen::HotkeyButton { .. } => {
                // The Hotkey Button is Port 1's, as the hotkeys.
                let Some(slot) = self.controls.slot_code(fp, code, false)
                    .filter(|_| self.controls.on_port(0) == Some(fp)) else {
                    self.controls_listen = Some(listen);
                    return;
                };
                if self.controls.hotkeys.set_button(slot) {
                    self.persist_controls();
                } else {
                    notify(Notice::problem(format!("{} can't be the Hotkey Button",
                        controls::hotkey_key_name(slot))));
                }
            }
            Listen::Hotkey { action, .. } => {
                // Hotkeys are Port 1's.
                let Some(slot) = self.controls.slot_code(fp, code, false)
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
                    Err(owner) => notify(Notice::problem(format!("{} belongs to {}",
                        controls::hotkey_key_name(slot), owner.label()))),
                    Ok(lost) => {
                        if let Some(lost) = lost {
                            notify(Notice::note(format!("{} now has no key", lost.label())));
                        } else if combo.modifier && matches!(slot, 104 | 105) {
                            notify(Notice::note(format!("In Boktai, {button} + {} sets the sun",
                                controls::hotkey_key_name(slot))));
                        }
                        self.persist_controls();
                    }
                }
            }
        }
    }

    fn press_port2(&mut self, slot: i32) {
        let mask = self.port_mask(1, slot, self.current_cart_platform() == Platform::Psx);
        if matches!(slot, 98 | 101) { self.cz_pressed2[usize::from(slot == 101)] = mask; }
        self.buttons2 |= mask;
        self.unseen2 |= mask;
        self.held_releases2 &= !mask;
    }

    fn release_port2(&mut self, slot: i32) {
        let mask = if matches!(slot, 98 | 101) {
            std::mem::take(&mut self.cz_pressed2[usize::from(slot == 101)])
        } else {
            self.port_mask(1, slot, self.current_cart_platform() == Platform::Psx)
        };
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
        let mut remembered = false;
        for device in &devices { remembered |= self.controls.remember(device); }
        if remembered { self.persist_controls(); }
        let moment = self.controls_moment();
        self.pad_devices = devices;
        self.refresh_sticks();
        self.refresh_six();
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
            crate::debug_log::log(crate::debug_log::Level::Info, "keys", &format!(
                "controller {} ({}) disconnected: game paused", port + 1, device.name));
            notify(Notice::problem(format!("Controller {} disconnected", port + 1))
                .hint("Game paused"));
        }
    }

    /// Keys of Settings > Controls and its Port pages.
    pub(super) fn controls_menu_key(&mut self, code: i32) {
        // A Map or Detect takes the next button itself (pad_key).
        if self.controls_listen.is_some() { return; }
        let now = self.controls_now();
        match self.overlay {
            ShelfOverlay::ControlsSettings { row } => match code {
                19 | 20 => self.overlay = ShelfOverlay::ControlsSettings {
                    row: move_menu_row(row, code, 6),
                },
                96 if row < PORTS => self.overlay = ShelfOverlay::ControlsPort { port: row, row: 0 },
                96 if row == PORTS => self.overlay = ShelfOverlay::Hotkeys { row: 0 },
                21 | 22 | 96 if row == PORTS + 1 => {
                    self.controls.menu_swap_ab = !self.controls.menu_swap_ab;
                    self.persist_controls();
                    self.publish_menu_keys();
                    self.refresh_swap_hints();
                }
                21 | 22 | 96 if row == PORTS + 2 => {
                    self.controls.follow_menu_pad = !self.controls.follow_menu_pad;
                    self.persist_controls();
                }
                96 => {
                    self.controls.reset_all();
                    self.persist_controls();
                    self.refresh_swap_hints();
                    notify(Notice::flash("Controls reset"));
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
                    (96, PortRow::Button(button)) => match fp.as_deref() {
                        Some(fp) if self.pad_connected(fp) => {
                            self.controls_listen = Some(Listen::Key {
                                port, button, until: now + controls::LISTEN_MS,
                            });
                        }
                        _ => notify(Notice::problem("Turn on the controller first")),
                    },
                    (100, PortRow::Button(button)) => if let Some(fp) = fp.as_deref() {
                        if self.controls.pad_mut(fp).clear(button) {
                            self.persist_controls();
                        } else {
                            notify(Notice::problem(format!("Menus need {}", controls::BUTTONS[button].0))
                                .hint("Map it to another key"));
                        }
                    },
                    (21 | 22 | 96, PortRow::Face) => if let Some(fp) = fp.as_deref() {
                        let pad = self.controls.pad_mut(fp);
                        let on = !pad.face_swapped();
                        pad.set_face_swapped(on);
                        self.persist_controls();
                    },
                    (21 | 22 | 96, PortRow::Stick) => if let Some(fp) = fp.as_deref() {
                        let pad = self.controls.pad_mut(fp);
                        pad.stick_off = !pad.stick_off;
                        self.persist_controls();
                    },
                    (96, PortRow::Reset) => if let Some(fp) = fp.as_deref() {
                        self.controls.pad_mut(fp).reset();
                        self.persist_controls();
                        notify(Notice::flash(format!("Port {} reset", port + 1)));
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
                        notify(Notice::flash("Controls reset"));
                    }
                    97 => self.overlay = Self::layout_exit(platform, game),
                    108 if !game => self.overlay = ShelfOverlay::None,
                    _ => {}
                }
            }
            ShelfOverlay::LayoutPort { platform, game, port, row } => {
                let scope = self.layout_scope(platform, game);
                let rows = controls::layout_rows(scope.system(), self.six_buttons());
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
                        _ => notify(Notice::problem(format!("Choose Port {}'s controller first", port + 1))),
                    },
                    (100, LayoutRow::Button(button)) => {
                        self.controls.clear_console(&scope, port, button);
                        self.persist_controls();
                    }
                    (21 | 22 | 96, LayoutRow::Xy) => {
                        self.controls.cycle_xy(&scope, port, code != 21, default_xy);
                        self.persist_controls();
                    }
                    (21 | 22 | 96, LayoutRow::Cz) => {
                        self.controls.cycle_cz(&scope, port, code != 21);
                        self.persist_controls();
                    }
                    (21 | 22 | 96, LayoutRow::Shoulders) => {
                        self.controls.cycle_shoulders(&scope, port, code != 21);
                        self.persist_controls();
                    }
                    (96, LayoutRow::Reset) => {
                        self.controls.reset_layout(&scope, port);
                        self.persist_controls();
                        notify(Notice::flash(format!("Port {} reset", port + 1)));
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
                    (21 | 22, HotkeyRow::Button) => {
                        self.controls.hotkeys.cycle_button(code != 21);
                        self.persist_controls();
                    }
                    // Map: the next button pressed is the Hotkey Button.
                    (96, HotkeyRow::Button) => {
                        self.hk_listen_mod = false;
                        self.controls_listen = Some(Listen::HotkeyButton { until: now + controls::LISTEN_MS });
                    }
                    (96 | 100, HotkeyRow::Action(action)) if action.fixed() => {
                        notify(Notice::note(format!("{} is always {}", action.label(),
                            self.controls.hotkeys.label(action))));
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
                        notify(Notice::flash("Hotkeys reset"));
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
                line("Swap Menu A/B", if self.controls.menu_swap_ab { "ON" } else { "OFF" }.into(), true),
                line("Follow the controller I use", if self.controls.follow_menu_pad { "ON" } else { "OFF" }.into(), true),
                line("Reset to Default", String::new(), false),
            ], row, vec![("A", "Select"), ("B", "Back")])),
            ShelfOverlay::ControlsPort { port, row } => {
                let fp = self.controls.on_port(port);
                let pad = fp.map(|fp| self.controls.pad(fp)).unwrap_or_default();
                let listen = self.controls_listen;
                let lines: Vec<ControlsLine> = controls::port_rows(fp.is_some()).into_iter().map(|item| match item {
                    PortRow::Controller => line("Controller", match listen {
                        Some(l @ Listen::Controller { .. }) =>
                            format!("Press any button... {}", l.seconds_left(now)),
                        _ => self.pad_name(fp),
                    }, true),
                    PortRow::Button(button) => line(controls::BUTTONS[button].0, match listen {
                        Some(l @ Listen::Key { button: b, .. }) if b == button =>
                            format!("Press a button... {}", l.seconds_left(now)),
                        _ => pad.bind(button).map_or_else(|| "None".into(), controls::key_name),
                    }, false),
                    PortRow::Face => line("Face Layout",
                        if pad.face_swapped() { "Swap A-B X-Y".into() } else { "As Sent".into() }, true),
                    PortRow::Stick => line("Left Stick",
                        if pad.stick_off { "Off".into() } else { "D-Pad".into() }, true),
                    PortRow::Reset => line("Reset to Default", String::new(), false),
                }).collect();
                let item = controls::port_rows(fp.is_some()).get(row).copied();
                let hints = match (listen, item) {
                    (Some(_), _) => vec![("SLOT", "Cancel")],
                    (None, Some(PortRow::Controller)) => vec![("SWAP", "Change"), ("A", "Detect"), ("B", "Back")],
                    (None, Some(PortRow::Button(_))) => vec![("A", "Map"), ("Y", "Clear"), ("B", "Back")],
                    (None, Some(PortRow::Stick | PortRow::Face)) => vec![("SWAP", "Change"), ("B", "Back")],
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
                let rows = controls::layout_rows(system, self.six_buttons());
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
                    LayoutRow::Cz => {
                        let (role, own) = self.controls.cz(&scope, port);
                        dim(line("C / Z", role.cz_label(system).into(), true), own)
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
                    (None, Some(LayoutRow::Xy | LayoutRow::Cz | LayoutRow::Shoulders)) => vec![("SWAP", "Change"), ("B", "Back")],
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
                    HotkeyRow::Button => line("Hotkey Button", match listen {
                        Some(l @ Listen::HotkeyButton { .. }) =>
                            format!("Press a button... {}", l.seconds_left(now)),
                        _ => hk.button_name().into(),
                    }, true),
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
                    (None, Some(HotkeyRow::Button)) => vec![("SWAP", "Change"), ("A", "Map"), ("B", "Back")],
                    (None, Some(HotkeyRow::Action(a))) if a.fixed() => vec![("B", "Back")],
                    (None, Some(HotkeyRow::Action(_))) => vec![("A", "Map"), ("Y", "Clear"), ("B", "Back")],
                    _ => vec![("A", "Select"), ("B", "Back")],
                };
                Some(("HOTKEYS".to_owned(), lines, row, hints))
            }
            ShelfOverlay::Shelves { row } => Some(self.shelves_lines(row)),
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

    /// Swap Menu A/B changed: draw the A and B keycaps of the hints made at
    /// start-up again (the same lists as the engine's constructor).
    pub(super) fn refresh_swap_hints(&mut self) {
        let swap = self.controls.menu_swap_ab;
        let cap = |key: &'static str| controls::menu_keycap(key, swap);
        let mut redo = |gpu: &mut Compositor, slot: &mut (slot_gfx::TexId, u32), face: slot_ui::UndoFace| {
            gpu.update_face(slot.0, &face);
            slot.1 = face.w;
        };
        let g = &mut self.gpu;
        for (slot, (key, label)) in self.menu_hints.iter_mut().zip([("A", "Select"), ("B", "Back")]) {
            redo(g, slot, hint_face(cap(key), label));
        }
        redo(g, &mut self.game_menu_hints[0], hint_face(cap("B"), "Back"));
        redo(g, &mut self.settings_hints[0], hint_face(cap("B"), "Back"));
        for hints in [&mut self.lcd_row_hints, &mut self.lcd_page_hints] {
            redo(g, &mut hints[0], hint_face(cap("B"), "Back"));
        }
        redo(g, &mut self.lcd_row_hints[1], hint_face(cap("A"), "Adjust"));
        redo(g, &mut self.lcd_page_hints[1], hint_face(cap("Y"), "Preview"));
        redo(g, &mut self.core_legend_faces[0], hint_face(cap("B"), "Cancel"));
        redo(g, &mut self.core_legend_faces[2], hint_face(cap("A"), "Choose"));
        let inks = [[246, 244, 239], [23, 23, 25]];
        for (i, ink) in inks.into_iter().enumerate() {
            let f = |key: &'static str, label: &str| slot_ui::hint_face_ink(cap(key), label, ink);
            redo(g, &mut self.link_switch_hints[i][0], f("B", "Cancel"));
            redo(g, &mut self.link_switch_hints[i][3], f("A", "Link"));
            redo(g, &mut self.link_hints[i][0], f("B", "Cancel"));
            redo(g, &mut self.link_hints[i][2], f("A", "Link"));
            redo(g, &mut self.link_connected_hints[i][0], f("B", "Back"));
            redo(g, &mut self.link_connected_hints[i][1], f("A", "End Link"));
            redo(g, &mut self.link_failed_hints[i][0], f("A", "OK"));
            redo(g, &mut self.link_inet_hints[i][5], f("A", "Join"));
        }
    }

    /// A hint face `controls_hint` made for (key, label), under the keycap
    /// Swap Menu A/B gives it.
    pub(super) fn cached_hint(&self, &(key, label): &(&str, &str)) -> Option<(slot_gfx::TexId, u32)> {
        let cap = controls::menu_keycap(key, self.controls.menu_swap_ab);
        self.controls_hint_faces.iter().find(|((k, l), _)| *k == cap && *l == label).map(|(_, v)| *v)
    }

    pub(super) fn controls_hint(&mut self, key: &'static str, label: &'static str) -> (slot_gfx::TexId, u32) {
        // Swap Menu A/B: the keycap shows the printed button that does it.
        let cap = controls::menu_keycap(key, self.controls.menu_swap_ab);
        if let Some(&hint) = self.controls_hint_faces.get(&(cap, label)) { return hint; }
        let face = if key == "SWAP" { arrows_hint_face(label) } else { hint_face(cap, label) };
        let hint = (self.gpu.create_face(&face), face.w);
        self.controls_hint_faces.insert((cap, label), hint);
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
            ShelfOverlay::ControlsSettings { row } => Some((18, row, 6)),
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
            ShelfOverlay::Shelves { row } if rows > 0 => {
                let offset = controls::scroll_offset(row, rows);
                Some((28, row - offset, rows.min(controls::VISIBLE_ROWS)))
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

#[cfg(test)]
mod menu_key_tests {
    use super::{menu_key, MenuKeys, MENU_KEYS};
    use crate::controls::{menu_action, menu_keycap, Controls, Pad, BUILTIN};
    use std::sync::Mutex;

    /// MENU_KEYS is one global: these tests take turns.
    static TURN: Mutex<()> = Mutex::new(());

    fn publish(controls: Controls, devices: Vec<(i32, String)>) {
        *MENU_KEYS.lock().unwrap() = Some(MenuKeys { rev: 1, devices, controls });
    }

    /// Issue #123: with a button remapped in Settings > Controls, Android's
    /// pages read the keys as the shelf does.
    #[test]
    fn android_pages_read_remapped_keys_as_the_shelf_does() {
        let _turn = TURN.lock().unwrap_or_else(|e| e.into_inner());
        let mut controls = Controls::default();
        let mut pad = Pad::default();
        assert!(pad.map(4, 97)); // slot. A on the key Android calls B
        controls.pads.insert(BUILTIN.to_owned(), pad);
        publish(controls, vec![(7, BUILTIN.to_owned())]);
        assert_eq!(menu_key(7, 97), 96, "B key is slot.'s A");
        assert_eq!(menu_key(7, 96), 97, "A key is slot.'s B");
        assert_eq!(menu_key(7, 108), 108, "START unchanged");
        // A controller slot. doesn't list yet plays as the handheld.
        assert_eq!(menu_key(99, 97), 96);
        *MENU_KEYS.lock().unwrap() = None;
        assert_eq!(menu_key(7, 97), 97, "before the engine publishes: as Android says");
    }

    /// Issue #127 (upstream): one global switch, applied by one function.
    #[test]
    fn menu_swap_is_one_switch_for_every_menu() {
        for (code, plain, swapped) in [(96, 96, 97), (97, 97, 96), (99, 99, 99), (100, 100, 100),
                                       (108, 108, 108), (19, 19, 19), (-1, -1, -1)] {
            assert_eq!(menu_action(code, false), plain);
            assert_eq!(menu_action(code, true), swapped);
        }
        for (key, plain, swapped) in [("A", "A", "B"), ("B", "B", "A"), ("X", "X", "X"),
                                      ("START", "START", "START"), ("SEL+R1", "SEL+R1", "SEL+R1")] {
            assert_eq!(menu_keycap(key, false), plain);
            assert_eq!(menu_keycap(key, true), swapped);
        }
        let mut c = Controls::default();
        assert!(!c.menu_swap_ab);
        c.menu_swap_ab = true;
        assert_eq!(c.slot_code(BUILTIN, 96, false), Some(96), "the key map itself is untouched");
        c.reset_all();
        assert!(!c.menu_swap_ab, "Reset to Default clears it");
    }

    /// The shelf (pad_key: slot_code, then menu_action while not playing) and
    /// Android's pages (menu_key) come to the same button for every key, for
    /// the handheld's own pad and an external one, switch on and off.
    #[test]
    fn menu_key_agrees_with_the_shelf_for_builtin_and_external_pads() {
        let _turn = TURN.lock().unwrap_or_else(|e| e.into_inner());
        for swap in [false, true] {
            let mut controls = Controls::default();
            controls.menu_swap_ab = swap;
            let mut external = Pad::default();
            assert!(external.map(4, 97));
            controls.pads.insert("ext".to_owned(), external);
            publish(controls.clone(), vec![(1, BUILTIN.to_owned()), (2, "ext".to_owned())]);
            for (device, fp) in [(1, BUILTIN), (2, "ext")] {
                for code in [96, 97, 99, 100, 102, 103, 108, 109, 19, 20, 21, 22, 4, 1000] {
                    let shelf = controls.slot_code(fp, code, false)
                        .map_or(-1, |slot| menu_action(slot, swap));
                    assert_eq!(menu_key(device, code), shelf, "{fp} code {code} swap {swap}");
                }
            }
            if swap { assert_eq!(menu_key(1, 96), 97); } else { assert_eq!(menu_key(1, 96), 96); }
        }
        *MENU_KEYS.lock().unwrap() = None;
    }
}
