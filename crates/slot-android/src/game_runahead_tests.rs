//! Exercise the production GameSession, not a second Run-Ahead algorithm.
use super::*;
use slot_retro::{AvInfo, CoreError};
use std::sync::{Arc, Mutex};

#[derive(Clone, Copy, PartialEq, Eq)]
enum Failure {
    None,
    Snapshot,
    AudioCapture,
    StateRestore,
    AudioRestore,
    /// Replayed frames don't come out as they were played.
    ReplayDrift,
}
#[derive(Default)]
struct Calls {
    real: usize,
    /// Port 1 as each real frame saw it.
    real_input: Vec<u16>,
    predicted: Vec<u16>,
    battery: usize,
    // Port 2 as each real / predicted frame saw it.
    port2_real: Vec<u16>,
    port2_predicted: Vec<u16>,
    /// A multi-disc game: how many discs, which is in, and which was in
    /// at each state restore.
    discs: u32,
    disc: u32,
    disc_at_restore: Vec<u32>,
}
struct CoreFixture {
    frame: u32,
    // Deliberately omitted from serialize(): rollback requires the sidecar.
    mixer: i16,
    captured_mixer: i16,
    pcm: Vec<i16>,
    pixels: Vec<u8>,
    failure: Failure,
    calls: Arc<Mutex<Calls>>,
    port2: u16,
}
impl CoreFixture {
    fn step(&mut self) {
        self.frame += 1;
        self.mixer += 1;
        self.pcm.extend_from_slice(&[self.mixer, self.mixer]);
        self.pixels = self.frame.to_le_bytes().to_vec();
    }
}
impl RetroCore for CoreFixture {
    fn load(&mut self, _: &Path) -> Result<(), CoreError> {
        Ok(())
    }
    fn run_frame(&mut self, input: ButtonMask) {
        let mut calls = self.calls.lock().unwrap();
        calls.real += 1;
        calls.real_input.push(input.0);
        calls.port2_real.push(self.port2);
        drop(calls);
        self.step();
    }
    fn run_speculative_frame(&mut self, input: ButtonMask) {
        let mut calls = self.calls.lock().unwrap();
        calls.predicted.push(input.0);
        calls.port2_predicted.push(self.port2);
        drop(calls);
        self.step();
        if self.failure == Failure::ReplayDrift { self.frame += 1000; }
    }
    fn set_port2(&mut self, input: ButtonMask) {
        self.port2 = input.0;
    }
    fn video_xrgb8888(&self) -> &[u8] {
        &self.pixels
    }
    fn take_audio(&mut self) -> Vec<i16> {
        std::mem::take(&mut self.pcm)
    }
    fn serialize(&mut self) -> Result<Vec<u8>, CoreError> {
        if self.failure == Failure::Snapshot {
            return Err(CoreError::State("snapshot".into()));
        }
        Ok(self.frame.to_le_bytes().to_vec())
    }
    fn unserialize(&mut self, bytes: &[u8]) -> Result<(), CoreError> {
        if self.failure == Failure::StateRestore {
            return Err(CoreError::State("rollback".into()));
        }
        self.frame = u32::from_le_bytes(bytes.try_into().unwrap());
        let mut calls = self.calls.lock().unwrap();
        let disc = calls.disc;
        calls.disc_at_restore.push(disc);
        Ok(())
    }
    fn disc_count(&self) -> u32 { self.calls.lock().unwrap().discs }
    fn disc_index(&self) -> u32 { self.calls.lock().unwrap().disc }
    fn set_disc(&mut self, index: u32) -> bool {
        let mut calls = self.calls.lock().unwrap();
        if index >= calls.discs { return false; }
        calls.disc = index;
        true
    }
    fn capture_speculative_audio(&mut self) -> Result<(), CoreError> {
        if self.failure == Failure::AudioCapture {
            return Err(CoreError::State("audio capture".into()));
        }
        self.captured_mixer = self.mixer;
        Ok(())
    }
    fn restore_speculative_audio(&mut self) -> Result<(), CoreError> {
        if self.failure == Failure::AudioRestore {
            return Err(CoreError::State("audio rollback".into()));
        }
        self.mixer = self.captured_mixer;
        Ok(())
    }
    fn save_ram(&self) -> Option<Vec<u8>> {
        panic!("must use verified battery accessor")
    }
    fn save_ram_verified(&self) -> Result<Option<Vec<u8>>, CoreError> {
        self.calls.lock().unwrap().battery += 1;
        Ok(Some(self.frame.to_le_bytes().to_vec()))
    }
    fn save_rtc(&self) -> Option<Vec<u8>> {
        Some((self.frame * 2).to_le_bytes().to_vec())
    }
    fn extra_saves(&mut self) -> Vec<(&'static str, Vec<u8>)> {
        vec![("nv", vec![self.frame as u8; 4]), ("mcr", vec![0x77; 2])]
    }
    fn load_save_ram(&mut self, _: &[u8]) -> Result<(), CoreError> {
        Ok(())
    }
    fn av_info(&self) -> AvInfo {
        AvInfo {
            fps: 59.728,
            sample_rate: 65536.0,
        }
    }
}

