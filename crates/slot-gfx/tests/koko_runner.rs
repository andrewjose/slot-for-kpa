//! koko chain runner on a real Mesa OpenGL ES 3 context (plan 6, T2), with
//! the hand-written 3-pass fixture tests/fixtures/koko-mini.
#![cfg(all(target_os = "linux", feature = "test-support"))]

#[path = "support/koko_frame.rs"]
mod koko_frame;

use koko_frame::*;
use slot_gfx::{Compositor, Draw, Fit, KokoError, KokoEvent, KokoSpec, ScreenEffect, TestEgl};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard, PoisonError};

/// GL function pointers and the ES flag are process globals: one context at a time.
static GL: Mutex<()> = Mutex::new(());

fn lock() -> MutexGuard<'static, ()> {
    GL.lock().unwrap_or_else(PoisonError::into_inner)
}

fn fixture() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/koko-mini")
}

fn spec(preset: &str) -> KokoSpec {
    KokoSpec { root: fixture(), preset: preset.into(), params: vec![], original_fps: 60.0 }
}

fn es() -> (TestEgl, Compositor) {
    let surface = TestEgl::new_es();
    let mut gpu = Compositor::new(&surface).unwrap();
    gpu.fit((960, 640));
    gpu.set_screen_power(1.0);
    gpu.set_screen_effect(ScreenEffect::None);
    gpu.set_game_fit(Fit::Stretch);
    (surface, gpu)
}

/// One refresh: optional upload, then the canvas with the game; returns the canvas (top row first).
fn frame(gpu: &mut Compositor, upload: Option<&[u8]>) -> Vec<u8> {
    if let Some(px) = upload {
        gpu.upload_game_sized(px, (W, H));
    }
    gpu.begin_frame();
    gpu.draw_list(&[Draw::Game]);
    gpu.read_frame()
}

fn redraw(gpu: &mut Compositor, px: &[u8]) -> Vec<u8> {
    gpu.upload_game_sized_redraw(px, (W, H));
    gpu.begin_frame();
    gpu.draw_list(&[Draw::Game]);
    gpu.read_frame()
}

fn applied(ev: &[KokoEvent]) -> usize {
    ev.iter().filter(|e| matches!(e, KokoEvent::Applied { .. })).count()
}

fn failed(ev: &[KokoEvent]) -> Vec<KokoError> {
    ev.iter().filter_map(|e| match e { KokoEvent::Failed { error, .. } => Some(error.clone()), _ => None }).collect()
}

fn gl_error() -> u32 {
    unsafe { gl::GetError() }
}

fn mean(px: &[u8]) -> f64 {
    let rgb: Vec<f64> = px.chunks_exact(4).flat_map(|p| [p[0] as f64, p[1] as f64, p[2] as f64]).collect();
    rgb.iter().sum::<f64>() / rgb.len() as f64
}

#[test]
fn refuses_desktop_gl() {
    let _g = lock();
    let surface = TestEgl::new();
    let mut gpu = Compositor::new(&surface).unwrap();
    gpu.fit((960, 640));
    gpu.set_screen_effect(ScreenEffect::None);
    gpu.set_game_fit(Fit::Stretch);
    gpu.set_koko(Some(spec("light")));
    let canvas = frame(&mut gpu, Some(&flat_xrgb(W, H, [200, 100, 50])));
    let ev = gpu.take_koko_events();
    assert_eq!(failed(&ev), [KokoError::NeedsEs3]);
    assert!(!gpu.koko_active());
    // The builtin path drew the game.
    assert!(mean(&canvas) > 50.0);
    // Failed is not retried every frame.
    frame(&mut gpu, Some(&flat_xrgb(W, H, [200, 100, 50])));
    assert!(gpu.take_koko_events().is_empty());
    assert_eq!(gl_error(), gl::NO_ERROR);
}

#[test]
fn refuses_without_float_targets() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.koko_force_caps(false);
    gpu.set_koko(Some(spec("light")));
    let canvas = frame(&mut gpu, Some(&flat_xrgb(W, H, [200, 100, 50])));
    let ev = gpu.take_koko_events();
    assert_eq!(failed(&ev), [KokoError::NoFloatTargets]);
    assert_eq!(KokoError::NoFloatTargets.to_string(), "no float render targets");
    assert!(!gpu.koko_active());
    assert!(gpu.koko_output().is_none());
    assert!(mean(&canvas) > 50.0, "builtin picture, never a black screen");
}

