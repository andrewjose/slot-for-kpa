//! Shared by the koko tests: the plan 5.1 test frame (identical to T1's
//! render_ref.py), the golden signature (identical to sig.py) and a tiny PNG
//! writer for looking at Rust output.
#![allow(dead_code)]

pub const W: u32 = 256;
pub const H: u32 = 224;

/// Plan 5.1 test frame, RGB, row 0 = top.
pub fn test_frame_rgb(w: u32, h: u32) -> Vec<u8> {
    let (w, h) = (w as usize, h as usize);
    let mut a = vec![0u8; w * h * 3];
    let mut set = |x: usize, y: usize, c: [u8; 3]| {
        if x < w && y < h {
            a[(y * w + x) * 3..(y * w + x) * 3 + 3].copy_from_slice(&c);
        }
    };
    let pal = [[0, 0, 0], [255, 255, 255], [228, 0, 88], [0, 120, 248], [0, 184, 0], [248, 184, 0], [104, 68, 252], [252, 160, 68]];
    for (k, c) in pal.iter().enumerate() {
        for y in 8..56 {
            for x in 8 + 30 * k..8 + 30 * k + 26 {
                set(x, y, *c);
            }
        }
    }
    // np.linspace(0, 255, w).astype(uint8): truncation of the exact float.
    for y in 64..96 {
        for x in 0..w {
            let g = (x as f64 * 255.0 / (w - 1) as f64) as u8;
            set(x, y, [g, g, g]);
        }
    }
    for y in (104..160).step_by(2) {
        for x in 8..120 {
            set(x, y, [255; 3]);
        }
    }
    for y in 104..160.min(h) {
        for x in 136..248.min(w) {
            let v = (((y / 4 + x / 4) % 2) * 255) as u8;
            set(x, y, [v; 3]);
        }
    }
    a
}

/// The test frame as libretro XRGB8888 (B, G, R, X bytes) for `upload_game_sized`.
pub fn test_frame_xrgb() -> Vec<u8> {
    rgb_to_xrgb(&test_frame_rgb(W, H))
}

pub fn rgb_to_xrgb(rgb: &[u8]) -> Vec<u8> {
    rgb.chunks_exact(3).flat_map(|p| [p[2], p[1], p[0], 255]).collect()
}

pub fn flat_xrgb(w: u32, h: u32, rgb: [u8; 3]) -> Vec<u8> {
    [rgb[2], rgb[1], rgb[0], 255].repeat((w * h) as usize)
}

pub fn rgba_to_rgb(rgba: &[u8]) -> Vec<u8> {
    rgba.chunks_exact(4).flat_map(|p| [p[0], p[1], p[2]]).collect()
}

#[derive(Debug, Clone, PartialEq)]
pub struct Sig {
    pub size: [usize; 2],
    pub blocks: Vec<[f64; 3]>,
    pub row_luma: Vec<f64>,
    pub col_luma: Vec<f64>,
    pub mean: f64,
}

fn luma(p: &[u8]) -> f64 {
    p[0] as f64 * 0.299 + p[1] as f64 * 0.587 + p[2] as f64 * 0.114
}

/// sig.py: 32x24 block RGB means, centre-50% row/column luma profiles, mean.
pub fn sig(rgb: &[u8], w: usize, h: usize) -> Sig {
    let px = |x: usize, y: usize| &rgb[(y * w + x) * 3..(y * w + x) * 3 + 3];
    let mut blocks = Vec::with_capacity(32 * 24);
    for by in 0..24 {
        let y0 = h * by / 24;
        let y1 = (h * (by + 1) / 24).max(y0 + 1);
        for bx in 0..32 {
            let x0 = w * bx / 32;
            let x1 = (w * (bx + 1) / 32).max(x0 + 1);
            let mut s = [0.0; 3];
            for y in y0..y1 {
                for x in x0..x1 {
                    let p = px(x, y);
                    for c in 0..3 {
                        s[c] += p[c] as f64;
                    }
                }
            }
            let n = ((y1 - y0) * (x1 - x0)) as f64;
            blocks.push(s.map(|v| v / n));
        }
    }
    let row_luma = (0..h).map(|y| (w / 4..w - w / 4).map(|x| luma(px(x, y))).sum::<f64>() / (w - 2 * (w / 4)) as f64).collect();
    let col_luma = (0..w).map(|x| (h / 4..h - h / 4).map(|y| luma(px(x, y))).sum::<f64>() / (h - 2 * (h / 4)) as f64).collect();
    let mean = rgb.iter().map(|v| *v as f64).sum::<f64>() / rgb.len() as f64;
    Sig { size: [w, h], blocks, row_luma, col_luma, mean }
}