fn session(root: &Path, failure: Failure) -> (GameSession, Arc<Mutex<Calls>>) {
    let calls = Arc::new(Mutex::new(Calls::default()));
    let core = Box::new(CoreFixture {
        frame: 0,
        mixer: 0,
        captured_mixer: 0,
        pcm: vec![],
        pixels: vec![0; 4],
        failure,
        calls: calls.clone(),
        port2: 0,
    });
    let session = GameSession {
        core,
        link: None,
        game_link: None,
        link_touched: false,
        home_netplay: None,
        link_peer_bios: false,
        linked_boot: None,
        gpsp_serial: "auto",
        rom_path: root.join("test.gba"),
        rom_stem: "test".into(), share_platform: slot_store::Platform::Gba,
        disc_memory: None,
        save: root.join("test.srm"),
        rtc: root.join("test.rtc"),
        manual_export_prefix: root.join("manual"),
        state: root.join("test.state"),
        retroarch_export: root.join("test.export"),
        stale_state: None,
        opening_battery: None,
        gambatte_legacy_export: false,
        ring: StateRing::new(root, Platform::Gba, Core::Mgba, "test"),
        rewind: RewindThread::spawn(REWIND_BYTES),
        rewind_frames: 0, strip_session: 0, pointer_mode: 0, pointer_port: None, pointer_device: 0, scrub_refused_logged: false, pointer: slot_retro::Pointer::default(), scrubbing: false,
        scrub_log: Default::default(), scrub_recording: true, scrub_by_frames: false, scrub_at: None, analog_now: [[0; 4]; 2],
        frame_count: 0,
        full_pad: false,
        second_player: false,
        port2: 0,
        layouts: [None, None],
        fds: None,
        blending: None,
        slot_blending: crate::frame_blend::Mode::Off,
        runahead_video: vec![],
        runahead_size: (0, 0),
        runahead_state: vec![],
        runahead_unavailable: false,
        runahead_rollback_failed: false,
        runahead_discard_confirm: false,
        runahead_probe: RunaheadProbe::default(),
        runahead_secondary_spec: None,
        runahead_secondary: None,
        runahead_secondary_unavailable: false,
        preempt: crate::preemptive::Preempt::default(),
        last_step_timings: FrameStepTimings::default(),
        mgba_flash_runahead_guard: false,
        kept_flash_save: false,
        sma4_runahead_guard: false,
        solar: None,
        motion: false,
        sun_luminance: None,
        sun_auto_minutes: None,
        palette_live: false,
        core_kind: Core::Mgba,
        pending_undo: None, cheat_file: None, cheats: Vec::new(),
        last_sram: Instant::now(),
        battery_writer: None,
        sample_rate: 65536,
        fps: 59.728,
    };
    (session, calls)
}

#[test]
fn runahead_0_1_2_preserve_real_state_audio_and_battery_while_showing_future_video() {
    for frames in 0..=2 {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), Failure::None);
        for real in 1..=90u32 {
            assert!(game.advance(ButtonMask::X, true, false));
            assert_eq!(
                game.take_audio(),
                vec![real as i16; 2],
                "only real audio at RA={frames}"
            );
            game.prepare_runahead(ButtonMask::X, true, frames);
            assert_eq!(game.frame(), (real + u32::from(frames)).to_le_bytes());
            assert_eq!(game.core.serialize().unwrap(), real.to_le_bytes());
            assert!(
                game.take_audio().is_empty(),
                "predicted PCM must not escape"
            );
            let battery = game.periodic_battery_snapshot().unwrap();
            assert_eq!(battery.ram.unwrap(), real.to_le_bytes());
            assert_eq!(battery.rtc.unwrap(), (real * 2).to_le_bytes());
        }
        let calls = calls.lock().unwrap();
        assert_eq!(calls.real, 90);
        assert_eq!(calls.predicted.len(), 90 * usize::from(frames));
    }
}

#[test]
fn runahead_predicts_each_future_turbo_phase_across_the_three_frame_boundary() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    for _ in 0..2 {
        game.advance(ButtonMask::X, true, false);
        game.take_audio();
    }
    game.prepare_runahead(ButtonMask::X, true, 2);
    assert_eq!(calls.lock().unwrap().predicted, vec![ButtonMask::A, 0]);
    game.prepare_runahead(ButtonMask::X | ButtonMask::Y, false, 2);
    assert_eq!(
        &calls.lock().unwrap().predicted[2..],
        &[ButtonMask::A | ButtonMask::B; 2]
    );
}

