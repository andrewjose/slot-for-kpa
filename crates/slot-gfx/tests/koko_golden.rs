//! Golden tests: the real koko bundle rendered by the Rust runner against
//! T1's Python reference signatures (render_ref.py, same Mesa). Skipped with
//! a printed SKIP unless KOKO_BUNDLE and KOKO_SIGS are set.
//!
//!   KOKO_BUNDLE=/home/claude/kbundle/koko-c175a679-conv1 KOKO_SIGS=/home/claude/kbundle/sigs cargo test ... --test koko_golden
//!
//! Conventions (render_ref.py): Fit::Stretch on the 960x640 ES fixture, so V
//! = 960x640; 32 warm-up runs + 8 uploads of the test frame = 40 runs, run k
//! has FrameCount k. A mismatch writes the Rust PNG to $KOKO_SIGS/../rust-out/.
#![cfg(all(target_os = "linux", feature = "test-support"))]

#[path = "support/koko_frame.rs"]
mod koko_frame;

use koko_frame::*;
use slot_gfx::{Compositor, Draw, Fit, KokoEvent, KokoSpec, ScreenEffect, TestEgl};
use std::path::PathBuf;
use std::sync::{Mutex, PoisonError};

static GL: Mutex<()> = Mutex::new(());

fn golden(preset: &str) {
    let _g = GL.lock().unwrap_or_else(PoisonError::into_inner);
    let (Ok(bundle), Ok(sigs)) = (std::env::var("KOKO_BUNDLE"), std::env::var("KOKO_SIGS")) else {
        eprintln!("SKIP golden {preset}: set KOKO_BUNDLE and KOKO_SIGS");
        return;
    };
    let sig_path = PathBuf::from(&sigs).join(format!("{preset}-960x640.sig.json"));
    let want = read_sig(&sig_path);
    let surface = TestEgl::new_es();
    let mut gpu = Compositor::new(&surface).unwrap();
    gpu.fit((960, 640));
    gpu.set_screen_effect(ScreenEffect::None);
    gpu.set_game_fit(Fit::Stretch);
    gpu.set_koko(Some(KokoSpec { root: bundle.into(), preset: preset.into(), params: vec![], original_fps: 60.0 }));
    let px = test_frame_xrgb();
    let mut events = Vec::new();
    for _ in 0..8 {
        gpu.upload_game_sized(&px, (W, H));
        gpu.begin_frame();
        gpu.draw_list(&[Draw::Game]);
        events.extend(gpu.take_koko_events());
    }
    for e in &events {
        eprintln!("{}", e.log_line());
    }
    assert!(gpu.koko_active(), "{events:?}");
    assert!(events.iter().any(|e| matches!(e, KokoEvent::Applied { v: (960, 640), input: (256, 224), .. })));
    assert_eq!(gpu.koko_stats().chain_runs, 40);
    let (w, h, out) = gpu.koko_output().unwrap();
    assert_eq!((w, h), (960, 640));
    let rgb = rgba_to_rgb(&out);
    let got = sig(&rgb, w as usize, h as usize);
    let d = diff(&got, &want);
    let out_dir = PathBuf::from(&sigs).join("../rust-out");
    let png = out_dir.join(format!("{preset}-960x640.png"));
    // Always written: the output is the thing to look at.
    write_png(&png, w as usize, h as usize, &rgb);
    eprintln!("{preset}: diff blocks/rows/cols/mean {d:?} (tol {TOL:?}); mean rust {:.3} python {:.3}; png {}",
              got.mean, want.mean, png.display());
    assert!(within(d), "{preset}: diff {d:?} over {TOL:?}, Rust PNG {}", png.display());
    assert_eq!(unsafe { gl::GetError() }, gl::NO_ERROR);
}

#[test]
fn golden_light_mode_s() {
    golden("light");
}

#[test]
fn golden_slotmask_mode_s() {
    golden("slotmask");
}

#[test]
fn golden_tv_ntsc_mode_s() {
    golden("tv-ntsc");
}
