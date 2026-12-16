use std::path::Path;

use slot_gfx::{ScreenEffect, SRC_H, SRC_W, WHOLE_TEXTURE};
use slot_store::{ini, Platform};

use slot_ui::own_overlay::{self, Place};
use slot_ui::watomsk::{self, Shape};

use crate::settings::{Bezel, Shader};

pub const VIDEO_MODE_FILE: &str = "Config/video_mode.ini";

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum VideoMode {
    #[default]
    Actual,
    /// Non-integer: the full panel height at the platform's own aspect ratio.
    Aspect,
    Stretch,
    /// NES/SNES on screens narrower than 4:3, where Integer overscales:
    /// the next whole multiple down instead, nothing cut (Andrew,
    /// 2026-11-26: some games lose too much at the sides). Elsewhere the
    /// same as Integer.
    Fit,
    /// NES/SNES on screens narrower than 4:3: the 4:3 picture, full width
    /// (with a band bezel under it). Elsewhere the same as Original Ratio.
    Wide,
}

impl VideoMode {
    pub fn as_str(self) -> &'static str {
        match self {
            VideoMode::Actual => "actual",
            VideoMode::Aspect => "aspect",
            VideoMode::Stretch => "stretch",
            VideoMode::Fit => "fit",
            VideoMode::Wide => "wide",
        }
    }

    pub fn parse(s: &str) -> Option<VideoMode> {
        match s.trim().to_ascii_lowercase().as_str() {
            "actual" => Some(VideoMode::Actual),
            "aspect" => Some(VideoMode::Aspect),
            "stretch" => Some(VideoMode::Stretch),
            "fit" => Some(VideoMode::Fit),
            "wide" => Some(VideoMode::Wide),
            _ => None,
        }
    }

    /// L1: one size up, Actual -> Aspect -> Stretch.
    pub fn bigger(self) -> VideoMode {
        self.bigger_on(false)
    }

    /// R1: one size down, Stretch -> Aspect -> Actual.
    pub fn smaller(self) -> VideoMode {
        self.smaller_on(false)
    }

    /// The sizes in order: with `square` (NES/SNES on a narrow screen)
    /// Integer (No Crop), Integer, Original Ratio, 4:3, Stretch.
    fn steps(square: bool) -> &'static [VideoMode] {
        if square {
            &[VideoMode::Fit, VideoMode::Actual, VideoMode::Aspect, VideoMode::Wide, VideoMode::Stretch]
        } else {
            &[VideoMode::Actual, VideoMode::Aspect, VideoMode::Stretch]
        }
    }

    /// The mode a size stands for where its own isn't offered.
    pub fn on(self, square: bool) -> VideoMode {
        match self {
            VideoMode::Fit if !square => VideoMode::Actual,
            VideoMode::Wide if !square => VideoMode::Aspect,
            mode => mode,
        }
    }

    pub fn bigger_on(self, square: bool) -> VideoMode {
        let steps = Self::steps(square);
        let at = steps.iter().position(|m| *m == self.on(square)).unwrap_or(0);
        steps[(at + 1).min(steps.len() - 1)]
    }

    pub fn smaller_on(self, square: bool) -> VideoMode {
        let steps = Self::steps(square);
        let at = steps.iter().position(|m| *m == self.on(square)).unwrap_or(0);
        steps[at.saturating_sub(1)]
    }

    /// The Screen Size row's Left / Right: like every option row, it wraps
    /// round (Stretch, Right: Integer). The size hotkeys keep stopping at
    /// the ends (bigger_on / smaller_on). Andrew, 2026-11-28.
    pub fn cycle_on(self, square: bool, right: bool) -> VideoMode {
        let steps = Self::steps(square);
        let n = steps.len();
        let at = steps.iter().position(|m| *m == self.on(square)).unwrap_or(0);
        steps[if right { (at + 1) % n } else { (at + n - 1) % n }]
    }
}

/// The official Slot bezel's window is cut for integer scale only, the
/// Watomsk overlays' for the full-height picture (integer fits inside it);
/// nothing can frame a stretched picture.
pub fn bezel_fits(bezel: Bezel, mode: VideoMode) -> bool {
    match bezel {
        Bezel::None => true,
        Bezel::Default => matches!(mode, VideoMode::Actual | VideoMode::Fit),
        _ => mode != VideoMode::Stretch,
    }
}

/// Why `bezel` is hidden in `mode`, for the short Android message.
pub fn bezel_hidden_message(bezel: Bezel, mode: VideoMode) -> Option<&'static str> {
    if bezel_fits(bezel, mode) {
        return None;
    }
    Some(if mode == VideoMode::Stretch {
        "No bezel in Stretch."
    } else {
        "The slot. bezel needs Integer scale."
    })
}

/// The picture's effect. With no shader picked it was sharp-bilinear
/// wherever pixels came out uneven (Original Ratio, home consoles); since
/// 2026-11-28 no shader is Pixel AA (sharp-shimmerless) at every size,
/// sharper than sharp-bilinear and exactly nearest at Integer (Andrew).
pub fn screen_effect(shader: Shader, _platform: Platform, _mode: VideoMode) -> ScreenEffect {
    shader.effect()
}

pub fn video_mode_for(root: &Path, stem: &str, platform: Platform, panel: (u32, u32)) -> VideoMode {
    ini::value(root, VIDEO_MODE_FILE, stem)
        .as_deref()
        .and_then(VideoMode::parse)
        .unwrap_or_else(|| system_mode(root, platform, panel))
}

/// Settings > Systems' Screen Size: the size a system's games start at
/// until one is given its own with L1/R1 or the pause menu. Kept in the
/// same file as the games', under a key no ROM name starts with.
pub(crate) fn system_key(platform: Platform) -> String {
    format!("*{}", platform.dir_name().to_ascii_lowercase())
}

