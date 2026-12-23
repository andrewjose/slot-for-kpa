use slot_store::gb::Class;
use slot_store::{Cart, Outline, Platform};

use crate::art;
use crate::bitmaps::{self, Mould, BOARD_H, BOARD_W};
use crate::home::{self, home_mould_of, HomeMould};
use crate::density::{self, px};
// The KONKR core-picker still uses its own BOARD_W/H, which differ from the
// official v1.7 visual bitmap 360x212. Cart layers use the bitmap dimensions.
use crate::shell::{shell_for, Finish, Shell};
use crate::silhouette::{cart_mask, dense_mask, gb_cart_mask, GbShell};
use crate::text;

pub const CART_W: u32 = 360;
pub const CART_H: u32 = (CART_W * SEATED_H + SEATED_W / 2) / SEATED_W;

pub const GB_CART_W: u32 = 312;

pub const GB_CART_H: u32 = (GB_CART_W * GB_SEATED_H + SEATED_W / 2) / SEATED_W;

/// The GBA cart's label box, as drawn in `assets/gba_neutral.png`: x 48..312, y 50..186
/// of 360x212.
pub const fn label_panel(w: u32, h: u32) -> (u32, u32, u32, u32) {
    (
        (w * 133 + 500) / 1000,
        (h * 236 + 500) / 1000,
        (w * 867 + 500) / 1000,
        (h * 877 + 500) / 1000,
    )
}

pub const LABEL_X: u32 = label_panel(CART_W, CART_H).0;
pub const LABEL_Y: u32 = label_panel(CART_W, CART_H).1;
pub const LABEL_W: u32 = label_panel(CART_W, CART_H).2 - LABEL_X;
pub const LABEL_H: u32 = label_panel(CART_W, CART_H).3 - LABEL_Y;

pub const fn gb_label_panel(w: u32, h: u32) -> (u32, u32, u32, u32) {
    (
        (w * 147 + 500) / 1000,
        (h * 291 + 500) / 1000,
        (w * 854 + 500) / 1000,
        (h * 868 + 500) / 1000,
    )
}

pub const GB_LABEL_X: u32 = gb_label_panel(GB_CART_W, GB_CART_H).0;
pub const GB_LABEL_Y: u32 = gb_label_panel(GB_CART_W, GB_CART_H).1;
pub const GB_LABEL_W: u32 = gb_label_panel(GB_CART_W, GB_CART_H).2 - GB_LABEL_X;
pub const GB_LABEL_H: u32 = gb_label_panel(GB_CART_W, GB_CART_H).3 - GB_LABEL_Y;

/// The Game Boy Color pak's label box: exactly the flat label well drawn in
/// `assets/gbc_neutral.png`, x 45..267, y 110..308 of 312x337. It is the same 223x199
/// well as the Game Boy's (x 44..266, y 95..293), 1px right and 15px lower.
pub const GBC_LABEL_X: u32 = 45;
pub const GBC_LABEL_Y: u32 = 110;
pub const GBC_LABEL_W: u32 = 223;
pub const GBC_LABEL_H: u32 = 199;

const PAD: u32 = 10;
const MAX_LINES: usize = 3;
const MIN_PX: f32 = 10.0;

pub struct CartFace {
    pub rgba: Vec<u8>,
    pub w: u32,
    pub h: u32,
}

struct Spec {
    w: u32,
    h: u32,
    label: (u32, u32, u32, u32),
    mask: &'static [u8],
    mould: Mould,
    body: Body,
}

/// A cart's shape: the GBA cart, a Game Boy pak, or one of the NES, Super
/// Nintendo and Mega Drive moulds.
#[derive(Copy, Clone, PartialEq, Eq, Hash, Debug)]
pub enum Body {
    Gba,
    Gb(GbShell),
    Home(HomeMould),
}

pub fn gb_shell_of(cart: &Cart) -> Option<GbShell> {
    match cart.platform {
        Platform::Gba | Platform::Nes | Platform::Snes | Platform::Md | Platform::Psx
        | Platform::Tgcd | Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::NeoGeo | Platform::Fds
        | Platform::Saturn | Platform::Dreamcast | Platform::Ngp | Platform::Ws => None,
        Platform::Gb | Platform::Gbc => Some(match cart.shell.map(|c| c.outline) {
            Some(Outline::Notched) => GbShell::Notched,
            Some(Outline::Rounded) => GbShell::Rounded,
            _ => match slot_store::gb::class(&cart.rom) {
                Class::ColourOnly => GbShell::Rounded,
                Class::Original | Class::DualMode => GbShell::Notched,
            },
        }),
    }
}

pub fn body_of(cart: &Cart) -> Body {
    if let Some(m) = home_mould_of(cart) {
        return Body::Home(m);
    }
    match gb_shell_of(cart) {
        None => Body::Gba,
        Some(shell) => Body::Gb(shell),
    }
}

/// The shape a system's carts take when nothing picks another.
pub fn platform_body(platform: Platform) -> Body {
    match platform {
        Platform::Gba => Body::Gba,
        Platform::Gb | Platform::Gbc => Body::Gb(GbShell::Notched),
        Platform::Nes | Platform::Snes | Platform::Md | Platform::Psx | Platform::Tgcd | Platform::Psp
        | Platform::N64 | Platform::Ps2 | Platform::NeoGeo | Platform::Fds | Platform::Saturn | Platform::Dreamcast
        | Platform::Ngp | Platform::Ws => {
            Body::Home(HomeMould::default_for(platform).unwrap_or(HomeMould::Nes))
        }
    }
}

fn shape_of(cart: &Cart) -> Body {
    body_of(cart)
}

fn spec(shape: Body) -> Spec {
    match shape {
        Body::Home(m) => {
            let (w, h) = m.size();
            Spec { w, h, label: m.art().label, mask: home::mask(m), mould: Mould::Home(m), body: shape }
        }
        Body::Gba => Spec {
            w: CART_W,
            h: CART_H,
            label: (LABEL_X, LABEL_Y, LABEL_W, LABEL_H),
            mask: cart_mask(),
            mould: Mould::Gba,
            body: shape,
        },
        Body::Gb(shell) => Spec {
            w: GB_CART_W,
            h: GB_CART_H,
            label: match shell {
                GbShell::Notched => (GB_LABEL_X, GB_LABEL_Y, GB_LABEL_W, GB_LABEL_H),
                GbShell::Rounded => (GBC_LABEL_X, GBC_LABEL_Y, GBC_LABEL_W, GBC_LABEL_H),
            },
            mask: gb_cart_mask(shell),
            mould: match shell {
                GbShell::Notched => Mould::Notched,
                GbShell::Rounded => Mould::Rounded,
            },
            body: shape,
        },
    }
}

pub const SEATED_W: u32 = 240;
const SEATED_H: u32 = 141;
const GB_SEATED_H: u32 = 259;

