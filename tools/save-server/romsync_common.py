"""Shared ROM Sync helpers (docs/rom-sync-spec). Stdlib only, Python 3.8+, offline.

Sections (each work package keeps to its own delimited section):
  # ---- hash ----    WP-1: content hash (sha256 / samp1) per 10-server.md section 4.1
  # ---- ignore ----  WP-4 adds the ignore engine here later
"""
import hashlib
import os

# ---- hash ----------------------------------------------------------------------------------
FULL_HASH_MAX = 64 * 1024 * 1024  # files of at most this many bytes get a full sha256 (D1)
SAMPLE_BLOCK = 65536
SAMPLE_COUNT = 16
SAMP1_TAG = b"slot-samp1\x00"


def samp1_offsets(size):
    """Offsets of the 16 sampled blocks of a file of `size` bytes (size > FULL_HASH_MAX)."""
    span = size - SAMPLE_BLOCK
    return [(i * span) // (SAMPLE_COUNT - 1) for i in range(SAMPLE_COUNT)]


def samp1_hex(size, read_at):
    """samp1 of a file: read_at(offset, n) -> bytes. Returns 64 hex chars."""
    h = hashlib.sha256()
    h.update(SAMP1_TAG)
    h.update(size.to_bytes(8, "big"))
    for off in samp1_offsets(size):
        block = read_at(off, SAMPLE_BLOCK)
        if len(block) != SAMPLE_BLOCK:
            raise ValueError("short read")
        h.update(block)
    return h.hexdigest()


def hash_open_file(fh, size):
    """Content hash of an open binary file of `size` bytes: 'sha256:<hex>' or 'samp1:<hex>'."""
    if size <= FULL_HASH_MAX:
        h = hashlib.sha256()
        fh.seek(0)
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
        return "sha256:" + h.hexdigest()

    def read_at(off, n):
        fh.seek(off)
        return fh.read(n)

    return "samp1:" + samp1_hex(size, read_at)


def hash_file(path):
    """Hash a file on disk. Returns (hash, size, mtime_ns), the size and mtime taken from the open
    handle before reading, so they describe the file the hash was computed from.
    Raises OSError (also for a file that shrank while being sampled)."""
    with open(path, "rb") as fh:
        st = os.fstat(fh.fileno())
        try:
            digest = hash_open_file(fh, st.st_size)
        except ValueError as e:
            raise OSError(str(e))
    return digest, st.st_size, st.st_mtime_ns


def rom_etag(digest, size, mtime_ns):
    """Strong ETag for a ROM file (D2): small = "sha256-<hex>", large = "samp1-<hex>-<size>-<mtime_ns>"."""
    algo, _, hexd = digest.partition(":")
    if algo == "sha256":
        return '"sha256-%s"' % hexd
    return '"samp1-%s-%d-%d"' % (hexd, size, mtime_ns)
# ---- end hash ------------------------------------------------------------------------------