pub fn system_mode(root: &Path, platform: Platform, panel: (u32, u32)) -> VideoMode {
    ini::value(root, VIDEO_MODE_FILE, &system_key(platform))
        .as_deref()
        .and_then(VideoMode::parse)
        .unwrap_or_else(|| default_mode(platform, panel))
}

pub fn write_system_mode(root: &Path, platform: Platform, mode: VideoMode) -> std::io::Result<()> {
    ini::write(root, VIDEO_MODE_FILE, &system_key(platform), mode.as_str())
}

/// Whether the panel already has this system's shape (within 1%): the
/// picture then fills it and neither Screen Size nor a bezel is offered,
/// as GBA on the KONKR's 3:2 screen.
pub fn screen_fits(platform: Platform, panel: (u32, u32)) -> bool {
    // The handhelds' LCDs (the Neo Geo Pocket's and WonderSwan's too):
    // the picture's own shape.
    let shape = if platform.handheld() || matches!(platform, Platform::Ngp | Platform::Ws) {
        let (w, h) = platform.picture();
        w as f32 / h as f32
    } else {
        4.0 / 3.0
    };
    let panel = panel.0.max(1) as f32 / panel.1.max(1) as f32;
    (panel / shape - 1.0).abs() < 0.01
}

/// Every system starts at Original Ratio, full height (Siham's per-ratio
/// plan, 2026-11-04: GB, GBC and GBA on every screen; GBA already fills a
/// 3:2 panel), except NES and SNES on screens narrower than 4:3: Integer
/// overscale there, in square pixels.
pub fn default_mode(platform: Platform, panel: (u32, u32)) -> VideoMode {
    if square_pixels(platform, panel) { VideoMode::Actual } else { VideoMode::Aspect }
}

fn narrow(panel: (u32, u32)) -> bool {
    panel_aspect(panel) < 4.0 / 3.0 * 0.99
}

/// NES and SNES on screens narrower than 4:3 (the Retroid Pocket Classic,
/// the 1:1 screens) show square pixels, 8:7 for a 256x224 picture: Integer
/// is overscale (the next whole multiple up, a few pixels cut at the
/// edges), then Original Ratio and Stretch (Siham, 2026-11-03).
pub fn square_pixels(platform: Platform, panel: (u32, u32)) -> bool {
    matches!(platform, Platform::Nes | Platform::Snes | Platform::Fds) && narrow(panel)
}

/// A frame's shape in its console's own pixels: SNES hi-res and interlaced
/// frames (512 wide, 448 tall) count their pixels double.
pub fn square_aspect(frame: (u32, u32)) -> f32 {
    let w = if frame.0 >= 400 { frame.0 / 2 } else { frame.0 };
    let h = if frame.1 >= 400 { frame.1 / 2 } else { frame.1 };
    w.max(1) as f32 / h.max(1) as f32
}

/// How a home console frame fills the screen in `mode`.
pub fn home_fit(platform: Platform, mode: VideoMode, aspect: f32, frame: (u32, u32),
    panel: (u32, u32)) -> slot_gfx::Fit
{
    if square_pixels(platform, panel) {
        let a = square_aspect(frame);
        return match mode {
            VideoMode::Actual => slot_gfx::Fit::Overscale(a),
            VideoMode::Fit => slot_gfx::Fit::Integer(a),
            VideoMode::Aspect => slot_gfx::Fit::Aspect(a),
            VideoMode::Wide => slot_gfx::Fit::Aspect(4.0 / 3.0),
            VideoMode::Stretch => slot_gfx::Fit::Stretch,
        };
    }
    match mode {
        VideoMode::Actual | VideoMode::Fit => slot_gfx::Fit::Integer(aspect),
        VideoMode::Aspect | VideoMode::Wide => slot_gfx::Fit::Aspect(aspect),
        VideoMode::Stretch => slot_gfx::Fit::Stretch,
    }
}

pub fn write_video_mode(root: &Path, stem: &str, mode: VideoMode) -> std::io::Result<()> {
    ini::write(root, VIDEO_MODE_FILE, stem, mode.as_str())
}

/// Where the picture lands on the real panel, in panel pixels: Integer is
/// the largest whole multiple that fits, Original Ratio the largest size at
/// the system's own shape, Stretch the whole panel. On the KONKR's 960x640
/// this is exactly the 3:2 frame's old geometry.
pub fn picture_rect(platform: Platform, mode: VideoMode, panel: (u32, u32)) -> [f32; 4] {
    let (pw, ph) = (panel.0.max(1) as f32, panel.1.max(1) as f32);
    let (w, h) = platform.picture();
    let (w, h) = (w as f32, h as f32);
    let fit = (pw / w).min(ph / h);
    let (dw, dh) = match mode {
        VideoMode::Actual | VideoMode::Fit => {
            let k = fit.floor().max(1.0);
            (w * k, h * k)
        }
        VideoMode::Aspect | VideoMode::Wide => (w * fit, h * fit),
        VideoMode::Stretch => (pw, ph),
    };
    [((pw - dw) / 2.0).floor(), ((ph - dh) / 2.0).floor(), dw, dh]
}

/// The picture a bezel's window is cut for: the slot. bezel frames the
/// Integer picture, Watomsk's the full Original Ratio one.
pub fn bezel_window(bezel: Bezel, platform: Platform, panel: (u32, u32)) -> [f32; 4] {
    let mode = if bezel == Bezel::Default { VideoMode::Actual } else { VideoMode::Aspect };
    picture_rect(platform, mode, panel)
}

