# T1 progress (branch koko-conv, worktree /home/claude/wt-koko-conv)
Plan: docs/koko-runner-plan.md (sections 0,1,5,6-T1). Owns tools/fork-dev/shaders/slang/** only.
Env: KOKO_SRC=/home/claude/ext/koko-aio-slang (c175a679), out bundle /home/claude/kbundle/koko-c175a679-conv1

## Status: ALL DONE except mini-sigs (T2 fixture GLSL still placeholder)
- [x] 1 port scripts + TOOLS.md  - [x] 2 manifest+bundle  - [x] 3 render_ref+sigs+PNGs  - [x] 4 --time ratios in manifest
- [x] 5 tests (20, KOKO_SRC; 14 koko + mini skip) and compile_check 34/34  - [x] PC copy E:\Projects\slot-for-kpa\koko-bundle\{koko-c175a679-conv1,current}, goldens in ..\shader-goldens\koko
- [ ] mini sigs: when fixture GLSL is real run, per preset p in light bare mini-nofb:
  python3 tools/fork-dev/shaders/slang/render_ref.py --bundle <fixture dir> --preset p --mode-s --vp 960 640 --sig /home/claude/kbundle/mini-sigs/p-960x640.sig.json
## Commands
Bundle: python3 tools/fork-dev/shaders/slang/build_koko_bundle.py --koko /home/claude/ext/koko-aio-slang --out /home/claude/kbundle/koko-c175a679-conv1 --force
Time: GLSL_SHADERS=/home/claude/ext/glsl-shaders python3 .../render_ref.py --bundle B --time-all --vp 1920 1080 --update-manifest
Tests: cd tools/fork-dev/shaders/slang && KOKO_SRC=/home/claude/ext/koko-aio-slang python3 -m unittest test_koko_bundle -v