#[test]
fn mini_chain_runs_and_fills_v() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert!(gpu.koko_active());
    let KokoEvent::Applied { input, v, fbo_bytes, .. } = ev.iter().find(|e| matches!(e, KokoEvent::Applied { .. })).unwrap().clone() else { unreachable!() };
    assert_eq!(input, (256, 224));
    assert_eq!(v, (960, 640), "Stretch: V is the whole canvas");
    assert!(fbo_bytes > 960 * 640 * 4);
    let (w, h, out) = gpu.koko_output().unwrap();
    assert_eq!((w, h), (960, 640));
    assert!(mean(&out) > 20.0);
    // Warm-up (32) + the shown run.
    assert_eq!(gpu.koko_stats().chain_runs, 33);
    assert_eq!(gl_error(), gl::NO_ERROR);
}

#[test]
fn mini_chain_matches_python_sig() {
    let _g = lock();
    let dir = fixture().join("expected");
    let mut sigs: Vec<PathBuf> = std::fs::read_dir(&dir).map(|d| d.flatten().map(|e| e.path())
        .filter(|p| p.to_string_lossy().ends_with(".sig.json")).collect()).unwrap_or_default();
    sigs.sort();
    if sigs.is_empty() {
        eprintln!("SKIP mini_chain_matches_python_sig: no {}/*.sig.json yet (T1 hand-off)", dir.display());
        return;
    }
    for path in sigs {
        // <preset>-<W>x<H>.sig.json
        let name = path.file_name().unwrap().to_string_lossy().replace(".sig.json", "");
        let (preset, size) = name.rsplit_once('-').unwrap();
        let (vw, vh) = size.split_once('x').map(|(a, b)| (a.parse::<u32>().unwrap(), b.parse::<u32>().unwrap())).unwrap();
        assert_eq!((vw, vh), (960, 640), "the ES fixture canvas is 960x640 (Stretch)");
        let want = read_sig(&path);
        let (_s, mut gpu) = es();
        gpu.set_koko(Some(spec(preset)));
        let px = test_frame_xrgb();
        for _ in 0..8 {
            frame(&mut gpu, Some(&px));
        }
        assert_eq!(gpu.koko_stats().chain_runs, 40);
        let (w, h, out) = gpu.koko_output().unwrap();
        let rgb = rgba_to_rgb(&out);
        let got = sig(&rgb, w as usize, h as usize);
        let d = diff(&got, &want);
        if !within(d) {
            let png = std::env::temp_dir().join(format!("koko-mini-{name}.png"));
            write_png(&png, w as usize, h as usize, &rgb);
            panic!("{name}: diff blocks/rows/cols/mean {d:?} over {TOL:?}; Rust output {}", png.display());
        }
    }
}

#[test]
fn feedback_targets_alternate_per_run() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    frame(&mut gpu, Some(&px));
    let p0 = gpu.koko_stats().parity;
    frame(&mut gpu, Some(&px));
    let p1 = gpu.koko_stats().parity;
    frame(&mut gpu, Some(&px));
    let p2 = gpu.koko_stats().parity;
    assert_ne!(p0, p1);
    assert_eq!(p0, p2);
    // A redraw runs the chain too (same FrameCount): parity still alternates.
    redraw(&mut gpu, &px);
    assert_ne!(gpu.koko_stats().parity, p2);
}

#[test]
fn feedback_is_cleared_on_resize() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let grey = flat_xrgb(W, H, [120, 120, 120]);
    for _ in 0..4 {
        frame(&mut gpu, Some(&grey));
    }
    let steady = mean(&gpu.koko_output().unwrap().2);
    // A new input size reallocates (and clears) every target: the feedback
    // pass starts from black, so one run is much darker than steady state.
    let tall = flat_xrgb(W, 240, [120, 120, 120]);
    gpu.upload_game_sized(&tall, (W, 240));
    gpu.begin_frame();
    gpu.draw_list(&[Draw::Game]);
    let ev = gpu.take_koko_events();
    assert!(ev.iter().any(|e| matches!(e, KokoEvent::Resized { input: (256, 240), v: (960, 640), .. })), "{ev:?}");
    let first = mean(&gpu.koko_output().unwrap().2);
    assert!(first < steady * 0.5, "first run after resize {first} vs steady {steady}");
    // 39 more: the last FrameCount has the same parity as `steady` (odd frames darken bands).
    for _ in 0..39 {
        gpu.upload_game_sized(&tall, (W, 240));
        gpu.begin_frame();
        gpu.draw_list(&[Draw::Game]);
    }
    let settled = mean(&gpu.koko_output().unwrap().2);
    assert!((settled - steady).abs() < 2.0, "{settled} vs {steady}");
}