pub fn seated_box(platform: Platform) -> (u32, u32) {
    body_seated_box(platform_body(platform))
}

/// The cart's size once it sits in the slot.
pub fn body_seated_box(body: Body) -> (u32, u32) {
    match body {
        Body::Gba => (SEATED_W, SEATED_H),
        Body::Gb(_) => (SEATED_W, GB_SEATED_H),
        Body::Home(m) => {
            // Super Nintendo and Mega Drive carts stay 20% bigger in the
            // slot too, whose recess is drawn to fit them.
            let (w, h) = m.size();
            let sw = (SEATED_W as f32 * seat_grow(body)).round() as u32;
            (sw, (sw * h + w / 2) / w)
        }
    }
}

pub fn cart_box(platform: Platform) -> (u32, u32) {
    body_box(platform_body(platform))
}

pub fn body_box(body: Body) -> (u32, u32) {
    let s = spec(body);
    (s.w, s.h)
}

/// This cart's own size: a home console cart's follows its mould.
pub fn cart_box_for(cart: &Cart) -> (u32, u32) {
    body_box(body_of(cart))
}

/// How much larger than its own box a cart is shown on the shelf and as it
/// travels to the slot: Super Nintendo and Mega Drive carts are drawn 20%
/// bigger (Siham 2026-11-02), every other cart at its own size.
/// EA's tall Mega Drive carts are drawn 20% smaller than that (Siham
/// 2026-11-04): at full size they ran off the top of the screen.
pub fn shelf_grow(body: Body) -> f32 {
    match body {
        Body::Home(HomeMould::MegaDriveEa) => 1.2 * 0.8,
        _ => seat_grow(body),
    }
}

/// A jewel case's height (276 at 1.2x) over the UMD case's (540).
const UMD_GROW: f32 = 1.2 * 276.0 / 540.0;

/// A jewel case's height (276 at 1.2x) over the DVD case's (439).
const DVD_GROW: f32 = 1.2 * 276.0 / 439.0;

/// A jewel case's height (276 at 1.2x) over the Saturn case's (468), the
/// Japanese N64 box's (425) and the Dreamcast case's (308, the thin white case).
const SATURN_GROW: f32 = 1.2 * 276.0 / 468.0;
const BOXJP_GROW: f32 = 1.2 * 276.0 / 425.0;
const DREAMCAST_GROW: f32 = 1.2 * 276.0 / 308.0;

/// A bare disc (312 x 312) stands as tall as a jewel case (276 at 1.2x) on the
/// shelf and in the slot, so a shelf that mixes discs and cases stays level.
const DISC_GROW: f32 = 1.2 * 276.0 / 312.0;

/// How much larger a cart is drawn once seated: SNES and Mega Drive carts,
/// EA's included, fill their slot's recess, which is drawn to fit them.
fn seat_grow(body: Body) -> f32 {
    match body {
        // The tall UMD case stands as tall as a jewel case, on the shelf
        // and in the slot.
        Body::Home(HomeMould::Umd) => UMD_GROW,
        // And the DVD case.
        Body::Home(HomeMould::Dvd) => DVD_GROW,
        Body::Home(HomeMould::BoxJp) => BOXJP_GROW,
        Body::Home(HomeMould::Saturn) => SATURN_GROW,
        Body::Home(HomeMould::Dreamcast) => DREAMCAST_GROW,
        Body::Home(HomeMould::Disc) => DISC_GROW,
        Body::Home(m) if m.system() != home::HomeSystem::Nes => 1.2,
        _ => 1.0,
    }
}

/// A cart's box as the shelf shows it, in the same units as `body_box`.
pub fn shelf_box(body: Body) -> (f32, f32) {
    let (w, h) = body_box(body);
    let k = shelf_grow(body);
    (w as f32 * k, h as f32 * k)
}

pub fn shelf_box_for(cart: &Cart) -> (f32, f32) {
    shelf_box(body_of(cart))
}

pub fn seated_box_for(cart: &Cart) -> (u32, u32) {
    body_seated_box(body_of(cart))
}

pub fn cart_shadow() -> CartFace {
    shadow(spec(Body::Gba))
}

pub fn gb_cart_shadow(shell: GbShell) -> CartFace {
    shadow(spec(Body::Gb(shell)))
}

pub fn home_cart_shadow(m: HomeMould) -> CartFace {
    shadow(spec(Body::Home(m)))
}

fn shadow(s: Spec) -> CartFace {
    let mut rgba = Vec::with_capacity((px(s.w) * px(s.h) * 4) as usize);
    for cover in mask_of(&s).iter() {
        rgba.extend_from_slice(&[0, 0, 0, *cover]);
    }
    CartFace { rgba, w: s.w, h: s.h }
}

/// The outline at the current density.
fn mask_of(s: &Spec) -> std::borrow::Cow<'static, [u8]> {
    if density::is_dense() {
        std::borrow::Cow::Owned(match s.body {
            Body::Home(m) => home::dense_mask(m).to_vec(),
            Body::Gb(shell) => dense_mask(Some(shell)).to_vec(),
            Body::Gba => dense_mask(None).to_vec(),
        })
    } else {
        std::borrow::Cow::Borrowed(s.mask)
    }
}

/// The cart's own label, at its well's size in texels. A label borrowed
/// from another game (Android's guess for a hack: a `.title` marker beside
/// the label file) carries the cart's own file name along its bottom, so
/// a shelf of one game's hacks still tells them apart. So does the folder
/// of one of two carts with the same name, whatever its label.
fn label_art(cart: &Cart, w: u32, h: u32) -> Option<Vec<u8>> {
    let path = cart.label.as_deref()?;
    let mut art = plain_label_art(cart, w, h)?;
    if borrowed_label(path) {
        title_band(&mut art, w, h, &name_band_text(cart));
    } else if let Some(folder) = &cart.copy_folder {
        title_band(&mut art, w, h, folder);
    }
    Some(art)
}

/// The cart's label file at its well's size in texels, without the name band.
fn plain_label_art(cart: &Cart, w: u32, h: u32) -> Option<Vec<u8>> {
    let path = cart.label.as_deref()?;
    // A cart or disc scan 3.0.12 saved for a box-art system is not drawn.
    if home::stale_media_label(cart.platform, Some(path)) {
        return None;
    }
    match body_of(cart) {
        Body::Home(HomeMould::Disc) => art::fit_label(path, w, h).map(|mut rgba| {
            mask_disc_face(&mut rgba, w, h);
            rgba
        }),
        Body::Home(m) => {
            let (src, sw, sh) = art::decode(path)?;
            fit_home_label(cart, m, &src, sw, sh, w, h)
        }
        _ => art::cover(path, w, h),
    }
}

