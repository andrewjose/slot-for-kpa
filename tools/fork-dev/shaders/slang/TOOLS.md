# koko converter toolchain (pinned)

Ubuntu 24.04 (or WSL Ubuntu 24.04), exactly:

    apt-get install glslang-tools=15.1.0-2~ubuntu0.24.04.2 spirv-cross=2021.01.15+1.3.239.0-1build1 \
        python3-numpy python3-pil libegl1 libgles2 libgl1-mesa-dri

`build_koko_bundle.py` records `glslangValidator --version` (15.1.0) and `spirv-cross --revision` (2021.01.15) in
`manifest.json` (`generator`) and `NOTICE.txt`. Other versions change the GLSL text: re-record the goldens.
Reference renders were made on Mesa 25.2.8 llvmpipe (GLES 3.2). Python 3.13, numpy 2.5, Pillow 13. `--time` also needs `GLSL_SHADERS=<libretro/glsl-shaders clone>` (crt-pi baseline).

## Commands

    # bundle (needs a clean clone of koko-aio-slang at the pinned commit)
    python3 build_koko_bundle.py --koko /path/koko-aio-slang --out /path/koko-c175a679-conv1 --force
    # ES 3.00 compile/link/UBO-layout check of all 34 programs
    python3 compile_check.py /path/koko-c175a679-conv1
    # reference render (Mode S) + signature
    python3 render_ref.py --bundle B --preset slotmask --mode-s --vp 960 640 --png out.png --sig out.sig.json
    # tests (the koko ones skip without KOKO_SRC)
    KOKO_SRC=/path/koko-aio-slang python3 -m unittest test_koko_bundle -v

Nothing produced from koko (GLSL, sources, images, bundles) may be committed to the slot repo.
