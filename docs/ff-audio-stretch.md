# Fast Forward sound at normal pitch

## Plain language
With Fast Forward Sound set to On, some devices (the Odin 3 is one) could only
play the sped-up sound squeaky and high. slot. now shortens the sound itself, so
it stays at its normal pitch. Devices that already did this through Android are
unchanged. Fast Forward Sound is still Off on a new install, and with it Off
nothing changes. Sound gets rougher above about 4x.

## For engineers
A game core produces audio one frame at a time. At 3x, three frames of samples
arrive in the time one frame takes to play, so something has to make the stream
three times shorter. Playing it at three times the sample rate does that but
raises the pitch. Android can time-stretch a stream (`PlaybackParams.setSpeed`
with pitch 1.0), but some devices refuse.

slot.'s replacement is WSOLA: cut the input into 20 ms windows, take them `speed`
times further apart than they are written out, and cross-fade neighbours. Pasting
windows blindly would break the waveform, so each one may move by up to 5 ms to
where it best continues the previous one. The work is a small correlation search
about 100 times a second, on buffers allocated once.

The stretch runs in the Rust runtime just before samples enter the queue that
Kotlin's audio thread drains. The audio track stays at 1x.

| Mode | When | Track | Queue |
|---|---|---|---|
| 0 muted | Android refused both stretch and raised rate | 1x | nothing while fast |
| 1 Android | Android accepts the stretch | stretches | raw |
| 2 raised pitch | slot's stretch overran | rate x speed | raw |
| 3 slot | Android refused the stretch | 1x | stretched |

## Deep technical
- `crates/slot-android/src/audio_stretch.rs`: `Stretcher`. Hop = rate/100 frames
  rounded up to a multiple of 4; periodic Hann window of two hops (sums to 1);
  search +/- rate/200 frames. Coarse search on L+R block-averaged by 4, score
  `dot * |dot| / energy` against the natural continuation of the previous
  segment, then a +/-3 frame refinement on the full-rate mono sum (every other
  frame). Speed clamped to 1.25..6.0 and read per queued frame from
  `AUDIO_SPEED_PERMILLE`. Ties and silence keep the nominal position.
- `runtime.rs`: the stretcher is applied to committed PCM only (after the
  RetroArch-pacing resampler, before `enqueue_pcm_bounded`, limit 96 000
  shorts). Speculative Run-Ahead audio never reaches it. It is reset by the first
  frame that is not fast or not in mode 3, and rebuilt when the rate changes.
- Overrun: two drops from the queue within 1 s latch `SLOT_STRETCH_OVERRUN`.
- JNI: `nativeFastAudioMode(mode): Boolean` sets the mode (the queue is cleared
  on a change) and returns the overrun latch; `nativeFastAudioSupported(bool)`
  stays as a wrapper (modes 1 and 0). `MainActivity` asks each loop while slot's
  stretch is playing, then drops to mode 2 for the rest of that audio worker.
- Debug Log: `FF audio: speed=3.0x, slot stretch`.
- The stretched track is the ordinary (not low-latency) one Fast Forward already
  recreates. NR 7.4 (keeping the low-latency track) was not built.

## Not verified
Nothing has been heard on a device. Check 2x, 3x, 4x and 6x on an Odin 3 with a
GBA and a SNES game: normal pitch, no crackle, no growing delay after 60 s.