/// The fixture darkens 8-px bands by 15% on odd FrameCount.
fn band_ratio(out: &[u8], w: usize, h: usize) -> f64 {
    let (mut band, mut other, mut nb, mut no) = (0.0, 0.0, 0, 0);
    for y in 0..h {
        let row = &out[y * w * 4..(y + 1) * w * 4];
        let s: f64 = row.chunks_exact(4).map(|p| p[0] as f64 + p[1] as f64 + p[2] as f64).sum();
        if (y / 8) % 2 == 1 { band += s; nb += 1 } else { other += s; no += 1 }
    }
    (band / nb as f64) / (other / no as f64)
}

#[test]
fn frame_count_advances_on_new_frames_only() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let grey = flat_xrgb(W, H, [150, 150, 150]);
    let mut odd = Vec::new();
    for _ in 0..3 {
        frame(&mut gpu, Some(&grey));
        let (w, h, out) = gpu.koko_output().unwrap();
        odd.push(band_ratio(&out, w as usize, h as usize) < 0.95);
    }
    // FrameCount 32, 33, 34 (warm-up used 0..31): even, odd, even.
    assert_eq!(odd, [false, true, false]);
    let runs = gpu.koko_stats().chain_runs;
    for _ in 0..3 {
        redraw(&mut gpu, &grey);
        let (w, h, out) = gpu.koko_output().unwrap();
        assert!(band_ratio(&out, w as usize, h as usize) > 0.95, "a redraw keeps FrameCount 34 (even)");
    }
    assert_eq!(gpu.koko_stats().chain_runs, runs + 3, "redraws still run the chain");
    frame(&mut gpu, Some(&grey));
    let (w, h, out) = gpu.koko_output().unwrap();
    assert!(band_ratio(&out, w as usize, h as usize) < 0.95, "the next new frame is 35 (odd)");
}

#[test]
fn no_new_frame_skips_the_chain() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    let a = frame(&mut gpu, Some(&px));
    let runs = gpu.koko_stats().chain_runs;
    let b = frame(&mut gpu, None);
    let c = frame(&mut gpu, None);
    assert_eq!(gpu.koko_stats().chain_runs, runs, "a refresh without a frame only presents");
    assert_eq!(a, b);
    assert_eq!(b, c);
}