#[test]
fn runahead_rollback_failure_freezes_session_and_preserves_every_disk_checkpoint() {
    for failure in [Failure::StateRestore, Failure::AudioRestore] {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), failure);
        let checkpoints = [
            game.save.clone(),
            game.rtc.clone(),
            game.state.clone(),
            game.retroarch_export.clone(),
        ];
        for path in &checkpoints {
            std::fs::write(path, b"previous valid checkpoint").unwrap();
        }
        game.advance(0, true, false);
        game.take_audio();
        game.prepare_runahead(0, true, 2);
        assert!(game.runahead_rollback_failed());
        assert!(game.runahead_video.is_empty());
        assert!(!game.advance(0, true, false));
        assert!(!game.rewind_step());
        assert!(game.periodic_battery_snapshot().is_err());
        assert!(game.save_for_eject(true).is_err());
        assert!(!game.save(true));
        assert!(game.save_manual().is_err());
        assert!(!game.confirm_rollback_discard());
        assert!(game.confirm_rollback_discard());
        assert_eq!(calls.lock().unwrap().real, 1);
        assert_eq!(calls.lock().unwrap().battery, 0);
        drop(game);
        for path in checkpoints {
            assert_eq!(std::fs::read(path).unwrap(), b"previous valid checkpoint");
        }
    }
}

#[test]
fn runahead_snapshot_failure_disables_prediction_but_keeps_real_gameplay() {
    for failure in [Failure::Snapshot, Failure::AudioCapture] {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), failure);
        game.prepare_runahead(0, true, 2);
        assert!(!game.runahead_supported());
        assert!(!game.runahead_rollback_failed());
        assert!(calls.lock().unwrap().predicted.is_empty());
        assert!(game.advance(0, true, false));
        assert_eq!(game.take_audio(), vec![1; 2]);
    }
}

#[test]
fn runahead_respects_flash_sma4_and_multiplayer_guards() {
    for guard in 0..4 {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), Failure::None);
        match guard {
            0 => game.mgba_flash_runahead_guard = true,
            1 => game.sma4_runahead_guard = true,
            2 => game.link_touched = true,
            _ => game.linked_boot = Some(Role::Host),
        }
        assert!(!game.runahead_supported());
        game.prepare_runahead(ButtonMask::A, true, 2);
        assert!(calls.lock().unwrap().predicted.is_empty());
        assert_eq!(game.core.serialize().unwrap(), 0u32.to_le_bytes());
    }
}

#[cfg(target_os = "linux")]
#[test]
fn real_egl_recovery_keeps_runahead_session_and_rollback_quarantine() {
    for failure in [Failure::None, Failure::StateRestore] {
        for frames in 0..=2 {
            let root = tempfile::tempdir().unwrap();
            let (mut game, calls) = session(root.path(), failure);
            game.advance(ButtonMask::A, false, false);
            game.take_audio();
            game.prepare_runahead(ButtonMask::A, false, frames);
            let state = game.core.serialize().unwrap();
            let video = game.frame().to_vec();
            let quarantined = game.runahead_rollback_failed;
            let core_address = &*game.core as *const dyn RetroCore as *const ();
            let real = calls.lock().unwrap().real;
            let predicted = calls.lock().unwrap().predicted.len();
            let battery = calls.lock().unwrap().battery;
            // Safety gates must survive independently of context recreation.
            game.mgba_flash_runahead_guard = true;
            game.sma4_runahead_guard = true;
            let mut game = crate::runtime::exercise_session_graphics_recovery(game);
            assert_eq!(&*game.core as *const dyn RetroCore as *const (), core_address);
            assert_eq!(game.core.serialize().unwrap(), state);
            assert_eq!(game.frame(), video);
            assert_eq!(game.runahead_rollback_failed, quarantined);
            assert!(game.mgba_flash_runahead_guard && game.sma4_runahead_guard);
            assert_eq!(calls.lock().unwrap().real, real);
            assert_eq!(calls.lock().unwrap().predicted.len(), predicted);
            assert_eq!(calls.lock().unwrap().battery, battery);
            if quarantined {
                assert!(!game.advance(ButtonMask::A, false, false));
                assert!(!game.save(true));
                assert!(!game.save.exists());
            }
        }
    }
}

fn prediction_copy(failure: Failure) -> (Box<dyn RetroCore>, Arc<Mutex<Calls>>) {
    let calls = Arc::new(Mutex::new(Calls::default()));
    (Box::new(CoreFixture {
        frame: 0, mixer: 0, captured_mixer: 0, pcm: vec![], pixels: vec![0; 4],
        failure, calls: calls.clone(), port2: 0,
    }), calls)
}