/// A home mould's label at its well's texels. The Saturn cases (the tall
/// US one and the square Japanese one) are sold with scans of every shape
/// (a full box with its back, a square cover in the tall case, a tall one
/// in the square case): one off the well's shape by more than 8% is shown
/// whole, letterboxed on the case's own colour, instead of squeezed and
/// cut; the rest, and every other system, keep the front-cover fit.
fn fit_home_label(cart: &Cart, m: HomeMould, src: &[u8], sw: u32, sh: u32, w: u32, h: u32) -> Option<Vec<u8>> {
    if matches!(m, HomeMould::Saturn | HomeMould::BoxSq) && art::off_shape(sw, sh, w, h) {
        return art::fit_label_contain_rgba(src, sw, sh, w, h, shell_for(cart).colour);
    }
    // A Neo Geo Pocket or WonderSwan label that is a box art, title screen
    // or snap (what Android saves for them from libretro-thumbnails) is
    // shown whole on the cart's plastic instead of dropped, which left
    // every such cart bare (Andrew, 2026-12-20).
    if !label_fits(m, sw, sh) {
        return art::fit_label_contain_rgba(src, sw, sh, w, h, shell_for(cart).colour);
    }
    art::fit_label_rgba(src, sw, sh, w, h)
}

/// Whether a label picture has its well's shape near enough to be cut to
/// it: a Neo Geo Pocket or WonderSwan cart (whose wells are wide strips)
/// shows a box or portrait scan whole instead (fit_home_label). Every older
/// mould fits any picture, as before.
fn label_fits(m: HomeMould, sw: u32, sh: u32) -> bool {
    if m.index() < HomeMould::NeoGeoPocket.index() || sw == 0 || sh == 0 {
        return true;
    }
    let (_, _, lw, lh) = m.art().label;
    let ratio = (sw as f32 / sh as f32) / (lw as f32 / lh as f32);
    (1.0 / 1.6..=1.6).contains(&ratio)
}

/// Cart Studio: the cart's label file at its well's texels, without the
/// name band (the editor draws it, or not, as its File name row says).
pub fn label_file_art(cart: &Cart) -> Option<Vec<u8>> {
    let (w, h) = label_size(cart);
    plain_label_art(cart, px(w), px(h))
}

/// Cart Studio: the name band on a label at the cart's well size.
pub fn label_name_band(cart: &Cart, rgba: &mut [u8]) {
    let (w, h) = label_size(cart);
    title_band(rgba, px(w), px(h), &name_band_text(cart));
}

/// The file name, after the folder where that is what tells two carts apart
/// (first: the band cuts a long name).
fn name_band_text(cart: &Cart) -> String {
    let name = band_text(cart.display());
    match &cart.copy_folder {
        Some(folder) => format!("{folder}: {name}"),
        None => name,
    }
}

/// The words of a name band: the file name without its plain dump tags
/// (region, Rev, a lone version, Disc N, "!"). A hack's name is long and the
/// band keeps two lines, so "Ghosts'n Goblins (USA) [Fair Knight NES v0.5.3]"
/// and "... v0.5.3 Classic]" were cut at the same place and looked alike
/// (Andrew, 2026-11-30). Tags that say which hack or variant it is stay.
pub fn band_text(stem: &str) -> String {
    let mut out = String::with_capacity(stem.len());
    let mut tag = String::new();
    let mut depth = 0u32;
    let mut open = '(';
    for ch in stem.chars() {
        match ch {
            '(' | '[' => {
                if depth == 0 {
                    tag.clear();
                    open = ch;
                } else {
                    tag.push(ch);
                }
                depth += 1;
            }
            ')' | ']' if depth > 0 => {
                depth -= 1;
                if depth == 0 {
                    if !plain_dump_tag(&tag) {
                        let close = if open == '(' { ')' } else { ']' };
                        out.push(open);
                        out.push_str(tag.trim());
                        out.push(close);
                    }
                } else {
                    tag.push(ch);
                }
            }
            _ if depth > 0 => tag.push(ch),
            _ => out.push(ch),
        }
    }
    let words: Vec<&str> = out.split_whitespace().collect();
    if words.is_empty() { stem.to_string() } else { words.join(" ") }
}

/// A tag every dump set uses, which says nothing about a hack or variant.
fn plain_dump_tag(tag: &str) -> bool {
    const REGIONS: [&str; 33] = [
        "usa", "japan", "europe", "world", "asia", "korea", "australia", "brazil", "canada",
        "china", "france", "germany", "italy", "spain", "netherlands", "sweden", "taiwan",
        "hong kong", "uk", "russia", "scandinavia", "latin america", "en", "ja", "fr", "de",
        "es", "it", "nl", "pt", "sv", "u", "j",
    ];
    let t = tag.trim().to_lowercase();
    if t.is_empty() || t == "!" {
        return true;
    }
    if t.split(',').all(|part| REGIONS.contains(&part.trim())) {
        return true;
    }
    let rest = |prefix: &str| t.strip_prefix(prefix).map(|r| r.trim().to_string());
    if let Some(r) = rest("rev") {
        return !r.is_empty() && r.chars().all(|c| c.is_ascii_alphanumeric() || c == '.');
    }
    if let Some(r) = rest("disc") {
        return !r.is_empty() && r.chars().all(|c| c.is_ascii_digit() || c == ' ' || "of".contains(c));
    }
    // "v1.2" alone: a dump's version, not a hack's name.
    t.strip_prefix('v').is_some_and(|r| {
        r.chars().next().is_some_and(|c| c.is_ascii_digit())
            && r.chars().all(|c| c.is_ascii_digit() || c == '.')
    })
}

/// A label file Android chose for another game than the cart's own.
pub fn borrowed_label(label: &std::path::Path) -> bool {
    label.with_extension("title").is_file()
}

/// The file name in light ink on a dark band across the bottom of a label
/// (`w` x `h` texels), at most two lines.
pub fn title_band(rgba: &mut [u8], w: u32, h: u32, title: &str) {
    if rgba.len() < (w * h * 4) as usize || w == 0 || h < 8 {
        return;
    }
    let k = density::scale();
    let band_h = ((h as f32) * 0.30).round().max(1.0) as u32;
    let y0 = h - band_h;
    let start = (y0 * w * 4) as usize;
    let end = (h * w * 4) as usize;
    let band = &mut rgba[start..end];
    for p in band.chunks_exact_mut(4) {
        for c in 0..3 {
            p[c] = ((u32::from(p[c]) * 64 + 127) / 255) as u8;
        }
        p[3] = 255;
    }
    let Some(font) = text::label_font() else { return };
    let (lw, lh) = (w as f32 / k, band_h as f32 / k);
    let pad = (lh * 0.12).max(2.0);
    let layout = text::fit_box(font, title, lw - 2.0 * pad, lh - 2.0 * pad, 2,
        (lh - 2.0 * pad) / 2.0, (MIN_PX * 0.8).min((lh - 2.0 * pad) / 2.0));
    text::draw_centred(band, w, band_h, &density::scaled(&layout), [0xf4, 0xf1, 0xea]);
}