/// A bezel needs room around its window: under 8% of the panel's width on
/// each side (the Retroid Pocket Classic's near-square screen) it would
/// only cover the picture's edge, so it stays hidden.
pub fn bezel_has_room(bezel: Bezel, platform: Platform, panel: (u32, u32)) -> bool {
    let [x, ..] = bezel_window(bezel, platform, panel);
    x >= 0.08 * panel.0 as f32
}

/// How a Watomsk overlay sits on this panel.
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum WatomskFit {
    /// His side frame drawn for `Shape`, its window over this rect.
    Side(Shape, [f32; 4]),
    /// The picture at the top of the screen (this rect), his logo centred
    /// in the band under it (GBA and Mega Drive on narrower screens).
    Band([f32; 4]),
    /// slot.'s own overlay (Neo Geo Pocket, WonderSwan), drawn around the
    /// picture at this rect (at the top of the screen for a band).
    Own(Place, [f32; 4]),
    /// A thin strip with the system's logo under the picture (3.0.21), on a
    /// screen that is almost 4:3 where neither the side frame nor a whole
    /// band fits: the picture shrinks a little (`StripFit::picture`, at the
    /// top) and the strip takes the rows below it.
    Strip(watomsk::StripFit),
}

/// Under 4% of the panel on each side (or under it) a frame would only
/// cover the picture's edge: no overlay there.
const ROOM: f32 = 0.04;

fn panel_aspect(panel: (u32, u32)) -> f32 {
    panel.0.max(1) as f32 / panel.1.max(1) as f32
}

/// A home console picture on `panel`, as slot_gfx::fit_window draws it at
/// `fit` (`top`: at the top of the screen instead of centred).
pub fn fit_rect(fit: slot_gfx::Fit, frame: (u32, u32), panel: (u32, u32), top: bool) -> [f32; 4] {
    let (ow, oh) = (panel.0.max(1) as f32, panel.1.max(1) as f32);
    let [_, _, uw, vh] = slot_gfx::fit_window(fit, frame, (ow, oh));
    let (pw, ph) = (ow / uw.max(1e-6), oh / vh.max(1e-6));
    let y = if top { 0.0 } else { (oh - ph) / 2.0 };
    [(ow - pw) / 2.0, y, pw, ph]
}

/// Where a Neo Geo Pocket or WonderSwan overlay goes on `panel` (upstream
/// 3.0, Siham 2026-11-21): in the bars beside the Original Ratio picture
/// when they are at least own_overlay::MIN_BAR of the screen's height,
/// else in a band of at least as much under the picture moved to the top,
/// else nowhere. Never in Stretch. The window is the picture as the game
/// draws it in `mode` (home_fit: Integer, Original Ratio), so it frames
/// the fork's own sizes. `home` is the core's display aspect (Beetle
/// Cygne's 9:14 for a game played upright) and frame size.
pub fn own_place(platform: Platform, mode: VideoMode, panel: (u32, u32),
    home: (f32, (u32, u32))) -> Option<(Place, [f32; 4])>
{
    if mode == VideoMode::Stretch { return None; }
    let (pw, ph) = (panel.0.max(1) as f32, panel.1.max(1) as f32);
    let (aspect, frame) = home;
    let full = fit_rect(slot_gfx::Fit::Aspect(aspect), frame, panel, false);
    let min = own_overlay::MIN_BAR * ph;
    let shown = |top| fit_rect(home_fit(platform, mode, aspect, frame, panel), frame, panel, top);
    if full[3] >= ph - 0.5 && full[0] >= min {
        Some((Place::Side, shown(false)))
    } else if full[2] >= pw - 0.5 && ph - full[3] >= min {
        Some((Place::Band, shown(true)))
    } else {
        None
    }
}

/// The shapes a Neo Geo Pocket or WonderSwan picture takes: the
/// WonderSwan's games are also played upright.
fn own_shapes(platform: Platform) -> &'static [(f32, (u32, u32))] {
    match platform {
        Platform::Ngp => &[(160.0 / 152.0, (160, 152))],
        Platform::Ws => &[(224.0 / 144.0, (224, 144)), (144.0 / 224.0, (144, 224))],
        _ => &[],
    }
}