#[test]
fn second_instance_predicts_on_the_copy_and_never_rewinds_the_real_core() {
    for frames in 1..=2u8 {
        let root = tempfile::tempdir().unwrap();
        // The real core cannot even capture speculative audio: the
        // single-instance path would refuse, second instance does not need it.
        let (mut game, real_calls) = session(root.path(), Failure::AudioCapture);
        let (copy, copy_calls) = prediction_copy(Failure::None);
        game.runahead_secondary = Some(copy);
        for real in 1..=90u32 {
            assert!(game.advance(ButtonMask::A, false, false));
            // The real mixer is never rolled back: audio stays continuous.
            assert_eq!(game.take_audio(), vec![real as i16; 2]);
            game.prepare_runahead(ButtonMask::A, false, frames);
            assert_eq!(game.frame(), (real + u32::from(frames)).to_le_bytes());
            assert_eq!(game.core.serialize().unwrap(), real.to_le_bytes());
            assert!(game.take_audio().is_empty());
        }
        assert!(real_calls.lock().unwrap().predicted.is_empty());
        assert_eq!(real_calls.lock().unwrap().real, 90);
        assert_eq!(copy_calls.lock().unwrap().predicted.len(), 90 * usize::from(frames));
        assert_eq!(copy_calls.lock().unwrap().real, 0);
        let probe = game.take_runahead_probe();
        assert_eq!(probe.second_instance_calls, 90);
        assert_eq!(probe.failures, 0);
        assert!(!game.runahead_rollback_failed);
    }
}

#[test]
fn second_instance_failure_drops_only_the_copy_and_falls_back_to_single_instance() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, real_calls) = session(root.path(), Failure::None);
    let (copy, _) = prediction_copy(Failure::StateRestore);
    game.runahead_secondary = Some(copy);
    assert!(game.advance(ButtonMask::A, false, false));
    game.take_audio();
    game.prepare_runahead(ButtonMask::A, false, 1);
    assert!(game.runahead_secondary.is_none());
    assert!(game.runahead_secondary_unavailable);
    assert!(!game.runahead_rollback_failed);
    // Same call fell back to the single-instance prediction on the real core.
    assert_eq!(real_calls.lock().unwrap().predicted.len(), 1);
    assert_eq!(game.frame(), 2u32.to_le_bytes());
    assert_eq!(game.core.serialize().unwrap(), 1u32.to_le_bytes());
    assert!(game.advance(ButtonMask::A, false, false));
    assert_eq!(game.take_audio(), vec![2; 2]);
}

#[test]
fn second_instance_respects_existing_guards_and_never_boots_without_a_spec() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _) = session(root.path(), Failure::None);
    let (copy, copy_calls) = prediction_copy(Failure::None);
    game.runahead_secondary = Some(copy);
    game.sma4_runahead_guard = true;
    game.advance(ButtonMask::A, false, false);
    game.prepare_runahead(ButtonMask::A, false, 2);
    assert!(copy_calls.lock().unwrap().predicted.is_empty());
    // No spec (tests, linked boots): the copy is never booted.
    let (mut solo, calls) = session(root.path(), Failure::None);
    solo.advance(ButtonMask::A, false, false);
    solo.prepare_runahead(ButtonMask::A, false, 1);
    assert!(solo.runahead_secondary.is_none() && solo.runahead_secondary_unavailable);
    assert_eq!(calls.lock().unwrap().predicted.len(), 1);
}

#[test]
fn preemptive_frames_replay_the_window_only_when_the_buttons_change() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    game.set_preemptive_frames(2);
    for real in 1..=10u32 {
        assert!(game.advance(0, false, false));
        assert_eq!(game.take_audio(), vec![real as i16; 2]);
    }
    assert!(calls.lock().unwrap().predicted.is_empty(), "steady buttons never roll back");
    // A pressed on frame 11: frames 9 and 10 are replayed with A first.
    assert!(game.advance(ButtonMask::A, false, false));
    assert_eq!(calls.lock().unwrap().predicted, vec![ButtonMask::A; 2]);
    assert_eq!(game.core.serialize().unwrap(), 11u32.to_le_bytes());
    assert_eq!(game.frame(), 11u32.to_le_bytes(), "the real picture is shown");
    // Only the real frame's audio comes out, from the new timeline's mixer
    // (frames 9 and 10 replayed): never the old timeline's sound state.
    assert_eq!(game.take_audio(), vec![13; 2], "replayed audio is dropped");
    for _ in 0..5 {
        assert!(game.advance(ButtonMask::A, false, false));
        game.take_audio();
    }
    assert_eq!(calls.lock().unwrap().predicted.len(), 2, "holding A replays nothing");
    let probe = game.take_runahead_probe();
    assert_eq!(probe.preemptive_rollbacks, 1);
    assert_eq!(probe.calls, 16, "one snapshot per real frame");
    assert_eq!(calls.lock().unwrap().real, 16);
}

