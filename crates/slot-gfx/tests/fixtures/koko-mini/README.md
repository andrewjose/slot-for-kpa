# koko-mini fixture

Hand-written 3-pass chain in the exact SPIRV-Cross GLSL ES 300 shape of the converted
koko-aio stages (std140 `UBO` block + `struct Push` / `uniform Push params;`), used by
`tests/koko_runner.rs` and by T1's Python reference renderer (`render_ref.py`) for the
`expected/*.sig.json` signatures.

- p0 `accum` (alias p0): RGBA16F, feedback, mip chain; writes `mix(Source, p0Feedback, 0.5) * 1.5` (steady state 3x the input, values > 1).
- p1 `up2` (alias p1): source x2, linear mirrored with mipmap_input; reads `p0` via `textureLod(..., 1.0)`.
- p2 `final` (alias p2): viewport, RGBA8; reads Source, p0, lut1 (blank 1x1), uses FinalViewportSize and `FrameCount & 1u`.

Every UBO/push member is used so a wrong offset, size or semantic changes the picture.
Regenerate: `python3 tools/gen_glsl.py glsl/std && python3 tools/update_manifest.py .`
(the second updates files[], sha256 and the Mode S force list).
