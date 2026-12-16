# fix2 (review F2): Custom never written into shader_<sys>

- [x] settings.rs: new `koko_custom: BTreeSet<String>` (koko_key, skipped when empty). `shader_<sys>` fields keep the builtin; `shader_for` returns Custom when flagged; `set_shader_for(Custom)` sets the flag only, any other value clears it; Systems rows (47/48/49/70/73/103) step through `step_home_shader`. KOKO_AVAILABLE skip rule unchanged.
- [x] Load: a stray "custom" in shader_<sys> migrates to the flag + system default builtin; save() also cleans.
- [x] runtime.rs: setting_face reads `scoped.shader_for(..)`.
- [x] Tests: custom_never_written_into_shader_fields, an_older_loader_reads_a_custom_settings_file, stray_custom_string_migrates; existing tests moved to shader_for/set_shader_for.
- [x] Full lib run: 626 passed, 0 failed, 2 ignored.
