"""Locates tooling/shader-survey/gles.py (ctypes EGL/GLES loader) relative to this repo; no absolute paths."""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SURVEY = os.path.normpath(os.path.join(HERE, "..", "..", "..", "..", "tooling", "shader-survey"))
if SURVEY not in sys.path:
    sys.path.insert(0, SURVEY)
import gles  # noqa: E402,F401