/// Where `bezel`'s Watomsk overlay goes (Siham's plan, 2026-11-03):
/// GB/GBC beside the Original Ratio picture (not on near-square screens);
/// GBA nowhere on 3:2, beside it on wider screens in Original Ratio
/// (Perfect_GBA's layout), at the bottom otherwise; NES/SNES/Mega Drive
/// beside the 4:3 picture on wider screens, nothing on 4:3, and on
/// narrower screens only the Mega Drive, at the bottom. The PlayStation and
/// TurboGrafx-CD frames go beside the 4:3 picture like the NES's. Never in
/// Stretch.
/// `home` is the console's display aspect and frame size.
pub fn watomsk_fit(bezel: Bezel, platform: Platform, mode: VideoMode, panel: (u32, u32),
    home: (f32, (u32, u32))) -> Option<WatomskFit>
{
    if !bezel_fits(bezel, mode) || !Bezel::list(platform).contains(&bezel) { return None; }
    // slot.'s own overlays (Neo Geo Pocket, WonderSwan).
    if bezel.own(false).is_some() {
        let (place, pic) = own_place(platform, mode, panel, home)?;
        return Some(WatomskFit::Own(place, pic));
    }
    let design = bezel.watomsk()?;
    let a = panel_aspect(panel);
    let (pw, ph) = (panel.0 as f32, panel.1 as f32);
    let side = |window: [f32; 4]| (window[0] >= ROOM * pw)
        .then(|| WatomskFit::Side(watomsk::nearest_shape(design, panel), window));
    let band = |mut pic: [f32; 4]| {
        pic[1] = 0.0;
        (ph - pic[3] >= ROOM * ph).then_some(WatomskFit::Band(pic))
    };
    match platform {
        Platform::Gb | Platform::Gbc => side(picture_rect(platform, VideoMode::Aspect, panel)),
        Platform::Gba => {
            if screen_fits(platform, panel) { return None; }
            if a > 1.5 && mode == VideoMode::Aspect {
                side(picture_rect(platform, VideoMode::Aspect, panel))
            } else {
                band(picture_rect(platform, mode, panel))
            }
        }
        Platform::Md => {
            if a > 4.0 / 3.0 * 1.01 {
                side(fit_rect(slot_gfx::Fit::Aspect(4.0 / 3.0), home.1, panel, false))
            } else if a < 4.0 / 3.0 * 0.99 && watomsk::has_band(design) {
                band(fit_rect(home_fit(platform, mode, home.0, home.1, panel), home.1, panel, true))
            } else {
                None
            }
        }
        Platform::Nes | Platform::Snes | Platform::Psx | Platform::Tgcd | Platform::NeoGeo
        | Platform::Fds => {
            let existing = if a > 4.0 / 3.0 * 1.01 {
                side(fit_rect(slot_gfx::Fit::Aspect(4.0 / 3.0), home.1, panel, false))
            } else if a < 4.0 / 3.0 * 0.99 && watomsk::has_band(design) {
                band(fit_rect(home_fit(platform, mode, home.0, home.1, panel), home.1, panel, true))
            } else {
                None
            };
            // Neither a side frame nor a band fits (an almost 4:3 screen):
            // the thin logo strip under a slightly smaller picture.
            existing.or_else(|| strip_fit(design, platform, mode, panel, home))
        }
        // The Neo Geo Pocket's and WonderSwan's own overlays: above.
        Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast
        | Platform::Ngp | Platform::Ws => None,
    }
}

/// The strip layout for a home console at Original Ratio, where
/// `watomsk::narrow_plan` finds no room for a side frame or a band. Only the
/// plain `Fit::Aspect` picture is planned (not Integer / Actual / Stretch,
/// whose pictures are smaller or the whole screen): nothing there.
fn strip_fit(design: watomsk::Design, platform: Platform, mode: VideoMode, panel: (u32, u32),
    home: (f32, (u32, u32))) -> Option<WatomskFit>
{
    if mode != VideoMode::Aspect || !watomsk::has_strip(design) { return None; }
    let slot_gfx::Fit::Aspect(aspect) = home_fit(platform, mode, home.0, home.1, panel)
        else { return None };
    match watomsk::narrow_plan(panel, aspect) {
        watomsk::Narrow::Strip(fit) => Some(WatomskFit::Strip(fit)),
        _ => None,
    }
}

/// Whether a system's Bezel row means anything on this panel.
pub fn bezel_offered(platform: Platform, panel: (u32, u32)) -> bool {
    let a = panel_aspect(panel);
    match platform {
        Platform::Gb | Platform::Gbc =>
            picture_rect(platform, VideoMode::Aspect, panel)[0] >= ROOM * panel.0 as f32,
        Platform::Gba | Platform::Md => !screen_fits(platform, panel),
        // Beside the 4:3 picture on wider screens, a band under it on
        // narrower ones, a thin strip under it on an almost 4:3 screen
        // (every home console has a band and a strip logo).
        Platform::Nes | Platform::Snes | Platform::Psx | Platform::Tgcd | Platform::NeoGeo | Platform::Fds => true,
        // Where one of its shapes leaves room for slot.'s own overlay.
        Platform::Ngp | Platform::Ws => own_shapes(platform).iter().any(|&home|
            own_place(platform, VideoMode::Aspect, panel, home).is_some()),
        Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast => false,
    }
}

/// The game texture's own picture: GB/GBC sit centred in the 240x160 frame.
pub fn picture_source(platform: Platform) -> [f32; 4] {
    let (w, h) = platform.picture();
    let x = SRC_W.saturating_sub(w) / 2;
    let y = SRC_H.saturating_sub(h) / 2;
    [
        x as f32 / SRC_W as f32,
        y as f32 / SRC_H as f32,
        w as f32 / SRC_W as f32,
        h as f32 / SRC_H as f32,
    ]
}

/// Whether the picture is a whole multiple of the system's pixels.
pub fn whole_scale(platform: Platform, rect: [f32; 4]) -> bool {
    let (w, h) = platform.picture();
    let (kx, ky) = (rect[2] / w as f32, rect[3] / h as f32);
    kx >= 1.0 && (kx - kx.round()).abs() < 0.01 && (ky - ky.round()).abs() < 0.01
}