pub fn read_sig(path: &std::path::Path) -> Sig {
    let text = std::fs::read_to_string(path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
    let v: serde_json::Value = serde_json::from_str(&text).unwrap();
    let f = |x: &serde_json::Value| x.as_f64().unwrap();
    Sig {
        size: [v["size"][0].as_u64().unwrap() as usize, v["size"][1].as_u64().unwrap() as usize],
        blocks: v["blocks"].as_array().unwrap().iter().map(|b| [f(&b[0]), f(&b[1]), f(&b[2])]).collect(),
        row_luma: v["row_luma"].as_array().unwrap().iter().map(f).collect(),
        col_luma: v["col_luma"].as_array().unwrap().iter().map(f).collect(),
        mean: f(&v["mean"]),
    }
}

/// Max abs differences (blocks, rows, cols, mean), 0..255 scale.
pub fn diff(a: &Sig, b: &Sig) -> [f64; 4] {
    assert_eq!(a.size, b.size, "signature sizes differ");
    let m = |x: &[f64], y: &[f64]| x.iter().zip(y).map(|(p, q)| (p - q).abs()).fold(0.0, f64::max);
    let blocks = a.blocks.iter().zip(&b.blocks)
        .map(|(p, q)| (0..3).map(|c| (p[c] - q[c]).abs()).fold(0.0, f64::max)).fold(0.0, f64::max);
    [blocks, m(&a.row_luma, &b.row_luma), m(&a.col_luma, &b.col_luma), (a.mean - b.mean).abs()]
}

pub const TOL: [f64; 4] = [2.0, 3.0, 3.0, 1.0];

pub fn within(d: [f64; 4]) -> bool {
    d.iter().zip(TOL).all(|(x, t)| *x <= t)
}

fn crc32(data: &[u8]) -> u32 {
    let mut c = 0xFFFF_FFFFu32;
    for &b in data {
        c ^= b as u32;
        for _ in 0..8 {
            c = if c & 1 != 0 { 0xEDB8_8320 ^ (c >> 1) } else { c >> 1 };
        }
    }
    !c
}

/// Uncompressed (stored-deflate) RGB PNG, row 0 = top.
pub fn write_png(path: &std::path::Path, w: usize, h: usize, rgb: &[u8]) {
    let mut raw = Vec::with_capacity(h * (w * 3 + 1));
    for y in 0..h {
        raw.push(0);
        raw.extend_from_slice(&rgb[y * w * 3..(y + 1) * w * 3]);
    }
    let mut z = vec![0x78, 0x01];
    for (i, chunk) in raw.chunks(65535).enumerate() {
        let last = (i + 1) * 65535 >= raw.len();
        z.push(last as u8);
        z.extend_from_slice(&(chunk.len() as u16).to_le_bytes());
        z.extend_from_slice(&(!(chunk.len() as u16)).to_le_bytes());
        z.extend_from_slice(chunk);
    }
    let (mut a, mut b) = (1u32, 0u32);
    for &x in &raw {
        a = (a + x as u32) % 65521;
        b = (b + a) % 65521;
    }
    z.extend_from_slice(&((b << 16) | a).to_be_bytes());
    let mut out = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    let mut chunk = |kind: &[u8], data: &[u8]| {
        out.extend_from_slice(&(data.len() as u32).to_be_bytes());
        let mut c = kind.to_vec();
        c.extend_from_slice(data);
        out.extend_from_slice(&c);
        out.extend_from_slice(&crc32(&c).to_be_bytes());
    };
    let mut ihdr = Vec::new();
    ihdr.extend_from_slice(&(w as u32).to_be_bytes());
    ihdr.extend_from_slice(&(h as u32).to_be_bytes());
    ihdr.extend_from_slice(&[8, 2, 0, 0, 0]);
    chunk(b"IHDR", &ihdr);
    chunk(b"IDAT", &z);
    chunk(b"IEND", &[]);
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    std::fs::write(path, out).unwrap();
}