fn broken_copy() -> PathBuf {
    let dir = std::env::temp_dir().join(format!("koko-mini-broken-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("glsl/std")).unwrap();
    for f in std::fs::read_dir(fixture().join("glsl/std")).unwrap().flatten() {
        std::fs::copy(f.path(), dir.join("glsl/std").join(f.file_name())).unwrap();
    }
    let frag = dir.join("glsl/std/final.frag.glsl");
    let text = std::fs::read_to_string(&frag).unwrap().replace("FragColor = vec4(clamp", "FragColor = vec4(clamp(");
    std::fs::write(&frag, text).unwrap();
    let mut m: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(fixture().join("manifest.json")).unwrap()).unwrap();
    m["files"] = serde_json::json!([]);
    std::fs::write(dir.join("manifest.json"), m.to_string()).unwrap();
    dir
}

#[test]
fn broken_glsl_keeps_the_builtin_look() {
    let _g = lock();
    let (_s, mut gpu) = es();
    let px = flat_xrgb(W, H, [200, 100, 50]);
    let builtin = frame(&mut gpu, Some(&px));
    let root = broken_copy();
    gpu.set_koko(Some(KokoSpec { root: root.clone(), preset: "light".into(), params: vec![], original_fps: 60.0 }));
    let canvas = frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    let errs = failed(&ev);
    assert_eq!(errs.len(), 1, "{ev:?}");
    match &errs[0] {
        KokoError::Compile { pass, stage, log } => {
            assert_eq!(pass, "final");
            assert_eq!(*stage, "fragment");
            assert!(!log.is_empty());
        }
        e => panic!("expected a compile error, got {e}"),
    }
    assert!(!gpu.koko_active());
    assert_eq!(canvas, builtin, "the builtin look, not a black screen");
    assert_eq!(gl_error(), gl::NO_ERROR);
    let _ = std::fs::remove_dir_all(root);
}

#[test]
fn black_output_is_refused() {
    let _g = lock();
    let (_s, mut gpu) = es();
    let px = flat_xrgb(W, H, [150, 150, 150]);
    let builtin = frame(&mut gpu, Some(&px));
    let mut s = spec("light");
    s.params = vec![("PARAM_A".into(), 0.0), ("PARAM_B".into(), 0.0)];
    gpu.set_koko(Some(s.clone()));
    let canvas = frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    assert_eq!(failed(&ev), [KokoError::BlackOutput], "{ev:?}");
    assert_eq!(canvas, builtin);
    // A black game frame may give a black picture: no refusal then.
    let (_s2, mut gpu) = es();
    gpu.set_koko(Some(s));
    frame(&mut gpu, Some(&flat_xrgb(W, H, [0, 0, 0])));
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
}

#[test]
fn preset_switch_reuses_programs() {
    let _g = lock();
    let (_s, mut gpu) = es();
    let px = test_frame_xrgb();
    gpu.set_koko(Some(spec("light")));
    frame(&mut gpu, Some(&px));
    let first = gpu.koko_stats();
    assert_eq!(first.programs_compiled, 3);
    let light = gpu.koko_output().unwrap().2;
    gpu.set_koko(Some(spec("mini-nofb")));
    frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 2, "{ev:?}");
    let second = gpu.koko_stats();
    assert_eq!(second.program_ids, first.program_ids);
    assert_eq!(second.programs_compiled, 3, "same glsl_set: no compile");
    let nofb = gpu.koko_output().unwrap().2;
    // PARAM_B 0.5 instead of 1.0: a visibly darker picture.
    assert!(mean(&nofb) < mean(&light) * 0.8, "{} vs {}", mean(&nofb), mean(&light));
    // A failing preset keeps the last koko look.
    let mut bad = spec("light");
    bad.params = vec![("PARAM_A".into(), 0.0), ("PARAM_B".into(), 0.0)];
    gpu.set_koko(Some(bad));
    let px2 = flat_xrgb(W, H, [150, 150, 150]);
    frame(&mut gpu, Some(&px2));
    let ev = gpu.take_koko_events();
    assert_eq!(failed(&ev), [KokoError::BlackOutput]);
    assert!(gpu.koko_active(), "previous chain kept");
    assert!(mean(&gpu.koko_output().unwrap().2) > 20.0);
    assert_eq!(gl_error(), gl::NO_ERROR);
}

/// A second bundle, different from the fixture: one more pass (a copy of
/// `final`, so 4 passes instead of 3) and, when `broken`, a fragment shader
/// that does not compile. Written to a fresh temp dir.
fn four_pass_copy(tag: &str, broken: bool) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("koko-mini-4pass-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("glsl/std")).unwrap();
    for f in std::fs::read_dir(fixture().join("glsl/std")).unwrap().flatten() {
        std::fs::copy(f.path(), dir.join("glsl/std").join(f.file_name())).unwrap();
    }
    for ext in ["vert", "frag"] {
        std::fs::copy(dir.join(format!("glsl/std/final.{ext}.glsl")), dir.join(format!("glsl/std/final2.{ext}.glsl"))).unwrap();
    }
    if broken {
        let frag = dir.join("glsl/std/final2.frag.glsl");
        let text = std::fs::read_to_string(&frag).unwrap().replace("FragColor = vec4(clamp", "FragColor = vec4(clamp(");
        std::fs::write(&frag, text).unwrap();
    }
    let mut m: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(fixture().join("manifest.json")).unwrap()).unwrap();
    let mut extra = m["passes"][2].clone();
    extra["index"] = 3.into();
    extra["name"] = "final2".into();
    extra["alias"] = "p3".into();
    extra["vert"] = "final2.vert.glsl".into();
    extra["frag"] = "final2.frag.glsl".into();
    m["passes"].as_array_mut().unwrap().push(extra);
    m["bundle_id"] = format!("koko-mini-4pass-{tag}").into();
    m["files"] = serde_json::json!([]);
    std::fs::write(dir.join("manifest.json"), m.to_string()).unwrap();
    dir
}

