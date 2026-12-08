"""Surfaceless Mesa EGL GLES context via ctypes; compile shaders like RetroArch's GLSL driver."""
import ctypes as C
egl = C.CDLL("libEGL.so.1"); gles = C.CDLL("libGLESv2.so.2")
vp = C.c_void_p
egl.eglGetPlatformDisplay.restype = vp; egl.eglGetPlatformDisplay.argtypes=[C.c_uint, vp, vp]
egl.eglInitialize.argtypes=[vp, vp, vp]
egl.eglChooseConfig.argtypes=[vp, vp, vp, C.c_int, vp]
egl.eglCreateContext.restype=vp; egl.eglCreateContext.argtypes=[vp, vp, vp, vp]
egl.eglMakeCurrent.argtypes=[vp, vp, vp, vp]
egl.eglBindAPI.argtypes=[C.c_uint]
gles.glGetString.restype=C.c_char_p
gles.glCreateShader.restype=C.c_uint
gles.glShaderSource.argtypes=[C.c_uint, C.c_int, vp, vp]
gles.glGetShaderInfoLog.argtypes=[C.c_uint, C.c_int, vp, C.c_char_p]
gles.glGetProgramInfoLog.argtypes=[C.c_uint, C.c_int, vp, C.c_char_p]
gles.glBindAttribLocation.argtypes=[C.c_uint, C.c_uint, C.c_char_p]
def ia(*v): return (C.c_int*len(v))(*v)
def context(major=3, minor=0):
    d = egl.eglGetPlatformDisplay(0x31DD, None, None)
    assert egl.eglInitialize(d, None, None)
    assert egl.eglBindAPI(0x30A0)
    cfg = vp(); n = C.c_int()
    bit = 0x40 if major >= 3 else 0x4
    if not (egl.eglChooseConfig(d, ia(0x3040, bit, 0x3038), C.byref(cfg), 1, C.byref(n)) and n.value):
        cfg = vp()  # EGL_KHR_no_config_context
    ctx = egl.eglCreateContext(d, cfg, None, ia(0x3098, major, 0x30FB, minor, 0x3038))
    assert ctx, "context"
    assert egl.eglMakeCurrent(d, None, None, ctx)
    return gles.glGetString(0x1F02).decode(), gles.glGetString(0x8B8C).decode(), gles.glGetString(0x1F01).decode()
def _log(get_iv, get_log, obj):
    n = C.c_int(); get_iv(obj, 0x8B84, C.byref(n))
    b = C.create_string_buffer(max(n.value, 1)); get_log(obj, n.value, None, b)
    return b.value.decode(errors="replace")
def compile_stage(kind, src):
    s = gles.glCreateShader(kind)
    bs = src.encode(); arr = (C.c_char_p*1)(bs)
    gles.glShaderSource(s, 1, arr, None); gles.glCompileShader(s)
    ok = C.c_int(); gles.glGetShaderiv(s, 0x8B81, C.byref(ok))
    if not ok.value:
        l = _log(gles.glGetShaderiv, gles.glGetShaderInfoLog, s); gles.glDeleteShader(s); return None, l
    return s, ""
def retroarch_source(program, stage, alias_define="", es3=True):
    """Mirror RetroArch gl_glsl_compile_shader for HAVE_OPENGLES."""
    version = ""
    i = program.find("#version")
    if i >= 0:
        j = program.find("\n", i)
        num = "".join(ch for ch in program[i+8:j].strip().split()[0] if ch.isdigit()) or "0"
        v = int(num)
        version = "#version 100\n" if v < 130 else ("#version 300 es\n" if es3 else "#version 100\n")
        program = program[j+1:] if j >= 0 else ""
    define = f"#define {stage}\n#define PARAMETER_UNIFORM\n"
    return version + define + alias_define + program
def build(program, alias_define="", es3=True):
    vs, vl = compile_stage(0x8B31, retroarch_source(program, "VERTEX", alias_define, es3))
    if vs is None: return False, "VS: " + vl
    fs, fl = compile_stage(0x8B30, retroarch_source(program, "FRAGMENT", alias_define, es3))
    if fs is None: gles.glDeleteShader(vs); return False, "FS: " + fl
    p = gles.glCreateProgram(); gles.glAttachShader(p, vs); gles.glAttachShader(p, fs)
    for k, name in enumerate([b"VertexCoord", b"TexCoord", b"Color", b"LUTTexCoord"]):
        gles.glBindAttribLocation(p, k, name)
    gles.glLinkProgram(p)
    ok = C.c_int(); gles.glGetProgramiv(p, 0x8B82, C.byref(ok))
    l = "" if ok.value else _log(gles.glGetProgramiv, gles.glGetProgramInfoLog, p)
    gles.glDeleteShader(vs); gles.glDeleteShader(fs); gles.glDeleteProgram(p)
    return bool(ok.value), ("LINK: " + l if l else "")
if __name__ == "__main__":
    print(context(3, 0))