#[test]
fn preemptive_frames_replay_each_frame_with_its_own_turbo_phase() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    game.set_preemptive_frames(2);
    for _ in 0..4 {
        game.advance(0, false, false);
        game.take_audio();
    }
    game.advance(ButtonMask::X, true, false);
    let expected: Vec<u16> = (2..4u32)
        .map(|frame| xy_buttons(ButtonMask(ButtonMask::X), true, frame).0)
        .collect();
    assert_eq!(calls.lock().unwrap().predicted, expected);
}

#[test]
fn preemptive_frames_fail_closed_on_a_broken_rollback_and_stop_on_snapshot_errors() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::StateRestore);
    game.set_preemptive_frames(1);
    assert!(game.advance(0, false, false));
    assert!(!game.advance(ButtonMask::A, false, false));
    assert!(game.runahead_rollback_failed());
    assert!(!game.advance(ButtonMask::A, false, false));
    assert!(!game.save(true));
    assert_eq!(calls.lock().unwrap().real, 1);

    {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), Failure::Snapshot);
        game.set_preemptive_frames(2);
        for buttons in [0, 0, 0, ButtonMask::A, 0, ButtonMask::B] {
            assert!(game.advance(buttons, false, false));
        }
        assert!(!game.runahead_rollback_failed());
        assert!(!game.runahead_supported());
        assert!(calls.lock().unwrap().predicted.is_empty());
        assert_eq!(calls.lock().unwrap().real, 6);
    }
}

#[test]
fn preemptive_frames_respect_the_runahead_guards() {
    for guard in 0..3 {
        let root = tempfile::tempdir().unwrap();
        let (mut game, calls) = session(root.path(), Failure::None);
        match guard {
            0 => game.mgba_flash_runahead_guard = true,
            1 => game.sma4_runahead_guard = true,
            _ => game.link_touched = true,
        }
        game.set_preemptive_frames(2);
        for buttons in [0, 0, 0, ButtonMask::A] { game.advance(buttons, false, false); }
        assert!(calls.lock().unwrap().predicted.is_empty());
    }
}

#[test]
fn pokemon_flash_guard_saves_a_new_game_but_protects_a_complete_save() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _) = session(root.path(), Failure::None);
    game.mgba_flash_runahead_guard = true;
    // Never saved in-game: nothing on disk to protect, Save & Eject works.
    assert_eq!(game.save_for_eject(false), Ok(true));
    let mut complete = vec![0u8; 128 * 1024];
    for i in 0..14usize {
        let s = &mut complete[i * 4096..(i + 1) * 4096];
        s[0xFF4..0xFF6].copy_from_slice(&(i as u16).to_le_bytes());
        s[0xFF8..0xFFC].copy_from_slice(&0x0801_2025u32.to_le_bytes());
        s[0xFFC..0x1000].copy_from_slice(&7u32.to_le_bytes());
    }
    std::fs::write(&game.save, &complete).unwrap();
    // An incomplete image must never replace a complete in-game save,
    // and the cart still ejects (issue #103).
    assert!(game.save_for_eject(false).is_ok());
    assert_eq!(std::fs::read(&game.save).unwrap(), complete);
}

#[test]
fn core_extra_saves_are_written_beside_the_battery_at_eject_and_periodically() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _) = session(root.path(), Failure::None);
    assert!(game.advance(ButtonMask::X, true, false));
    let frame = game.core.save_ram_verified().unwrap().unwrap()[0];
    // Periodic snapshot carries them (the writer thread persists it).
    let snapshot = game.periodic_battery_snapshot().unwrap();
    assert_eq!(snapshot.extra, vec![
        (root.path().join("test.nv"), vec![frame; 4]),
        (root.path().join("test.mcr"), vec![0x77; 2])]);
    // The mandatory checkpoint writes them directly.
    assert_eq!(game.save_for_eject(false), Ok(true));
    assert_eq!(std::fs::read(root.path().join("test.nv")).unwrap(), vec![frame; 4]);
    assert_eq!(std::fs::read(root.path().join("test.mcr")).unwrap(), vec![0x77; 2]);
}

#[test]
fn ejecting_without_a_state_after_saving_in_game_retires_the_older_auto_state() {
    let root = tempfile::tempdir().unwrap();
    let marker = root.path().join("test.mgba.state-stale.once");
    let (mut game, _) = session(root.path(), Failure::None);
    game.stale_state = Some(marker.clone());
    game.opening_battery = Some(battery_hash(&0u32.to_le_bytes()));
    // Played without saving in-game: the auto-state is still the newest.
    assert_eq!(game.save_for_eject(false), Ok(true));
    assert!(!marker.exists());
    // Saved in-game (the battery moved on), ejected without a state.
    assert!(game.advance(ButtonMask::X, true, false));
    assert_eq!(game.save_for_eject(false), Ok(true));
    assert!(marker.exists());
}

