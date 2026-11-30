"""Headless libretro runner: scripted input, PCM capture, screenshots."""
import ctypes as C, sys, json, numpy as np
from PIL import Image

core_path, rom, srm, script, out = sys.argv[1:6]
opts = json.loads(sys.argv[6]) if len(sys.argv) > 6 else {}
lib = C.CDLL(core_path)

class GameInfo(C.Structure):
    _fields_ = [("path", C.c_char_p), ("data", C.c_void_p), ("size", C.c_size_t), ("meta", C.c_char_p)]
class Var(C.Structure):
    _fields_ = [("key", C.c_char_p), ("value", C.c_char_p)]

ENV = C.CFUNCTYPE(C.c_bool, C.c_uint, C.c_void_p)
VID = C.CFUNCTYPE(None, C.c_void_p, C.c_uint, C.c_uint, C.c_size_t)
AS = C.CFUNCTYPE(None, C.c_int16, C.c_int16)
ASB = C.CFUNCTYPE(C.c_size_t, C.POINTER(C.c_int16), C.c_size_t)
IP = C.CFUNCTYPE(None)
IS = C.CFUNCTYPE(C.c_int16, C.c_uint, C.c_uint, C.c_uint, C.c_uint)

keep = []
optvals = {k: C.c_char_p(v.encode()) for k, v in opts.items()}
sysdir = C.c_char_p(b"/tmp/gb/sys")
def env(cmd, data):
    cmd &= 0xffff
    if cmd == 15:  # GET_VARIABLE
        v = C.cast(data, C.POINTER(Var)).contents
        k = v.key.decode()
        if k in optvals: v.value = optvals[k]; return True
        return False
    if cmd == 10: return True  # SET_PIXEL_FORMAT
    if cmd in (9, 31):  # system / save dir
        C.cast(data, C.POINTER(C.c_char_p))[0] = sysdir; return True
    if cmd == 3: C.cast(data, C.POINTER(C.c_bool))[0] = True; return True
    return False
frame = {"buf": None}
def vid(d, w, h, pitch):
    if d: frame["buf"] = (C.string_at(d, h * pitch), w, h, pitch)
pcm = []
def asb(p, n):
    pcm.append(np.ctypeslib.as_array(p, shape=(n * 2,)).copy()); return n
def a1(l, r): pcm.append(np.array([l, r], dtype=np.int16))
held = set()
BTN = dict(B=0, Y=1, SELECT=2, START=3, UP=4, DOWN=5, LEFT=6, RIGHT=7, A=8)
def ist(port, dev, idx, i): return 1 if port == 0 and dev == 1 and i in held else 0
cbs = [ENV(env), VID(vid), AS(a1), ASB(asb), IP(lambda: None), IS(ist)]
keep += cbs
lib.retro_set_environment(cbs[0]); lib.retro_set_video_refresh(cbs[1])
lib.retro_set_audio_sample(cbs[2]); lib.retro_set_audio_sample_batch(cbs[3])
lib.retro_set_input_poll(cbs[4]); lib.retro_set_input_state(cbs[5])
lib.retro_init()
data = open(rom, "rb").read(); buf = C.create_string_buffer(data, len(data))
gi = GameInfo(rom.encode(), C.cast(buf, C.c_void_p), len(data), None)
assert lib.retro_load_game(C.byref(gi))
lib.retro_get_memory_data.restype = C.c_void_p; lib.retro_get_memory_size.restype = C.c_size_t
if srm != "-":
    s = open(srm, "rb").read(); p = lib.retro_get_memory_data(0); n = lib.retro_get_memory_size(0)
    C.memmove(p, s, min(n, len(s)))
    lib.retro_reset()

def shot(name):
    b, w, h, pitch = frame["buf"]
    a = np.frombuffer(b, dtype=np.uint16).reshape(h, pitch // 2)[:, :w]
    r = ((a >> 11) & 31) * 255 // 31; g = ((a >> 5) & 63) * 255 // 63; bl = (a & 31) * 255 // 31
    Image.fromarray(np.dstack([r, g, bl]).astype(np.uint8)).resize((w * 2, h * 2)).save(f"{out}_{name}.png")

import os
RA = int(os.environ.get("RUNAHEAD", "0"))
lib.retro_serialize_size.restype = C.c_size_t
def step():
    if not RA: lib.retro_run(); return
    n = lib.retro_serialize_size(); st = C.create_string_buffer(n)
    assert lib.retro_serialize(st, n)
    keep_len = len(pcm)
    for _ in range(RA): lib.retro_run()
    del pcm[keep_len:]
    assert lib.retro_unserialize(st, n)
    lib.retro_run()
marks = []
f = 0
for line in open(script):
    parts = line.split()
    if not parts or parts[0].startswith("#"): continue
    op = parts[0]
    if op == "wait":
        for _ in range(int(parts[1])): step(); f += 1
    elif op == "press":  # press BTN frames
        held.add(BTN[parts[1]])
        for _ in range(int(parts[2]) if len(parts) > 2 else 4): step(); f += 1
        held.discard(BTN[parts[1]])
    elif op == "shot": shot(parts[1])
    elif op == "mark": marks.append((parts[1], sum(len(x) for x in pcm) // 2))
a = np.concatenate(pcm)
np.save(out + "_pcm.npy", a); json.dump(marks, open(out + "_marks.json", "w"))
print("frames", f, "stereo samples", len(a) // 2, "marks", marks)