/// Review F1: a failed switch to a different bundle keeps the old chain, but
/// the runner then held the new library. The next input size or V change
/// rebuilt the chain from the new manifest with the old programs and panicked
/// (chain.rs index out of bounds), which aborts the app from JNI.
#[test]
fn failed_switch_to_other_bundle_then_resize() {
    let _g = lock();
    let (surface, mut gpu) = es();
    let px = flat_xrgb(W, H, [150, 120, 90]);
    gpu.set_koko(Some(spec("light")));
    frame(&mut gpu, Some(&px));
    assert_eq!(applied(&gpu.take_koko_events()), 1);
    let a = mean(&gpu.koko_output().unwrap().2);

    // Bundle B: 4 passes, does not compile.
    let root_b = four_pass_copy("broken", true);
    gpu.set_koko(Some(KokoSpec { root: root_b.clone(), preset: "light".into(), params: vec![], original_fps: 60.0 }));
    frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    assert!(matches!(&failed(&ev)[..], [KokoError::Compile { .. }]), "{ev:?}");
    assert!(gpu.koko_active(), "A keeps drawing");

    // Input size change: A is rebuilt from A's own manifest.
    let tall = flat_xrgb(W, 240, [150, 120, 90]);
    for _ in 0..2 {
        gpu.upload_game_sized(&tall, (W, 240));
        gpu.begin_frame();
        gpu.draw_list(&[Draw::Game]);
    }
    let ev = gpu.take_koko_events();
    assert!(ev.iter().any(|e| matches!(e, KokoEvent::Resized { input: (256, 240), v: (960, 640), .. })), "{ev:?}");
    assert!(failed(&ev).is_empty(), "{ev:?}");
    assert!(gpu.koko_active());
    let (w, h, out) = gpu.koko_output().unwrap();
    assert_eq!((w, h), (960, 640));
    assert!(mean(&out) > 20.0);

    // V change.
    gpu.fit((800, 600));
    // 40 runs: the feedback pass restarts from black after a resize and settles.
    for _ in 0..40 {
        gpu.upload_game_sized(&tall, (W, 240));
        gpu.begin_frame();
        gpu.draw_list(&[Draw::Game]);
    }
    let ev = gpu.take_koko_events();
    let v2 = ev.iter().find_map(|e| match e { KokoEvent::Resized { v, .. } => Some(*v), _ => None });
    let v2 = v2.unwrap_or_else(|| panic!("no Resized for the V change: {ev:?}"));
    assert_eq!(v2.0, 800, "{ev:?}");
    assert!(failed(&ev).is_empty(), "{ev:?}");
    assert!(gpu.koko_active());
    let (w, h, out) = gpu.koko_output().unwrap();
    assert_eq!((w, h), v2);
    assert_eq!(gpu.koko_stats().program_ids.len(), 3, "A's programs");
    assert!(mean(&out) > 20.0 && a > 20.0);
    let got = mean(&out);
    assert_eq!(gl_error(), gl::NO_ERROR);

    // A working bundle B with a different pass count still switches cleanly.
    let root_ok = four_pass_copy("ok", false);
    gpu.set_koko(Some(KokoSpec { root: root_ok.clone(), preset: "light".into(), params: vec![], original_fps: 60.0 }));
    frame(&mut gpu, Some(&px));
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert_eq!(gpu.koko_stats().program_ids.len(), 4);
    gpu.fit((960, 640));
    frame(&mut gpu, Some(&px));
    assert!(failed(&gpu.take_koko_events()).is_empty());
    assert_eq!(gl_error(), gl::NO_ERROR);
    let _ = std::fs::remove_dir_all(root_b);
    let _ = std::fs::remove_dir_all(root_ok);
    // GL is process global: the reference gets its own context after this one is gone.
    drop(gpu);
    drop(surface);
    // The same frame sequence on A alone gives the same picture.
    {
        let (_s2, mut reference) = es();
        reference.set_koko(Some(spec("light")));
        frame(&mut reference, Some(&px));
        frame(&mut reference, Some(&px));
        for _ in 0..2 {
            reference.upload_game_sized(&tall, (W, 240));
            reference.begin_frame();
            reference.draw_list(&[Draw::Game]);
        }
        reference.fit((800, 600));
        for _ in 0..40 {
            reference.upload_game_sized(&tall, (W, 240));
            reference.begin_frame();
            reference.draw_list(&[Draw::Game]);
        }
        let want = reference.koko_output().unwrap();
        assert_eq!((want.0, want.1), v2);
        let d = got - mean(&want.2);
        assert!(d.abs() < 0.5, "still A's look: {got} vs {}", mean(&want.2));
    }
}