#[test]
fn a_save_state_on_eject_keeps_the_auto_state_current() {
    let root = tempfile::tempdir().unwrap();
    let marker = root.path().join("test.mgba.state-stale.once");
    let (mut game, _) = session(root.path(), Failure::None);
    game.stale_state = Some(marker.clone());
    game.opening_battery = Some(battery_hash(&0u32.to_le_bytes()));
    assert!(game.advance(ButtonMask::X, true, false));
    // A state written with this battery: nothing is stale afterwards.
    assert_eq!(game.save_for_eject(true), Ok(true));
    assert_eq!(game.save_for_eject(false), Ok(true));
    assert!(!marker.exists());
}

#[test]
fn a_second_local_player_reaches_real_predicted_and_replayed_frames() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    // A Super Nintendo game: full pad, a second player.
    game.full_pad = true;
    game.second_player = true;
    game.set_port2(ButtonMask::B);
    assert!(game.advance(ButtonMask::A, false, false));
    game.prepare_runahead(ButtonMask::A, false, 2);
    {
        let calls = calls.lock().unwrap();
        assert_eq!(calls.port2_real, vec![ButtonMask::B]);
        assert_eq!(calls.port2_predicted, vec![ButtonMask::B; 2]);
    }
    // Preemptive Frames replays the window when only port 2 changed.
    game.set_preemptive_frames(2);
    for _ in 0..3 { assert!(game.advance(ButtonMask::A, false, false)); }
    let replays_before = calls.lock().unwrap().port2_predicted.len();
    game.set_port2(ButtonMask::Y);
    assert!(game.advance(ButtonMask::A, false, false));
    let calls = calls.lock().unwrap();
    assert_eq!(&calls.port2_predicted[replays_before..], &[ButtonMask::Y; 2],
        "the window was replayed with the new port 2");
    assert_eq!(calls.port2_real.last(), Some(&ButtonMask::Y));
}

#[test]
fn a_game_boy_game_never_sees_port_2() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    game.set_port2(ButtonMask::B);
    assert!(game.advance(ButtonMask::A, false, false));
    assert_eq!(calls.lock().unwrap().port2_real, vec![0]);
}

#[test]
fn empty_pokemon_flash_never_blocks_save_and_eject() {
    // Issue #103: a save state from before the first in-game save holds an
    // empty Flash. Save & Eject must still eject, keeping the save on disk.
    let root = tempfile::tempdir().unwrap();
    let (mut game, _) = session(root.path(), Failure::None);
    game.mgba_flash_runahead_guard = true;
    let mut disk = vec![0u8; 128 * 1024];
    for i in 0..14usize {
        let s = &mut disk[i * 4096..(i + 1) * 4096];
        s[0xFF4..0xFF6].copy_from_slice(&(i as u16).to_le_bytes());
        s[0xFF8..0xFFC].copy_from_slice(&0x0801_2025u32.to_le_bytes());
        s[0xFFC..0x1000].copy_from_slice(&7u32.to_le_bytes());
    }
    assert_eq!(pokemon_flash_complete_bank_count(&disk), 1);
    std::fs::write(&game.save, &disk).unwrap();
    assert!(game.save_for_eject(true).is_ok());
    assert_eq!(std::fs::read(&game.save).unwrap(), disk, "the in-game save on disk is kept");
    assert!(game.state.exists(), "the auto-state is still written");
    assert!(game.take_kept_flash_save());
    assert!(!game.take_kept_flash_save());
}

fn core_frame(game: &mut GameSession) -> u32 {
    u32::from_le_bytes(game.core.serialize().unwrap().try_into().unwrap())
}