pub fn source_rect(platform: Platform, mode: VideoMode) -> [f32; 4] {
    let (w, h) = platform.picture();
    if mode == VideoMode::Actual || (w, h) == (SRC_W, SRC_H) {
        return WHOLE_TEXTURE;
    }
    let y = SRC_H.saturating_sub(h) / 2;
    if mode == VideoMode::Aspect {
        // Widen the crop to the panel's shape so the picture keeps its ratio.
        let shown = SRC_W as f32 * h as f32 / SRC_H as f32;
        let x = (SRC_W as f32 - shown) / 2.0;
        return [
            x / SRC_W as f32,
            y as f32 / SRC_H as f32,
            shown / SRC_W as f32,
            h as f32 / SRC_H as f32,
        ];
    }
    let x = SRC_W.saturating_sub(w) / 2;
    [
        x as f32 / SRC_W as f32,
        y as f32 / SRC_H as f32,
        w as f32 / SRC_W as f32,
        h as f32 / SRC_H as f32,
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_konkr_keeps_its_three_sizes() {
        let kpa = (960, 640);
        assert_eq!(picture_rect(Platform::Gb, VideoMode::Actual, kpa), [160.0, 32.0, 640.0, 576.0]);
        let [x, y, w, h] = picture_rect(Platform::Gb, VideoMode::Aspect, kpa);
        assert_eq!((y, h), (0.0, 640.0));
        assert!((w - 711.111).abs() < 0.01 && x == 124.0);
        assert_eq!(picture_rect(Platform::Gb, VideoMode::Stretch, kpa), [0.0, 0.0, 960.0, 640.0]);
        for mode in [VideoMode::Actual, VideoMode::Aspect, VideoMode::Stretch] {
            assert_eq!(picture_rect(Platform::Gba, mode, kpa), [0.0, 0.0, 960.0, 640.0]);
        }
        for bezel in [Bezel::Default, Bezel::Gb, Bezel::Color] {
            assert!(bezel_has_room(bezel, Platform::Gb, kpa));
        }
    }

    #[test]
    fn other_panels_use_their_whole_screen() {
        let rpc = (1240, 1080);
        assert_eq!(picture_rect(Platform::Gb, VideoMode::Actual, rpc), [60.0, 36.0, 1120.0, 1008.0]);
        assert_eq!(picture_rect(Platform::Gba, VideoMode::Actual, rpc), [20.0, 140.0, 1200.0, 800.0]);
        assert!(!bezel_has_room(Bezel::Default, Platform::Gb, rpc));
        assert!(!bezel_has_room(Bezel::Gb, Platform::Gbc, rpc));
        let wide = (1920, 1080);
        assert_eq!(picture_rect(Platform::Gba, VideoMode::Actual, wide), [240.0, 60.0, 1440.0, 960.0]);
        assert!(bezel_has_room(Bezel::Gb, Platform::Gb, wide));
        let four_three = (1440, 1080);
        assert!(bezel_has_room(Bezel::Pocket, Platform::Gb, four_three));
        assert!(whole_scale(Platform::Gb, picture_rect(Platform::Gb, VideoMode::Actual, four_three)));
        assert!(!whole_scale(Platform::Gb, picture_rect(Platform::Gb, VideoMode::Aspect, four_three)));
    }

    #[test]
    fn neo_geo_pocket_and_wonderswan_wear_their_own_overlays() {
        use VideoMode::*;
        let kpa = (960, 640);
        let ngp = (160.0 / 152.0, (160, 152));
        let ws = (224.0 / 144.0, (224, 144));
        let upright = (144.0 / 224.0, (144, 224));
        // The KONKR's 3:2: bars beside the full-height picture.
        let Some(WatomskFit::Own(Place::Side, pic)) =
            watomsk_fit(Bezel::NgpAuto, Platform::Ngp, Aspect, kpa, ngp) else { panic!() };
        assert_eq!(pic[3], 640.0);
        assert!((pic[2] - 640.0 * 160.0 / 152.0).abs() < 0.5 && (pic[0] - (960.0 - pic[2]) / 2.0).abs() < 0.5);
        // Integer: the window is the 4x picture the game draws (608 tall).
        let Some(WatomskFit::Own(Place::Side, pic)) =
            watomsk_fit(Bezel::Ngp, Platform::Ngp, Actual, kpa, ngp) else { panic!() };
        assert_eq!((pic[2], pic[3]), (640.0, 608.0));
        assert_eq!(pic[1], 16.0);
        // WonderSwan on 3:2: 14:9 nearly fills it (a 23 px strip, under
        // MIN_BAR), so no overlay; an upright game has wide bars.
        assert_eq!(watomsk_fit(Bezel::WsAuto, Platform::Ws, Aspect, kpa, ws), None);
        // 4:3: a band under the 14:9 picture, moved to the top.
        let Some(WatomskFit::Own(Place::Band, pic)) =
            watomsk_fit(Bezel::WsAuto, Platform::Ws, Aspect, (1440, 1080), ws) else { panic!() };
        assert_eq!((pic[1], pic[2]), (0.0, 1440.0));
        assert!(1080.0 - pic[3] >= own_overlay::MIN_BAR * 1080.0);
        let Some(WatomskFit::Own(Place::Side, pic)) =
            watomsk_fit(Bezel::WsColor, Platform::Ws, Aspect, kpa, upright) else { panic!() };
        assert!(pic[0] > 250.0 && pic[3] == 640.0);
        // 16:9: bars for both.
        assert!(matches!(watomsk_fit(Bezel::Ws, Platform::Ws, Aspect, (1920, 1080), ws),
            Some(WatomskFit::Own(Place::Side, _))));
        // Never in Stretch, never with OFF, never another system's.
        assert_eq!(watomsk_fit(Bezel::NgpAuto, Platform::Ngp, Stretch, kpa, ngp), None);
        assert_eq!(watomsk_fit(Bezel::None, Platform::Ngp, Aspect, kpa, ngp), None);
        assert_eq!(watomsk_fit(Bezel::WsAuto, Platform::Ngp, Aspect, kpa, ngp), None);
        assert_eq!(watomsk_fit(Bezel::NgpAuto, Platform::Gb, Aspect, kpa, ngp), None);
        // Offered where some shape has room: the KONKR, 4:3, 16:9 and the
        // square screens for the WonderSwan (a band under 14:9, bars beside
        // 9:14); not the Neo Geo Pocket on a square screen, which it fills
        // all but a 5 % strip of.
        for panel in [kpa, (1440, 1080), (1920, 1080)] {
            assert!(bezel_offered(Platform::Ngp, panel), "{panel:?}");
            assert!(bezel_offered(Platform::Ws, panel), "{panel:?}");
        }
        assert!(!bezel_offered(Platform::Ngp, (720, 720)));
        assert_eq!(watomsk_fit(Bezel::NgpAuto, Platform::Ngp, Aspect, (720, 720), ngp), None);
        assert!(bezel_offered(Platform::Ws, (720, 720)));
        assert!(matches!(own_place(Platform::Ws, Aspect, (720, 720), ws), Some((Place::Band, _))));
        assert!(matches!(own_place(Platform::Ws, Aspect, (720, 720), upright), Some((Place::Side, _))));
    }

    #[test]
    fn watomsk_overlays_follow_the_plan_on_every_screen() {
        use WatomskFit::*;
        use VideoMode::*;
        let nes = (4.0 / 3.0, (256, 240));
        let gb = |b, p, m, panel| watomsk_fit(b, p, m, panel, nes);
        // GB/GBC: beside the picture on 3:2, 4:3, 16:9; not on squares.
        assert!(matches!(gb(Bezel::Gb, Platform::Gb, Aspect, (960, 640)), Some(Side(Shape::ThreeTwo, _))));
        assert!(matches!(gb(Bezel::Pocket, Platform::Gb, Actual, (1024, 768)), Some(Side(Shape::FourThree, _))));
        assert!(matches!(gb(Bezel::Color, Platform::Gbc, Aspect, (1920, 1080)), Some(Side(Shape::SixteenNine, _))));
        assert_eq!(gb(Bezel::Gb, Platform::Gb, Aspect, (720, 720)), None);
        assert_eq!(gb(Bezel::Gb, Platform::Gb, Aspect, (1240, 1080)), None);
        assert_eq!(gb(Bezel::Gb, Platform::Gb, Stretch, (960, 640)), None);
        assert_eq!(gb(Bezel::Color, Platform::Gb, Aspect, (960, 640)), None, "not a GB frame");
        // GBA: nothing on 3:2, Perfect_GBA's side frame on 16:9 Original,
        // the band under the picture otherwise.
        let gba = Bezel::GbaClassic;
        assert_eq!(gb(gba, Platform::Gba, Actual, (960, 640)), None);
        assert!(matches!(gb(gba, Platform::Gba, Aspect, (1920, 1080)), Some(Side(Shape::SixteenNine, _))));
        assert_eq!(gb(gba, Platform::Gba, Actual, (1920, 1080)), Some(Band([240.0, 0.0, 1440.0, 960.0])));
        assert_eq!(gb(gba, Platform::Gba, Aspect, (1024, 768)), Some(Band([0.0, 0.0, 1024.0, 682.6667])));
        assert_eq!(gb(gba, Platform::Gba, Actual, (1240, 1080)), Some(Band([20.0, 0.0, 1200.0, 800.0])));
        assert_eq!(gb(gba, Platform::Gba, Actual, (720, 720)), Some(Band([0.0, 0.0, 720.0, 480.0])));
        // NES/SNES: beside on 3:2 and 16:9, nothing on 4:3 or squares.
        assert!(matches!(gb(Bezel::Nes, Platform::Nes, Aspect, (960, 640)),
            Some(Side(Shape::ThreeTwo, [x, 0.0, _, 640.0])) if (x - 53.33).abs() < 0.1));
        assert!(matches!(gb(Bezel::SnesAlt, Platform::Snes, Actual, (1920, 1080)), Some(Side(Shape::SixteenNine, _))));
        // ... where neither a frame nor a band fits (4:3, and a 1240x1080
        // screen with the SNES's 8:7 pixels) the thin logo strip goes under a
        // slightly smaller picture (3.0.21).
        let Some(Strip(f)) = gb(Bezel::Nes, Platform::Nes, Aspect, (1024, 768)) else { panic!() };
        assert_eq!(f.picture[1], 0.0);
        assert!((f.picture[3] + f.strip[3] - 768.0).abs() < 0.01, "picture + strip fill the height");
        assert!((f.picture[2] / f.picture[3] - 4.0 / 3.0).abs() < 1e-3);
        assert!(matches!(gb(Bezel::Snes, Platform::Snes, Aspect, (1240, 1080)), Some(Strip(_))));
        // Only at Original Ratio: Integer / Actual / Stretch pictures keep
        // their old (no overlay) behaviour on a 4:3 screen.
        assert_eq!(gb(Bezel::Nes, Platform::Nes, Stretch, (1024, 768)), None);
        assert_eq!(gb(Bezel::Nes, Platform::Nes, Fit, (1024, 768)), None);
        // Not for a system with no strip logo or a side frame that fits.
        assert!(matches!(gb(Bezel::Nes, Platform::Nes, Aspect, (1920, 1080)), Some(Side(..))));
        assert!(matches!(gb(Bezel::Nes, Platform::Nes, Aspect, (720, 720)), Some(Band(..))));
        // Mega Drive: and at the bottom of squares.
        let md = (4.0 / 3.0, (320, 224));
        assert_eq!(watomsk_fit(Bezel::GenesisClassic, Platform::Md, Aspect, (720, 720), md),
            Some(Band([0.0, 0.0, 720.0, 540.0])));
        assert_eq!(watomsk_fit(Bezel::MegaDrive, Platform::Md, Aspect, (1024, 768), md), None);
        assert!(bezel_offered(Platform::Md, (720, 720)) && bezel_offered(Platform::Snes, (720, 720)));
        assert!(bezel_offered(Platform::Snes, (1024, 768)), "the strip");
        assert!(!bezel_offered(Platform::Gba, (960, 640)) && bezel_offered(Platform::Nes, (960, 640)));
        assert!(!bezel_offered(Platform::Gb, (1240, 1080)));
    }

    #[test]
    fn every_home_console_has_a_band_on_square_screens() {
        use VideoMode::*;
        use WatomskFit::Band;
        let nes = (4.0 / 3.0, (256, 240));
        // 4:3 on a 1:1 screen: the full width at the top, the logo under it.
        assert_eq!(watomsk_fit(Bezel::Nes, Platform::Nes, Wide, (720, 720), nes),
            Some(Band([0.0, 0.0, 720.0, 540.0])));
        let snes = (4.0 / 3.0, (256, 224));
        assert_eq!(watomsk_fit(Bezel::Snes, Platform::Snes, Wide, (720, 720), snes),
            Some(Band([0.0, 0.0, 720.0, 540.0])));
        // Integer (No Crop): 2x of 256x224 in square pixels, at the top.
        assert_eq!(watomsk_fit(Bezel::Snes, Platform::Snes, Fit, (720, 720), snes),
            Some(Band([104.0, 0.0, 512.0, 448.0])));
        for (bezel, platform) in [(Bezel::Psx, Platform::Psx), (Bezel::Turbografx, Platform::Tgcd), (Bezel::NeoGeo, Platform::NeoGeo)] {
            assert!(bezel_offered(platform, (720, 720)), "{platform:?}");
            assert!(matches!(watomsk_fit(bezel, platform, Aspect, (720, 720), (4.0 / 3.0, (320, 240))),
                Some(Band(_))), "{platform:?}");
        }
    }

    #[test]
    fn nes_and_snes_on_narrow_screens_have_five_sizes() {
        use VideoMode::*;
        let snes = (256, 224);
        let fit = |mode| home_fit(Platform::Snes, mode, 4.0 / 3.0, snes, (720, 720));
        assert_eq!(fit(Fit), slot_gfx::Fit::Integer(256.0 / 224.0), "nothing cut");
        assert_eq!(fit(Actual), slot_gfx::Fit::Overscale(256.0 / 224.0), "still the default");
        assert_eq!(fit(Wide), slot_gfx::Fit::Aspect(4.0 / 3.0));
        assert_eq!(default_mode(Platform::Snes, (720, 720)), Actual);
        let mut mode = Fit;
        let mut seen = vec![mode];
        while mode.bigger_on(true) != mode { mode = mode.bigger_on(true); seen.push(mode); }
        assert_eq!(seen, [Fit, Actual, Aspect, Wide, Stretch]);
        assert_eq!(Fit.smaller_on(true), Fit);
        // Elsewhere the two extra sizes are Integer and Original Ratio.
        assert_eq!(Fit.bigger_on(false), Aspect);
        assert_eq!(Wide.smaller_on(false), Actual);
        assert_eq!(VideoMode::parse("fit"), Some(Fit));
        assert_eq!(VideoMode::parse(Wide.as_str()), Some(Wide));
    }

    #[test]
    fn game_boys_start_at_original_ratio_on_every_screen() {
        for panel in [(1240, 1080), (960, 640), (1440, 1080), (1920, 1080), (720, 720)] {
            for platform in [Platform::Gb, Platform::Gbc, Platform::Gba] {
                assert_eq!(default_mode(platform, panel), VideoMode::Aspect, "{platform:?} {panel:?}");
            }
        }
    }

    #[test]
    fn nes_and_snes_use_square_pixels_on_narrow_screens() {
        use slot_gfx::Fit;
        let rpc = (1240, 1080);
        assert_eq!(default_mode(Platform::Snes, rpc), VideoMode::Actual);
        assert_eq!(default_mode(Platform::Nes, (720, 720)), VideoMode::Actual);
        assert_eq!(default_mode(Platform::Md, rpc), VideoMode::Aspect);
        assert_eq!(default_mode(Platform::Snes, (960, 640)), VideoMode::Aspect);
        assert_eq!(home_fit(Platform::Snes, VideoMode::Actual, 4.0 / 3.0, (512, 448), rpc),
            Fit::Overscale(256.0 / 224.0));
        assert_eq!(home_fit(Platform::Nes, VideoMode::Aspect, 4.0 / 3.0, (256, 240), rpc),
            Fit::Aspect(256.0 / 240.0));
        assert_eq!(home_fit(Platform::Nes, VideoMode::Actual, 4.0 / 3.0, (256, 240), (960, 640)),
            Fit::Integer(4.0 / 3.0));
    }

    #[test]
    fn shoulders_step_through_the_three_sizes() {
        assert_eq!(VideoMode::Actual.bigger(), VideoMode::Aspect);
        assert_eq!(VideoMode::Aspect.bigger(), VideoMode::Stretch);
        assert_eq!(VideoMode::Stretch.bigger(), VideoMode::Stretch);
        assert_eq!(VideoMode::Stretch.smaller(), VideoMode::Aspect);
        assert_eq!(VideoMode::Aspect.smaller(), VideoMode::Actual);
        assert_eq!(VideoMode::Actual.smaller(), VideoMode::Actual);
        assert_eq!(VideoMode::parse("aspect"), Some(VideoMode::Aspect));
    }

    #[test]
    fn aspect_keeps_the_game_boy_ratio_on_a_3_2_panel() {
        let [x, y, w, h] = source_rect(Platform::Gb, VideoMode::Aspect);
        let (tw, th) = (w * SRC_W as f32, h * SRC_H as f32);
        assert!((th - 144.0).abs() < 1e-3);
        assert!((tw / th - SRC_W as f32 / SRC_H as f32).abs() < 1e-4);
        assert!((x + w / 2.0 - 0.5).abs() < 1e-6 && (y + h / 2.0 - 0.5).abs() < 1e-6);
        // Shown on the whole panel, the 160 game columns keep 10:9.
        let game_w = 160.0 / tw * 3.0;
        assert!((game_w / 2.0 - 10.0 / 9.0).abs() < 1e-3);
    }

    #[test]
    fn no_shader_is_pixel_aa_at_every_size() {
        // ScreenEffect::None reads the game through Pixel AA (shaders.rs).
        assert_eq!(screen_effect(Shader::Off, Platform::Gb, VideoMode::Aspect),
            ScreenEffect::None);
        assert_eq!(screen_effect(Shader::Off, Platform::Md, VideoMode::Aspect),
            ScreenEffect::None);
        assert_eq!(screen_effect(Shader::Off, Platform::Gb, VideoMode::Actual),
            ScreenEffect::None);
        assert_eq!(screen_effect(Shader::Grid, Platform::Gb, VideoMode::Aspect),
            ScreenEffect::Grid);
        assert_eq!(screen_effect(Shader::Off, Platform::Gba, VideoMode::Aspect),
            ScreenEffect::None);
    }

    #[test]
    fn each_bezel_fits_only_its_sizes() {
        use VideoMode::*;
        for mode in [Actual, Aspect, Stretch] {
            assert!(bezel_fits(Bezel::None, mode));
        }
        assert!(bezel_fits(Bezel::Default, Actual));
        assert!(!bezel_fits(Bezel::Default, Aspect));
        for watomsk in [Bezel::Gb, Bezel::Pocket, Bezel::Color] {
            assert!(bezel_fits(watomsk, Actual));
            assert!(bezel_fits(watomsk, Aspect));
            assert!(!bezel_fits(watomsk, Stretch));
            assert_eq!(bezel_hidden_message(watomsk, Stretch), Some("No bezel in Stretch."));
        }
        assert_eq!(bezel_hidden_message(Bezel::Default, Stretch), Some("No bezel in Stretch."));
        assert!(bezel_hidden_message(Bezel::Default, Aspect).unwrap().contains("Integer"));
        assert_eq!(bezel_hidden_message(Bezel::Gb, Aspect), None);
    }
}

#[cfg(test)]
mod watomsk_preview {
    use super::*;

    /// SLOT_OVERLAY_PREVIEW=<dir> cargo test -p slot-android watomsk_preview -- --ignored
    #[test]
    #[ignore]
    fn write_watomsk_previews() {
        use slot_ui::fit_overlay::{fit_band, fit_overlay};
        let Ok(dir) = std::env::var("SLOT_OVERLAY_PREVIEW") else { return };
        let panels = [(960, 640), (1024, 768), (1920, 1080), (720, 720), (1240, 1080), (1280, 800)];
        let cases = [(Platform::Gb, Bezel::Gb), (Platform::Gbc, Bezel::Color),
            (Platform::Gba, Bezel::GbaClassic), (Platform::Nes, Bezel::Nes),
            (Platform::Snes, Bezel::SnesAlt), (Platform::Md, Bezel::GenesisClassic),
            (Platform::Md, Bezel::MegaDrive), (Platform::Psx, Bezel::Psx),
            (Platform::Tgcd, Bezel::Turbografx), (Platform::Tgcd, Bezel::PcEngine),
            (Platform::Ngp, Bezel::NgpColor), (Platform::Ws, Bezel::Ws)];
        for panel in panels {
            for (platform, bezel) in cases {
                for mode in [VideoMode::Actual, VideoMode::Aspect] {
                    let home = match platform {
                        Platform::Md => (4.0 / 3.0, (320, 224)),
                        Platform::Ngp => (160.0 / 152.0, (160, 152)),
                        Platform::Ws => (224.0 / 144.0, (224, 144)),
                        _ => (4.0 / 3.0, (256, 224)),
                    };
                    let Some(fit) = watomsk_fit(bezel, platform, mode, panel, home) else { continue };
                    let (rgba, pic) = match fit {
                        WatomskFit::Side(shape, window) => {
                            let side = slot_ui::watomsk::side(bezel.watomsk().unwrap(), shape).unwrap();
                            (fit_overlay(&side.art(), panel, window), window)
                        }
                        WatomskFit::Band(pic) => {
                            let band = slot_ui::watomsk::band(bezel.watomsk().unwrap()).unwrap();
                            (fit_band(&band.art(), panel, pic), pic)
                        }
                        WatomskFit::Own(place, pic) => (own_overlay::draw(
                            bezel.own(false).unwrap(), place, panel, pic).unwrap(), pic),
                        WatomskFit::Strip(f) => {
                            let strip = slot_ui::watomsk::strip(bezel.watomsk().unwrap()).unwrap();
                            (slot_ui::watomsk::fit_strip(&strip, panel, &f, None), f.picture)
                        }
                    };
                    let name = format!("{dir}/{:?}-{:?}-{}-{}x{}-pic{}_{}_{}_{}.rgba", platform, bezel,
                        mode.as_str(), panel.0, panel.1,
                        pic[0].round(), pic[1].round(), pic[2].round(), pic[3].round());
                    std::fs::write(name, rgba).unwrap();
                }
            }
        }
    }

    #[test]
    fn the_screen_size_row_wraps_round() {
        use VideoMode::*;
        assert_eq!(Stretch.cycle_on(false, true), Actual);
        assert_eq!(Actual.cycle_on(false, false), Stretch);
        assert_eq!(Actual.cycle_on(false, true), Aspect);
        assert_eq!(Stretch.cycle_on(true, true), Fit);
        assert_eq!(Fit.cycle_on(true, false), Stretch);
        // The hotkeys still stop at the ends.
        assert_eq!(Stretch.bigger_on(false), Stretch);
    }
}