/// Cart Studio: a label picture of any size (straight RGBA) fitted to this
/// cart's well as the shelf fits a label file, at the well's texels.
pub fn label_art_from_rgba(cart: &Cart, src: &[u8], sw: u32, sh: u32) -> Option<Vec<u8>> {
    let (lw, lh) = label_size(cart);
    let (w, h) = (px(lw), px(lh));
    if src.len() < (sw * sh * 4) as usize {
        return None;
    }
    match body_of(cart) {
        // A disc scan (or any square-ish picture) is cut to the disc's circle
        // with the hub hole out, so it fits however it was trimmed.
        Body::Home(HomeMould::Disc) => art::fit_label_rgba(src, sw, sh, w, h).map(|mut rgba| {
            mask_disc_face(&mut rgba, w, h);
            rgba
        }),
        Body::Home(m) => fit_home_label(cart, m, src, sw, sh, w, h),
        _ => art::cover_rgba(src, sw, sh, w, h),
    }
}

/// The printed face of a disc, `w` x `h` texels, as coverage: 255 inside the
/// circle that touches the well's edges, 0 outside it and in the hub hole
/// (`DISC_HUB_HOLE` of the radius), a texel of antialiasing at both edges.
pub fn disc_face_mask(w: u32, h: u32) -> Vec<u8> {
    let (cx, cy) = (w as f32 / 2.0, h as f32 / 2.0);
    let outer = w.min(h) as f32 / 2.0;
    let hole = outer * home::DISC_HUB_HOLE;
    let mut out = Vec::with_capacity((w * h) as usize);
    for y in 0..h {
        for x in 0..w {
            let d = ((x as f32 + 0.5 - cx).powi(2) + (y as f32 + 0.5 - cy).powi(2)).sqrt();
            let inside = (outer - d + 0.5).clamp(0.0, 1.0);
            let beyond_hole = (d - hole + 0.5).clamp(0.0, 1.0);
            out.push((inside * beyond_hole * 255.0).round() as u8);
        }
    }
    out
}

/// Cuts a label (`w` x `h` straight RGBA) to the disc's face. Never adds
/// coverage, so it can be applied twice.
pub fn mask_disc_face(rgba: &mut [u8], w: u32, h: u32) {
    if rgba.len() < (w * h * 4) as usize {
        return;
    }
    for (px, cover) in rgba.chunks_exact_mut(4).zip(disc_face_mask(w, h)) {
        px[3] = px[3].min(cover);
    }
}

/// Cart Studio: slot.'s own text label for this cart, at the well's texels.
pub fn generated_label_art(cart: &Cart) -> (Vec<u8>, u32, u32) {
    let s = spec(shape_of(cart));
    let (_, _, lw, lh) = s.label;
    (generated_label(&s, &label_text(cart)), px(lw), px(lh))
}

/// Cart Studio's Logo Only label for this cart: the logo on the ground whose
/// deep corner is `deep` (the pale one follows), at the well's texels.
pub fn logo_label_art(cart: &Cart, logo: &[u8], w: u32, h: u32, deep: [u8; 3], pale: [u8; 3]) -> (Vec<u8>, u32, u32) {
    let (lw, lh) = label_size(cart);
    let (tw, th) = (px(lw), px(lh));
    (crate::logo_label::compose(logo, w, h, tw, th, deep, pale), tw, th)
}

pub fn cart_face(cart: &Cart) -> CartFace {
    let (lw, lh) = label_size(cart);
    let art = label_art(cart, px(lw), px(lh));
    cart_face_with(cart, art)
}

pub fn is_clear(cart: &Cart) -> bool {
    see_through(shell_for(cart).finish, matches!(body_of(cart), Body::Home(_)))
}

/// A glitter GB/GBA shell is clear plastic with flecks; a home cart's (the
/// gold Zelda) is opaque.
fn see_through(finish: Finish, home: bool) -> bool {
    matches!(finish, Finish::Translucent | Finish::ClearGlitter) || (finish == Finish::Glitter && !home)
}

/// The back plastic at 80% opacity. A GBA cart uses `gba_interior.png` with
/// the game's colour blended onto it by the same overlay as the shells; a pak
/// gets its drawn back shell, the same one the core picker opens onto.
pub fn cart_interior(cart: &Cart) -> CartFace {
    if let Body::Home(_) = body_of(cart) {
        return crate::board::home_shell_face(cart, CLEAR_ALPHA);
    }
    if gb_shell_of(cart).is_some() {
        return crate::board::pak_shell_face(cart, CLEAR_ALPHA);
    }
    let colour = shell_for(cart).colour;
    let mut rgba = bitmaps::dense_gba_interior().to_vec();
    for px in rgba.chunks_exact_mut(4) {
        if px[3] == 0 {
            continue;
        }
        for c in 0..3 {
            px[c] = overlay(px[c], colour[c]);
        }
        px[3] = ((u32::from(px[3]) * u32::from(CLEAR_ALPHA) + 127) / 255) as u8;
    }
    CartFace { rgba, w: BOARD_W, h: BOARD_H }
}

/// The board a clear cart's plastic is drawn over, between the back and front
/// shells: the same drawn board the core picker opens onto, so a clear cart
/// shows on the shelf what it shows when it opens.
pub fn cart_backing(cart: &Cart) -> CartFace {
    if let Body::Home(_) = body_of(cart) {
        return crate::board::home_shelf_board(cart);
    }
    match gb_shell_of(cart) {
        Some(_) => crate::board::pak_shelf_board(cart),
        None => crate::board::gba_shelf_board(cart),
    }
}

/// Cut a face drawn at a pak's size to that pak's outline.
pub(crate) fn cut_to_shell(face: &mut CartFace, shell: GbShell) {
    cut_to_body(face, Body::Gb(shell));
}

/// Cut a face drawn at a cart's size to that cart's outline.
pub(crate) fn cut_to_body(face: &mut CartFace, body: Body) {
    let s = spec(body);
    for (px, cover) in face.rgba.chunks_exact_mut(4).zip(mask_of(&s).iter()) {
        px[3] = ((px[3] as u32 * *cover as u32 + 127) / 255) as u8;
    }
}

/// The label well on the cart's face, in its logical pixels: x, y, w, h.
pub fn label_rect(cart: &Cart) -> (u32, u32, u32, u32) {
    spec(shape_of(cart)).label
}

/// Logical label size; artwork for `cart_face_with` is `px()` of it.
pub fn label_size(cart: &Cart) -> (u32, u32) {
    let (_, _, lw, lh) = spec(shape_of(cart)).label;
    (lw, lh)
}