#[test]
fn scrub_goes_frame_by_frame_both_ways_and_plays_on_from_the_frame_it_stopped_at() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _calls) = session(root.path(), Failure::None);
    // Snapshots after frames 6, 12 and 18; frames 19 and 20 since.
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    assert_eq!(core_frame(&mut game), 20);
    assert!(game.scrub_begin());
    assert!(game.scrub_by_frames(), "the fixture replays exactly");
    assert_eq!(core_frame(&mut game), 20, "checking left the game where it was");
    assert_eq!(game.scrub_step_to(1), Some(1));
    assert_eq!(core_frame(&mut game), 19);
    assert_eq!(game.scrub_step_to(2), Some(2));
    assert_eq!(core_frame(&mut game), 18);
    assert_eq!(game.scrub_step_to(9), Some(9));
    assert_eq!(core_frame(&mut game), 11);
    // Forward again, across a snapshot.
    assert_eq!(game.scrub_step_to(8), Some(8));
    assert_eq!(core_frame(&mut game), 12);
    assert_eq!(game.scrub_step_to(7), Some(7));
    assert_eq!(core_frame(&mut game), 13);
    // As far back as the history goes: frame 7 (one after the oldest).
    assert_eq!(game.scrub_step_to(99), Some(13));
    assert_eq!(core_frame(&mut game), 7);
    assert_eq!(game.scrub_step_to(7), Some(7));
    assert_eq!(core_frame(&mut game), 13);
    game.scrub_end();
    // Play goes on from frame 13; the next snapshot is after frame 18 again.
    for _ in 0..5 { assert!(game.advance(0, false, true)); }
    assert_eq!(core_frame(&mut game), 18);
    // Classic rewind finds that history: snapshot 18, then 12 (each shown
    // with one frame run).
    assert!(game.rewind_step());
    assert_eq!(core_frame(&mut game), 19);
    assert!(game.rewind_step());
    assert_eq!(core_frame(&mut game), 13);
}

#[test]
fn the_lower_screens_snapshot_scrub_lands_on_each_snapshots_own_moment() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _calls) = session(root.path(), Failure::None);
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    // Snapshot 0 back was taken after frame 18, 1 back after 12.
    assert!(game.scrub_to(0).is_some());
    assert_eq!(core_frame(&mut game), 18);
    assert!(game.scrub_to(1).is_some());
    assert_eq!(core_frame(&mut game), 12);
    game.scrub_end();
    assert!(game.advance(0, false, true));
    assert_eq!(core_frame(&mut game), 13);
}

#[test]
fn the_scrub_log_records_only_while_rewind_style_is_scrub() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _calls) = session(root.path(), Failure::None);
    game.set_scrub_recording(false);
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    assert_eq!(game.scrub_log.reach(), 0, "Classic keeps no input log");
    game.set_scrub_recording(true);
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    assert!(game.scrub_log.reach() > 0, "Scrub logs the frames that follow");
    game.set_scrub_recording(false);
    assert_eq!(game.scrub_log.reach(), 0, "switching back drops the log");
}

#[test]
fn a_classic_rewind_in_the_middle_of_a_scrub_ends_the_scrub_first() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _calls) = session(root.path(), Failure::None);
    // Snapshots after frames 6, 12 and 18.
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    assert!(game.scrub_begin());
    assert_eq!(game.scrub_step_to(9), Some(9));
    assert_eq!(core_frame(&mut game), 11);
    // A Rewind key (Classic) mid-scrub: the scrub is kept where it was
    // (snapshot 6, frame 11), then one step back from there.
    assert!(game.rewind_step());
    assert!(!game.scrubbing());
    assert_eq!(core_frame(&mut game), 7, "snapshot 6, shown with one frame run");
    // Nothing more goes when the scrub's own release comes after.
    let depth = game.rewind.depth();
    game.scrub_end();
    assert_eq!(game.rewind.depth(), depth);
    // Play and history carry on normally afterwards.
    for _ in 0..12 { assert!(game.advance(0, false, true)); }
    assert!(game.rewind_step());
}

#[test]
fn a_game_whose_frames_dont_replay_exactly_scrubs_by_snapshots() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, _calls) = session(root.path(), Failure::ReplayDrift);
    for _ in 0..20 { assert!(game.advance(0, false, true)); }
    assert!(game.scrub_begin());
    assert!(!game.scrub_by_frames());
    assert_eq!(core_frame(&mut game), 20, "the check put the game back");
    // Snapshot steps, each shown with one frame run (as classic rewind).
    assert_eq!(game.scrub_step_to(1), Some(1));
    assert_eq!(core_frame(&mut game), 13);
    game.scrub_end();
    // And it stays that way for this game.
    assert!(game.scrub_begin() && !game.scrub_by_frames());
}

#[test]
fn a_save_state_loads_on_the_disc_it_was_taken_on() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    calls.lock().unwrap().discs = 2;
    core_frame(&mut game);
    let on_disc_1 = game.save_manual().unwrap();
    assert_eq!(game.next_disc(), Some((2, 2)));
    core_frame(&mut game);
    calls.lock().unwrap().disc_at_restore.clear();
    game.load_manual(&on_disc_1).unwrap();
    assert_eq!(calls.lock().unwrap().disc_at_restore, vec![0], "disc 1 goes in before the restore");
    // Undoing the load puts disc 2 back with the state that was playing.
    game.undo_manual().unwrap();
    assert_eq!(calls.lock().unwrap().disc_at_restore, vec![0, 1]);
}

