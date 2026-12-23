mod bezel;
mod draw;
mod fbdev;
mod fbo;
mod gl;
mod glinfo;
mod grade;
#[cfg(target_os = "macos")]
mod headless;
#[cfg(feature = "host")]
mod host;
mod koko;
mod lcd3x;
mod lcd_params;
mod pipeline;
mod power;
mod quad;
mod shaders;
mod surface;

pub use bezel::{framed, lifted_rect, screen_rect};
pub use draw::{Draw, TexId};
pub use fbdev::{egl_error, panel_mode, panel_size, FbdevSurface};
pub use fbo::{canvas_size, Compositor, EndFrameCpuPhases, BACKDROP};
pub use glinfo::{parse_extensions, query as gl_info, GlInfo, KEY_EXTENSIONS};
pub use grade::{blue_light_gain, BLUE_LIGHT_MAX};
#[cfg(target_os = "macos")]
pub use headless::HeadlessSurface;
#[cfg(feature = "host")]
pub use host::HostSurface;
pub use koko::{koko_params, koko_preset_params, koko_presets, KokoError, KokoEvent, KokoParamInfo,
    KokoPresetInfo, KokoSpec};
#[cfg(feature = "test-support")]
pub use koko::KokoStats;
pub use lcd3x::{lcd3x_factors, lcd3x_mask, LcdEffect, ScreenEffect};
pub use lcd_params::LcdParams;
pub use pipeline::{fit_window, Fit, SCALE, SRC_H, SRC_W, WHOLE_TEXTURE, default_area};
pub use power::{screen_brightness, screen_scale, screen_width};
pub use surface::{blit_rect, blit_rect_fit, fit_rect, fit_scale, GfxError, Surface, OUT_H, out_w, canvas_w_for, set_canvas_for_panel, BASE_W};

#[cfg(all(target_os = "linux", feature = "test-support"))]
mod test_egl;
#[cfg(all(target_os = "linux", feature = "test-support"))]
pub use test_egl::TestEgl;