/// Android bridge: compose the *upstream v1.7* authentic cartridge layers once
/// on the label-render worker, never per GL frame. The upstream native frontend
/// renders interior -> circuit board -> plastic as separate textures; the Android
/// worker precomposes those layers so its existing bounded 42-texture shelf
/// keeps its memory and performance behavior while matching the visible face.
/// Separate animated board/chrome layering remains part of the U1 follow-up.
pub fn cart_face_with_material(cart: &Cart, art: Option<Vec<u8>>) -> CartFace {
    let artwork = art.or_else(|| {
        let (w, h) = label_size(cart);
        label_art(cart, px(w), px(h))
    });
    let plastic = cart_face_with(cart, artwork);
    if !is_clear(cart) {
        return plastic;
    }
    let backing = cart_backing(cart);
    let interior = cart_interior(cart);
    assert_eq!((plastic.w, plastic.h), (backing.w, backing.h));
    assert_eq!((plastic.w, plastic.h), (interior.w, interior.h));
    let mut pixels = vec![0u8; plastic.rgba.len()];
    blend_over(&mut pixels, &interior.rgba);
    blend_over(&mut pixels, &backing.rgba);
    blend_over(&mut pixels, &plastic.rgba);
    CartFace { rgba: pixels, w: plastic.w, h: plastic.h }
}

/// Straight-alpha source-over. Channel math uses integers and is independent
/// of the caller's wallpaper or GL driver; transparent plastic stays transparent.
fn blend_over(dst: &mut [u8], src: &[u8]) {
    assert_eq!(dst.len(), src.len());
    for (back, top) in dst.chunks_exact_mut(4).zip(src.chunks_exact(4)) {
        let a = u32::from(top[3]);
        if a == 0 { continue; }
        let da = u32::from(back[3]);
        let out_a = a * 255 + da * (255 - a);
        if out_a == 0 { continue; }
        for c in 0..3 {
            let n = u32::from(top[c]) * a * 255
                + u32::from(back[c]) * da * (255 - a);
            back[c] = ((n + out_a / 2) / out_a).min(255) as u8;
        }
        back[3] = ((out_a + 127) / 255) as u8;
    }
}

pub fn cart_face_with(cart: &Cart, art: Option<Vec<u8>>) -> CartFace {
    let s = spec(shape_of(cart));
    let mut face = shell_face(&s, &shell_for(cart));
    let mut label = match art {
        Some(rgba) => rgba,
        None => generated_label(&s, &label_text(cart)),
    };
    let disc = s.body == Body::Home(HomeMould::Disc);
    if disc {
        // Whatever the label is (a scan, the generated one, a name band), only
        // the round face shows.
        let (_, _, lw, lh) = s.label;
        mask_disc_face(&mut label, px(lw), px(lh));
    }
    paste_label(&s, &mut face, &label);
    // The well's edge shading is for a rectangular well, not a disc's face.
    if matches!(s.body, Body::Home(_)) && !disc {
        shade_label_well(&s, &mut face);
    }
    clip_to_silhouette(&s, &mut face);
    face
}

/// A home cart's label sits in a well: the well's top and left edges shade
/// it, as on the support-2D captures.
fn shade_label_well(s: &Spec, face: &mut CartFace) {
    let (lx, ly, lw, lh) = s.label;
    let k = density::scale();
    let (x0, y0, x1, y1) = (px(lx), px(ly), px(lx + lw), px(ly + lh));
    let fw = px(s.w);
    for y in y0..y1.min(px(s.h)) {
        for x in x0..x1.min(fw) {
            let d = ((x - x0).min(y - y0) as f32) / k;
            let shade = 0.28 * (1.0 - d / 6.0).max(0.0);
            if shade <= 0.0 {
                continue;
            }
            let i = ((y * fw + x) * 4) as usize;
            for c in 0..3 {
                face.rgba[i + c] = (face.rgba[i + c] as f32 * (1.0 - shade)).round() as u8;
            }
        }
    }
}

fn clip_to_silhouette(s: &Spec, face: &mut CartFace) {
    for (px, cover) in face.rgba.chunks_exact_mut(4).zip(mask_of(s).iter()) {
        px[3] = ((px[3] as u32 * *cover as u32 + 127) / 255) as u8;
    }
}

pub fn label_colour(title: &str) -> [u8; 3] {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in title.as_bytes() {
        h ^= *b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hsv_to_rgb((h % 360) as f32, 0.52, 0.74)
}

pub fn label_text(cart: &Cart) -> String {
    let name = clean_label(cart.display());
    match &cart.copy_folder {
        Some(folder) => format!("{name} ({folder})"),
        None => name,
    }
}

pub fn clean_label(stem: &str) -> String {
    let mut bare = String::with_capacity(stem.len());
    let mut depth = 0u32;
    for ch in stem.chars() {
        match ch {
            '(' | '[' => depth += 1,
            ')' | ']' => depth = depth.saturating_sub(1),
            _ if depth == 0 => bare.push(ch),
            _ => {}
        }
    }

    let mut out = String::with_capacity(bare.len());
    for word in bare.split_whitespace().filter(|w| *w != "-") {
        if !out.is_empty() {
            out.push(' ');
        }
        out.push_str(word);
    }
    if out.is_empty() {
        stem.to_string()
    } else {
        out
    }
}

pub fn label_tags(stem: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut depth = 0u32;
    let mut cur = String::new();
    for ch in stem.chars() {
        match ch {
            '(' | '[' => {
                depth += 1;
                if depth == 1 {
                    cur.clear();
                    continue;
                }
            }
            ')' | ']' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    let t = cur.trim();
                    if !t.is_empty() {
                        out.push(t.to_string());
                    }
                    continue;
                }
            }
            _ => {}
        }
        if depth >= 1 {
            cur.push(ch);
        }
    }
    out
}

/// How much of a clear shell is opaque: 80%.
const CLEAR_ALPHA: u8 = 204;

/// The neutral shell's flat plastic: 50% grey, the level that leaves the game's colour as it is.
const NEUTRAL: u8 = 128;

/// Photoshop's Overlay blend of one channel: the neutral shell is the base layer and the game's
/// colour the blend layer. A base of 50% grey gives the colour exactly, a darker base darkens it
/// toward black and a lighter base lightens it toward white, so the shell's highlights, shadows
/// and embossed console name all follow whatever colour the game sets.
fn overlay(base: u8, colour: u8) -> u8 {
    let (base, colour) = (i32::from(base), i32::from(colour));
    let out = if base >= i32::from(NEUTRAL) {
        colour + ((255 - colour) * (base - i32::from(NEUTRAL)) + 63) / 127
    } else {
        colour - (colour * (i32::from(NEUTRAL) - base) + 64) / i32::from(NEUTRAL)
    };
    out.clamp(0, 255) as u8
}