/// Review F5: during build-then-swap the old chain is still alive, so old +
/// new targets must fit the 256 MiB budget together. A new chain that fits
/// alone but not next to the current one is refused and the current one kept.
#[test]
fn switch_refused_when_old_and_new_exceed_the_budget() {
    const BUDGET: usize = 256 << 20;
    let _g = lock();
    let (_s, mut gpu) = es();
    // A big input makes the mini fixture's source-scaled RGBA16F targets heavy.
    let (bw, bh) = (1600, 1600);
    let big = flat_xrgb(bw, bh, [150, 120, 90]);
    let step = |gpu: &mut Compositor| {
        gpu.upload_game_sized(&big, (bw, bh));
        gpu.begin_frame();
        gpu.draw_list(&[Draw::Game]);
    };
    gpu.set_koko(Some(spec("light")));
    step(&mut gpu);
    let ev = gpu.take_koko_events();
    let held = ev.iter().find_map(|e| match e { KokoEvent::Applied { fbo_bytes, .. } => Some(*fbo_bytes), _ => None });
    let held = held.unwrap_or_else(|| panic!("light not applied: {ev:?}"));
    assert!(held <= BUDGET && 2 * held > BUDGET, "test needs one chain under and two over the budget: {held}");
    let light = mean(&gpu.koko_output().unwrap().2);

    // Same input, same targets: fits alone, not next to the current chain.
    gpu.set_koko(Some(spec("mini-nofb")));
    step(&mut gpu);
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 0, "{ev:?}");
    let errs = failed(&ev);
    match &errs[..] {
        [e @ KokoError::OverBudgetWithCurrent { new, current }] => {
            assert_eq!(*current, held);
            assert!(*new <= BUDGET && new + current > BUDGET);
            let msg = e.to_string();
            assert!(msg.contains("budget") && msg.contains("current preset"), "{msg}");
        }
        e => panic!("expected OverBudgetWithCurrent, got {e:?}"),
    }
    assert!(gpu.koko_active(), "the current chain is kept");
    let kept = mean(&gpu.koko_output().unwrap().2);
    // Odd FrameCount darkens bands (~7% of the mean); mini-nofb would be under 0.8x.
    assert!(kept > light * 0.88 && kept < light * 1.12, "still the light look: {kept} vs {light}");
    assert_eq!(gl_error(), gl::NO_ERROR);

    // With nothing held, the same preset fits.
    gpu.set_koko(None);
    gpu.set_koko(Some(spec("mini-nofb")));
    step(&mut gpu);
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert_eq!(gl_error(), gl::NO_ERROR);
}

#[test]
fn real_context_loss_rebuilds_the_chain() {
    let _g = lock();
    let surface = TestEgl::new_es();
    let mut gpu = Compositor::new(&surface).unwrap();
    gpu.enable_context_recovery();
    gpu.fit((960, 640));
    gpu.set_screen_effect(ScreenEffect::None);
    gpu.set_game_fit(Fit::Stretch);
    gpu.set_koko(Some(spec("light")));
    let px = flat_xrgb(W, H, [150, 120, 90]);
    for _ in 0..4 {
        frame(&mut gpu, Some(&px));
    }
    let before = gpu.koko_output().unwrap();
    assert_eq!(applied(&gpu.take_koko_events()), 1);
    assert!(gpu.recovery_bytes() > 3000, "GLSL kept for the rebuild");
    drop(surface);
    let replacement = TestEgl::new_es();
    gpu.restore_after_context_loss(&replacement).unwrap();
    assert!(!gpu.koko_active());
    // The host re-uploads the frame (a redraw), then draws.
    redraw(&mut gpu, &px);
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert!(gpu.koko_active());
    let after = gpu.koko_output().unwrap();
    assert_eq!((after.0, after.1), (before.0, before.1));
    let d = mean(&after.2) - mean(&before.2);
    assert!(d.abs() < 2.0, "rebuilt chain matches: {d}");
    assert_eq!(gl_error(), gl::NO_ERROR);
    drop(gpu);
}