#[test]
fn an_older_state_without_a_disc_note_loads_on_the_disc_in_the_drive() {
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    core_frame(&mut game);
    let old = game.save_manual().unwrap();   // one disc: no note
    calls.lock().unwrap().discs = 2;
    calls.lock().unwrap().disc = 1;
    game.load_manual(&old).unwrap();
    assert_eq!(calls.lock().unwrap().disc_at_restore.last(), Some(&1));
}

/// FCEUmm's Next Disk Side on frames from `start`: R, L, R, each held
/// fds_disk::HOLD frames, then fds_disk::GAP released.
fn fds_expected(len: usize) -> Vec<u16> {
    use crate::fds_disk::{GAP, HOLD, L, R};
    let step = (HOLD + GAP) as usize;
    (0..len).map(|t| if t < 3 * step && t % step < HOLD as usize {
        [R, L, R][t / step] } else { 0 }).collect()
}

#[test]
fn an_fds_disk_change_reaches_the_real_frames_with_run_ahead_held_off() {
    use crate::fds_disk::{DiskAction, Drive, FdsCore, GAP, HOLD};
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    assert!(!game.change_disk(DiskAction::NextSide), "not an FDS game");
    game.fds = Some(Drive::new(FdsCore::Fceumm, 2));
    for _ in 0..5 {
        assert!(game.advance(0, false, false));
        game.prepare_runahead(0, false, 2);
    }
    assert_eq!(calls.lock().unwrap().predicted.len(), 10);
    assert!(game.change_disk(DiskAction::NextSide));
    assert!(!game.change_disk(DiskAction::NextSide), "one change at a time");
    assert!(!game.change_disk(DiskAction::SwitchDisk), "a one-disk game");
    let len = (3 * (HOLD + GAP)) as usize;
    for t in 0..len {
        assert!(game.advance(0, false, false));
        game.prepare_runahead(0, false, 2);
        // Until the last frame of the change has run, the real frame shows.
        assert_eq!(game.runahead_video.is_empty(), t + 1 < len, "frame +{t}");
    }
    let calls = calls.lock().unwrap();
    assert_eq!(&calls.real_input[5..], &fds_expected(len)[..]);
    // Run-Ahead came back only after the change: no speculative frame
    // ever saw a press, and the buttons are the player's again.
    assert_eq!(&calls.predicted[10..], &[0, 0]);
    assert!(game.fds.as_ref().is_some_and(|d| !d.busy(game.frame_count)));
}

#[test]
fn preemptive_frames_sit_out_an_fds_disk_change() {
    use crate::fds_disk::{DiskAction, Drive, FdsCore, GAP, HOLD};
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    game.fds = Some(Drive::new(FdsCore::Nestopia, 4));
    game.set_preemptive_frames(2);
    for _ in 0..5 { assert!(game.advance(0, false, false)); }
    assert!(game.change_disk(DiskAction::SwitchDisk));
    // The player presses A mid-change: no window is replayed.
    for t in 0..(HOLD + GAP) {
        let a = if t >= 3 { ButtonMask::A } else { 0 };
        assert!(game.advance(a, false, false));
    }
    {
        let calls = calls.lock().unwrap();
        assert!(calls.predicted.is_empty(), "no replay during the change");
        // Nestopia's Switch Disk: R alone, with the player's A on top.
        assert_eq!(calls.real_input[5], crate::fds_disk::R);
        assert_eq!(calls.real_input[5 + 3], crate::fds_disk::R | ButtonMask::A);
        assert_eq!(calls.real_input[5 + HOLD as usize], ButtonMask::A);
    }
    // Afterwards the window refills, then replays on the next change.
    for _ in 0..3 { assert!(game.advance(ButtonMask::A, false, false)); }
    assert!(calls.lock().unwrap().predicted.is_empty());
    assert!(game.advance(0, false, false));
    assert_eq!(calls.lock().unwrap().predicted, vec![0, 0]);
}

#[test]
fn a_state_load_or_rewind_cancels_an_fds_disk_change() {
    use crate::fds_disk::{DiskAction, Drive, FdsCore};
    let root = tempfile::tempdir().unwrap();
    let (mut game, calls) = session(root.path(), Failure::None);
    game.fds = Some(Drive::new(FdsCore::Fceumm, 2));
    for _ in 0..3 { assert!(game.advance(0, false, false)); }
    assert!(game.change_disk(DiskAction::NextSide));
    assert!(game.advance(0, false, false));
    assert_eq!(calls.lock().unwrap().real_input.last(), Some(&crate::fds_disk::R));
    game.fds.as_mut().unwrap().cancel();
    assert!(game.advance(0, false, false));
    assert_eq!(calls.lock().unwrap().real_input.last(), Some(&0));
    assert!(game.change_disk(DiskAction::NextSide), "a new change can start");
}