/// The shell in the game's colour at panel density, filtered from its master
/// (`bitmaps::dense_shell`) before the colour goes on, so a 3x master stays
/// sharp on every screen.
fn shell_face(s: &Spec, shell: &Shell) -> CartFace {
    let clear = see_through(shell.finish, matches!(s.mould, Mould::Home(_)));
    let src = bitmaps::dense_shell(s.mould, clear);
    let (tw, th) = (px(s.w), px(s.h));
    assert_eq!(src.len(), (tw * th * 4) as usize, "shell bitmap is not {}x{}", tw, th);
    let mut rgba = src.to_vec();
    // The neutral asset is blended with the game's colour everywhere but the label box, which
    // stays the grey of the asset. A clear shell is its own asset with real transparency: what the
    // compositor drew underneath (the board) shows through and stays put while the shell moves.
    // The label box stays opaque.
    let (lx, ly, lw, lh) = s.label;
    let (lx0, ly0, lx1, ly1) = (px(lx), px(ly), px(lx + lw), px(ly + lh));
    // A disc's well is round and its silhouette already says where the face is:
    // the whole disc takes the colour and its own alpha (the clear ring stays
    // clear), and the art is cut to the circle before it is pasted.
    let round = matches!(s.mould, Mould::Home(HomeMould::Disc));
    // A mould's own clear plastic (3.0.13: the Neo Geo's) instead of the same
    // 80% everywhere.
    let opacity = match s.mould {
        Mould::Home(m) if clear => home::dense_opacity(m),
        _ => None,
    };
    for y in 0..th {
        for x in 0..tw {
            let on_label = !round && (lx0..lx1).contains(&x) && (ly0..ly1).contains(&y);
            let i = ((y * tw + x) * 4) as usize;
            if !on_label {
                for c in 0..3 {
                    rgba[i + c] = overlay(rgba[i + c], shell.colour[c]);
                }
            }
            // The asset's own alpha is kept: its transparent corners and sides hold stray RGB
            // (often white), and only the alpha stops that being drawn.
            let own = u32::from(rgba[i + 3]);
            rgba[i + 3] = if on_label {
                255
            } else if clear {
                let k = opacity.as_ref().map_or(CLEAR_ALPHA, |o| o[(y * tw + x) as usize]);
                ((own * u32::from(k) + 127) / 255) as u8
            } else {
                own as u8
            };
        }
    }
    if let Mould::Home(m) = s.mould {
        if let Some(decal) = home::dense_decal(m) {
            blend_over(&mut rgba, &tinted_decal(m, &decal, shell.colour));
        }
    }
    if shell.finish.has_flecks() {
        // The flecks keep their logical size and place at any density.
        let k = density::scale();
        for y in 0..th {
            for x in 0..tw {
                if !fleck((x as f32 / k) as u32, (y as f32 / k) as u32) {
                    continue;
                }
                let i = ((y * tw + x) * 4) as usize;
                if rgba[i + 3] == 0 {
                    continue;
                }
                let body = [rgba[i], rgba[i + 1], rgba[i + 2]];
                rgba[i..i + 3].copy_from_slice(&lerp(body, [0xff; 3], 100, 255));
                rgba[i + 3] = 255;
            }
        }
    }
    CartFace {
        rgba,
        w: s.w,
        h: s.h,
    }
}

/// The parts of a mould's decal that are its plastic take the cart's colour
/// as the shell does: the WonderSwan's guide tabs beside its contacts (ported
/// from upstream slot.'s 3.0 art; boards, contacts and printing keep their
/// own colours). Other moulds' decals are drawn as they are.
fn tinted_decal(m: HomeMould, decal: &[u8], colour: [u8; 3]) -> std::borrow::Cow<'_, [u8]> {
    if !matches!(m, HomeMould::WonderSwan | HomeMould::WonderSwanColor) {
        return std::borrow::Cow::Borrowed(decal);
    }
    // The tabs were photographed on a white WonderSwan: their white is the
    // body's own plastic, so it lands on the shell's mid grey and never shows
    // as a light residue on dark colours.
    let (grey, at, gain) = (232i32, 134i32, 3i32);
    let mut out = decal.to_vec();
    let width = px(m.size().0);
    let k = density::scale();
    for (n, p) in out.chunks_exact_mut(4).enumerate() {
        if p[3] == 0 {
            continue;
        }
        let x = (n as u32 % width) as f32 / k;
        // Plastic: the tabs at either side (x < 21.5 or > 290.5 logical px).
        if !(x < 21.5 || x > 290.5) {
            continue;
        }
        let l = (i32::from(p[0]) + i32::from(p[1]) + i32::from(p[2])) / 3;
        let base = (at + (l - grey) * gain / 5).clamp(0, 255) as u8;
        for c in 0..3 {
            p[c] = overlay(base, colour[c]);
        }
    }
    std::borrow::Cow::Owned(out)
}

fn fleck(x: u32, y: u32) -> bool {
    let mut h = x.wrapping_mul(0x9e37_79b9) ^ y.wrapping_mul(0x85eb_ca6b);
    h ^= h >> 15;
    h = h.wrapping_mul(0x2c1b_3c6d);
    h ^= h >> 12;
    h.is_multiple_of(100)
}

fn lerp(a: [u8; 3], b: [u8; 3], num: u32, den: u32) -> [u8; 3] {
    let mut out = [0u8; 3];
    for c in 0..3 {
        out[c] = ((a[c] as u32 * (den - num) + b[c] as u32 * num) / den) as u8;
    }
    out
}

fn generated_label(s: &Spec, title: &str) -> Vec<u8> {
    let (_, _, lw, lh) = s.label;
    let bg = label_colour(title);
    let (tw, th) = (px(lw), px(lh));
    let mut rgba = Vec::with_capacity((tw * th * 4) as usize);
    for _ in 0..tw * th {
        rgba.extend_from_slice(&[bg[0], bg[1], bg[2], 255]);
    }

    if let Some(font) = text::label_font() {
        let (max_px, max_h) = match s.mould {
            Mould::Gba => (lh as f32 / (MAX_LINES as f32 * 1.36), f32::INFINITY),
            Mould::Notched | Mould::Rounded | Mould::Home(_) => {
                let room = (lh - 2 * PAD) as f32;
                (room / MAX_LINES as f32, room)
            }
        };
        let layout = text::fit_box(
            font,
            title,
            (lw - 2 * PAD) as f32,
            max_h,
            MAX_LINES,
            max_px,
            MIN_PX,
        );
        text::draw_centred(&mut rgba, tw, th, &density::scaled(&layout), ink(bg));
    }
    rgba
}

fn ink(bg: [u8; 3]) -> [u8; 3] {
    let luma = 0.2126 * bg[0] as f32 + 0.7152 * bg[1] as f32 + 0.0722 * bg[2] as f32;
    if luma > 140.0 {
        [0x1a, 0x18, 0x16]
    } else {
        [0xf4, 0xf1, 0xea]
    }
}