fn borders(canvas: &[u8], w: usize, h: usize) -> (usize, usize, usize, usize) {
    let lit = |x: usize, y: usize| canvas[(y * w + x) * 4..(y * w + x) * 4 + 3].iter().any(|v| *v > 24);
    let (my, mx) = (h / 2, w / 2);
    let left = (0..w).find(|x| lit(*x, my)).unwrap_or(w);
    let right = (0..w).rev().find(|x| lit(*x, my)).unwrap_or(0);
    let top = (0..h).find(|y| lit(mx, *y)).unwrap_or(h);
    let bottom = (0..h).rev().find(|y| lit(mx, *y)).unwrap_or(0);
    (left, right, top, bottom)
}

#[test]
fn picture_geometry_matches_builtin() {
    let _g = lock();
    let px = flat_xrgb(W, H, [220, 220, 220]);
    for fit in [Fit::Aspect(8.0 / 7.0), Fit::Integer(8.0 / 7.0), Fit::Overscale(8.0 / 7.0), Fit::Stretch, Fit::Aspect(4.0 / 3.0)] {
        for top in [false, true] {
            let (_s, mut gpu) = es();
            gpu.set_game_fit(fit);
            gpu.set_game_top(top);
            let builtin = frame(&mut gpu, Some(&px));
            gpu.set_koko(Some(spec("light")));
            let koko = frame(&mut gpu, Some(&px));
            assert!(gpu.koko_active(), "{fit:?}");
            let (b, k) = (borders(&builtin, 960, 640), borders(&koko, 960, 640));
            let close = |a: usize, b: usize| a.abs_diff(b) <= 1;
            assert!(close(b.0, k.0) && close(b.1, k.1) && close(b.2, k.2) && close(b.3, k.3),
                    "{fit:?} top={top}: builtin {b:?} koko {k:?}");
        }
    }
}

#[test]
fn present_is_upright() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    let mut canvas = Vec::new();
    for _ in 0..4 {
        canvas = frame(&mut gpu, Some(&px));
    }
    let at = |x: f32, y: f32| {
        let (cx, cy) = ((x / 256.0 * 960.0) as usize, (y / 224.0 * 640.0) as usize);
        let o = (cy * 960 + cx) * 4;
        [canvas[o], canvas[o + 1], canvas[o + 2]]
    };
    // Bar 2 (228, 0, 88) at frame rows 8..56: near the top of the canvas.
    let bar = at(81.0, 30.0);
    assert!(bar[0] > 120 && bar[1] < 60 && bar[0] > bar[2], "red bar near the top, got {bar:?}");
    // Its mirror position (upside-down picture) is the black area under the checker.
    let mirror = at(81.0, 224.0 - 30.0);
    assert!(mirror.iter().all(|v| *v < 40), "bottom stays dark, got {mirror:?}");
    // Grey gradient rows 64..96: dark on the left, light on the right.
    let (l, r) = (at(10.0, 80.0), at(245.0, 80.0));
    assert!(r[1] as i32 - l[1] as i32 > 100, "gradient left {l:?} right {r:?}");
    // The koko output itself: row 0 is the picture's top (Vulkan style).
    let (w, _, out) = gpu.koko_output().unwrap();
    let o = ((30.0 / 224.0 * 640.0) as usize * w as usize + (81.0 / 256.0 * 960.0) as usize) * 4;
    assert!(out[o] > 120 && out[o + 1] < 60);
}

