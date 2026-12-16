# T3b progress (branch koko-apk)
- [x] 1 Kotlin: ShaderLibrary.kt, nativeSetShaderRoot + startup call, ShaderLibraryTest.kt. Compiled with /tmp/kc kotlinc against android stubs (/tmp/kt-t3b, not in repo); JUnit: ShaderLibraryTest (3) + a stubbed functional test (3) OK.
- [x] 2 add_koko.py + add_bios.py --koko + test_add_koko.py (11 tests OK)
- [x] 3 make-personal-apk.sh: run:<id>, draft:<tag>, file:<path>, KOKO_BUNDLE; bash -n ok; stub-gh dry runs ok. NOTE: HANDOFF.md documents no draft-release route (only checks.yml dispatch); draft: mode is my addition.
- [x] 4 test-apk.yml: publish input + PUBLISH env gate (tag check, release step, rollbacks if). YAML parses; case table verified. Never dispatched.