fn paste_label(s: &Spec, face: &mut CartFace, label: &[u8]) {
    let (lx, ly, lw, lh) = s.label;
    let (lx, ly, lw, lh) = (px(lx), px(ly), px(lw), px(lh));
    let (fw, fh) = (px(s.w), px(s.h));
    if label.len() < (lw * lh * 4) as usize {
        return;
    }
    for y in 0..lh.min(fh.saturating_sub(ly)) {
        for x in 0..lw.min(fw.saturating_sub(lx)) {
            let src = ((y * lw + x) * 4) as usize;
            let a = label[src + 3] as u32;
            if a == 0 {
                continue;
            }
            let d = (((y + ly) * fw + x + lx) * 4) as usize;
            for c in 0..3 {
                face.rgba[d + c] =
                    ((label[src + c] as u32 * a + face.rgba[d + c] as u32 * (255 - a) + 127) / 255)
                        as u8;
            }
        }
    }
}

fn hsv_to_rgb(h: f32, s: f32, v: f32) -> [u8; 3] {
    let c = v * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = v - c;
    let (r, g, b) = match (h / 60.0) as u32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    [
        ((r + m) * 255.0).round() as u8,
        ((g + m) * 255.0).round() as u8,
        ((b + m) * 255.0).round() as u8,
    ]
}

#[cfg(test)]
mod dense_tests {
    use super::*;

    /// Every shell is coloured at the panel's own density, from its master.
    #[test]
    fn shells_are_built_at_every_density() {
        let bodies = [Body::Gba, Body::Gb(GbShell::Notched), Body::Gb(GbShell::Rounded)]
            .into_iter()
            .chain(HomeMould::ALL.into_iter().map(Body::Home));
        for body in bodies {
            for k in [1.0, 4.0 / 3.0, 2.25, 3.0] {
                density::with_scale(k, || {
                    let s = spec(body);
                    for finish in [Finish::Solid, Finish::Translucent, Finish::Glitter, Finish::SolidGlitter, Finish::ClearGlitter] {
                        let face = shell_face(&s, &Shell { colour: [200, 40, 40], finish });
                        assert_eq!(face.rgba.len(), (px(s.w) * px(s.h) * 4) as usize, "{body:?} at {k}");
                        assert_eq!(mask_of(&s).len(), (px(s.w) * px(s.h)) as usize, "{body:?} at {k}");
                    }
                });
            }
        }
    }
}

#[cfg(test)]
mod disc_tests {
    use super::*;
    use slot_store::{ShellChoice, ShellFinish};

    fn disc_cart() -> Cart {
        Cart {
            platform: Platform::Saturn,
            stem: "Game (USA)".into(),
            rom: "game.chd".into(),
            label: None,
            title: "Game".into(),
            code: String::new(),
            // A shape Cart Studio picked (Shape = Disc): Saturn shows box art
            // in its case unless the player chooses the disc.
            shell: Some(ShellChoice {
                outline: slot_store::Outline::Disc,
                colour: HomeMould::Disc.art().colour,
                finish: ShellFinish::Solid,
            }),
            battery: false, copy_folder: None,
        }
    }

    #[test]
    fn the_face_mask_is_a_circle_with_a_hub_hole() {
        let n = 300;
        let m = disc_face_mask(n, n);
        let at = |x: u32, y: u32| m[(y * n + x) as usize];
        assert_eq!(at(0, 0), 0, "corner");
        assert_eq!(at(n - 1, n - 1), 0, "corner");
        assert_eq!(at(150, 150), 0, "hub hole");
        assert_eq!(at(150, 150 - 10), 0, "inside the hole radius (19.25)");
        assert_eq!(at(150, 150 - 25), 255, "just outside the hole");
        assert_eq!(at(150, 2), 255, "near the top edge");
        assert_eq!(at(150 + 100, 150), 255);
        // Diagonal: the circle's edge is 106 px out along each axis.
        assert_eq!(at(150 + 110, 150 + 110), 0);
        assert_eq!(at(150 + 100, 150 + 100), 255);
        // Antialiased: some partial coverage at the rim, none far from it.
        assert!(m.iter().any(|a| *a > 0 && *a < 255));
        // Area is close to pi r^2 minus the hole.
        let area: f32 = m.iter().map(|a| *a as f32 / 255.0).sum();
        let want = std::f32::consts::PI * (150.0f32.powi(2) - 19.25f32.powi(2));
        assert!((area - want).abs() / want < 0.01, "{area} vs {want}");
    }

    #[test]
    fn any_square_ish_scan_is_cut_to_the_circle_whatever_it_was_trimmed_to() {
        let cart = disc_cart();
        let (lw, lh) = label_size(&cart);
        assert_eq!((lw, lh), (300, 300));
        let (w, h) = (px(lw), px(lh));
        // A square opaque scan, a slightly wide one and a slightly tall one.
        for (sw, sh) in [(500u32, 500u32), (560, 500), (480, 540)] {
            let src = vec![255u8; (sw * sh * 4) as usize];
            let out = label_art_from_rgba(&cart, &src, sw, sh).expect("fits");
            assert_eq!(out.len(), (w * h * 4) as usize);
            let a = |x: u32, y: u32| out[((y * w + x) * 4 + 3) as usize];
            assert_eq!(a(0, 0), 0, "{sw}x{sh} corner");
            assert_eq!(a(w / 2, h / 2), 0, "{sw}x{sh} hub hole");
            assert_eq!(a(w / 2, h / 2 - h / 4), 255, "{sw}x{sh} face");
        }
        // Applying the mask twice changes nothing.
        let src = vec![255u8; 500 * 500 * 4];
        let once = label_art_from_rgba(&cart, &src, 500, 500).unwrap();
        let mut twice = once.clone();
        mask_disc_face(&mut twice, px(lw), px(lh));
        assert_eq!(once, twice);
    }

    #[test]
    fn a_case_keeps_its_rectangular_box_art_fit() {
        let mut cart = disc_cart();
        cart.shell = None;
        let (lw, lh) = label_size(&cart);
        let src = vec![255u8; 400 * 560 * 4];
        let out = label_art_from_rgba(&cart, &src, 400, 560).unwrap();
        // The DVD case's whole well is opaque: no circle, no hole.
        assert!(out.chunks_exact(4).all(|p| p[3] == 255));
        assert_eq!(out.len(), (px(lw) * px(lh) * 4) as usize);
        assert_eq!(body_of(&cart), Body::Home(HomeMould::Saturn));
    }