#[test]
fn power_animation_keeps_target_sizes() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    frame(&mut gpu, Some(&px));
    gpu.take_koko_events();
    let full = gpu.koko_output().unwrap();
    for t in [0.9, 0.5, 0.2, 1.0] {
        gpu.set_screen_power(t);
        let canvas = frame(&mut gpu, Some(&px));
        let ev = gpu.take_koko_events();
        assert!(!ev.iter().any(|e| matches!(e, KokoEvent::Resized { .. } | KokoEvent::Applied { .. })), "{t}: {ev:?}");
        let out = gpu.koko_output().unwrap();
        assert_eq!((out.0, out.1), (full.0, full.1));
        if t < 0.6 {
            // The shrinking rect leaves black around the picture.
            assert!(canvas[..4].iter().take(3).all(|v| *v < 8));
        }
    }
}

#[test]
fn samplers_and_blend_are_restored() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    for blend in [true, false, true] {
        gpu.upload_game_sized(&px, (W, H));
        gpu.begin_frame();
        unsafe {
            if blend { gl::Enable(gl::BLEND) } else { gl::Disable(gl::BLEND) }
        }
        gpu.draw_game();
        assert!(gpu.koko_active());
        unsafe {
            assert_eq!(gl::IsEnabled(gl::BLEND) == gl::TRUE, blend);
            for u in 0..16 {
                gl::ActiveTexture(gl::TEXTURE0 + u);
                let mut s = -1;
                gl::GetIntegerv(gl::SAMPLER_BINDING, &mut s);
                assert_eq!(s, 0, "unit {u} keeps a koko sampler");
            }
            gl::ActiveTexture(gl::TEXTURE0);
            let mut b = -1;
            gl::GetIntegerv(gl::UNIFORM_BUFFER_BINDING, &mut b);
            assert_eq!(b, 0);
            let mut vp = [0; 4];
            gl::GetIntegerv(gl::VIEWPORT, vp.as_mut_ptr());
            assert_eq!(vp, [0, 0, 960, 640]);
            let mut a1 = -1;
            gl::GetVertexAttribiv(1, gl::VERTEX_ATTRIB_ARRAY_ENABLED, &mut a1);
            assert_eq!(a1, 0);
            gl::Disable(gl::BLEND);
        }
    }
    assert_eq!(gl_error(), gl::NO_ERROR);
}

#[test]
fn timer_absent_is_graceful() {
    let _g = lock();
    let (_s, mut gpu) = es();
    gpu.koko_force_timer(false);
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    for _ in 0..3 {
        frame(&mut gpu, Some(&px));
    }
    let ev = gpu.take_koko_events();
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert_eq!(ev.iter().filter(|e| matches!(e, KokoEvent::NoTimer)).count(), 1);
    assert!(!ev.iter().any(|e| matches!(e, KokoEvent::Baseline { .. })));
    assert!(gpu.koko_active());
    assert_eq!(gl_error(), gl::NO_ERROR);
}

#[test]
fn timer_reports_baseline_and_passes_when_available() {
    let _g = lock();
    let (_s, mut gpu) = es();
    if !slot_gfx::gl_info().has("EXT_disjoint_timer_query") {
        eprintln!("SKIP timer_reports_baseline_and_passes_when_available: no EXT_disjoint_timer_query on this Mesa");
        return;
    }
    gpu.set_koko(Some(spec("light")));
    let px = test_frame_xrgb();
    let mut ev = Vec::new();
    for _ in 0..40 {
        frame(&mut gpu, Some(&px));
        unsafe { gl::Finish() };
        ev.extend(gpu.take_koko_events());
    }
    assert_eq!(applied(&ev), 1, "{ev:?}");
    assert!(!ev.iter().any(|e| matches!(e, KokoEvent::NoTimer)));
    let base = ev.iter().find_map(|e| match e { KokoEvent::Baseline { v, crtpi_ms } => Some((*v, *crtpi_ms)), _ => None });
    let (v, ms) = base.unwrap_or_else(|| panic!("no Baseline event: {ev:?}"));
    assert_eq!(v, (960, 640));
    assert!(ms > 0.0 && ms.is_finite());
    let passes = ev.iter().find_map(|e| match e { KokoEvent::PassTiming { ms, .. } => Some(ms.clone()), _ => None });
    let ms = passes.unwrap_or_else(|| panic!("no PassTiming event: {ev:?}"));
    assert_eq!(ms.len(), 3);
    assert!(ms.iter().all(|m| m.is_finite() && *m >= 0.0), "{ms:?}");
    assert_eq!(gl_error(), gl::NO_ERROR);
}