    #[test]
    fn the_disc_face_is_round_with_the_art_inside_and_the_hole_and_corners_clear() {
        let mut cart = disc_cart();
        let (lw, lh) = label_size(&cart);
        // Opaque red art over the whole well, as a scan fitted to it.
        let mut art = vec![0u8; (px(lw) * px(lh) * 4) as usize];
        for p in art.chunks_exact_mut(4) {
            p.copy_from_slice(&[220, 20, 20, 255]);
        }
        let face = cart_face_with(&cart, Some(art.clone()));
        assert_eq!((face.w, face.h), (312, 312));
        let w = px(312);
        let px_at = |x: u32, y: u32| {
            let i = ((y * w + x) * 4) as usize;
            [face.rgba[i], face.rgba[i + 1], face.rgba[i + 2], face.rgba[i + 3]]
        };
        let c = w / 2;
        assert_eq!(px_at(0, 0)[3], 0, "corner");
        assert_eq!(px_at(c, c)[3], 0, "hub hole");
        let on_face = px_at(c, c - w / 4);
        assert_eq!(on_face, [220, 20, 20, 255], "the art shows on the face");
        // The rim is the silver plastic, not the art.
        let rim = px_at(c, px(3));
        assert!(rim[3] == 255 && rim[0] != 220, "{rim:?}");
        // Even art that fills a square (not pre-masked) is cut by the face itself.
        assert_eq!(px_at(px(10), px(10))[3], 0, "outside the circle at the top-left");
        // The generated label of a game with no scan is round too.
        let generated = cart_face_with(&cart, None);
        let gi = ((c * w + px(20)) * 4 + 3) as usize;
        assert_eq!(generated.rgba[(px(10) * w + px(10)) as usize * 4 + 3], 0);
        assert!(generated.rgba[gi] > 0);
        // A user's colour is blended onto the rim and the plastic of the disc.
        cart.shell = Some(ShellChoice { outline: slot_store::Outline::Disc, colour: [20, 20, 220], finish: ShellFinish::Solid });
        let blue = cart_face_with(&cart, Some(art));
        let rim = blue.rgba[((px(3) * w + c) * 4) as usize..][..3].to_vec();
        assert!(rim[2] > rim[0], "{rim:?}");
    }

    #[test]
    fn a_disc_hits_only_where_it_is() {
        // The outline's mask is the circle: the corners miss.
        let m = home::mask(HomeMould::Disc);
        assert_eq!(m[0], 0);
        assert!(m.iter().filter(|a| **a == 255).count() > 60_000);
    }
}

#[cfg(test)]
mod saturn_whole_box_tests {
    use super::*;

    #[test]
    fn a_copy_says_its_folder_on_its_label_and_over_its_art() {
        let mut a = cart(Platform::Gba, "Game (USA)");
        assert_eq!(label_text(&a), "Game");
        a.copy_folder = Some("Hacks".into());
        assert_eq!(label_text(&a), "Game (Hacks)");
        assert_eq!(name_band_text(&a), "Hacks: Game");
        // The band is drawn over a picture of its own, without the borrowed mark.
        let dir = std::env::temp_dir().join(format!("slot-copy-band-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("label.png");
        let white = vec![255u8; 64 * 64 * 4];
        let mut png = png::Encoder::new(std::fs::File::create(&path).unwrap(), 64, 64);
        png.set_color(png::ColorType::Rgba);
        png.set_depth(png::BitDepth::Eight);
        png.write_header().unwrap().write_image_data(&white).unwrap();
        a.label = Some(path);
        let (w, h) = label_size(&a);
        let (w, h) = (px(w), px(h));
        let bottom = |cart: &Cart| label_art(cart, w, h).unwrap()[((h * w - w / 2 - w) * 4) as usize];
        assert!(bottom(&a) < 200, "dark band");
        a.copy_folder = None;
        assert!(bottom(&a) > 240);
        std::fs::remove_dir_all(dir).unwrap();
    }

    fn cart(platform: Platform, stem: &str) -> Cart {
        Cart {
            platform,
            stem: stem.into(),
            rom: "game.chd".into(),
            label: None,
            title: String::new(),
            code: String::new(),
            shell: None,
            battery: false, copy_folder: None,
        }
    }

    /// White scan, red frame a sixteenth of the long side wide.
    fn framed(sw: u32, sh: u32) -> Vec<u8> {
        let t = sw.max(sh) / 16;
        let mut v = vec![255u8; (sw * sh * 4) as usize];
        for y in 0..sh {
            for x in 0..sw {
                if x < t || y < t || x >= sw - t || y >= sh - t {
                    let i = ((y * sw + x) * 4) as usize;
                    v[i..i + 3].copy_from_slice(&[200, 0, 0]);
                }
            }
        }
        v
    }

    fn red_at_edges(out: &[u8], w: u32, h: u32) -> (bool, bool, bool, bool) {
        let red = |x: u32, y: u32| {
            let p = &out[((y * w + x) * 4) as usize..][..3];
            p[0] > 150 && p[1] < 80
        };
        let row = |y| (w / 4..w - w / 4).any(|x| red(x, y));
        let col = |x| (h / 4..h - h / 4).any(|y| red(x, y));
        (row(0) || row(1), row(h - 1) || row(h - 2), col(0) || col(1), col(w - 1) || col(w - 2))
    }

    /// Both Saturn cases show a scan of any shape whole: the tall US one and
    /// the square Japanese one, at three aspect ratios each.
    #[test]
    fn saturn_cases_show_the_whole_scan() {
        for (stem, mould) in [("Game (USA)", HomeMould::Saturn), ("Game (Japan)", HomeMould::BoxSq)] {
            let mut c = cart(Platform::Saturn, stem);
            c.shell = crate::home::home_shell(Platform::Saturn, stem, "", "");
            assert_eq!(body_of(&c), Body::Home(mould), "{stem}");
            let (lw, lh) = label_size(&c);
            let (w, h) = (px(lw), px(lh));
            for (sw, sh) in [(1000u32, 600u32), (512, 512), (300, 864)] {
                let out = label_art_from_rgba(&c, &framed(sw, sh), sw, sh).unwrap();
                assert_eq!(out.len(), (w * h * 4) as usize);
                let (t, b, l, r) = red_at_edges(&out, w, h);
                let on_well_x = !art::off_shape(sw, sh, w, h) || sw as f32 / sh as f32 > w as f32 / h as f32;
                let on_well_y = !art::off_shape(sw, sh, w, h) || sw as f32 / sh as f32 <= w as f32 / h as f32;
                // The frame reaches the edge the scan fills, and the scan is
                // never cut on the other: the bars are the case's colour.
                if on_well_x {
                    assert!(l && r, "{stem} {sw}x{sh}: sides kept");
                }
                if on_well_y {
                    assert!(t && b, "{stem} {sw}x{sh}: top and bottom kept");
                }
            }
        }
    }

    /// Other systems keep the front-cover fit, byte for byte.
    #[test]
    fn other_systems_keep_the_front_cover_fit() {
        let c = cart(Platform::Psx, "Game (USA)");
        let (lw, lh) = label_size(&c);
        let (w, h) = (px(lw), px(lh));
        let src = framed(900, 700);
        let got = label_art_from_rgba(&c, &src, 900, 700).unwrap();
        assert_eq!(got, art::fit_label_rgba(&src, 900, 700, w, h).unwrap());
    }
}
