#![cfg(all(target_os = "linux", feature = "test-support"))]
use slot_gfx::{gl_info, Compositor, TestEgl};

#[test]
fn es_fixture_makes_a_gles3_context() {
    let surface = TestEgl::new_es();
    // Compositor::new loads the GL function pointers through the surface.
    let _gpu = Compositor::new(&surface).unwrap();
    let info = gl_info();
    assert!(
        info.version.starts_with("OpenGL ES 3"),
        "GL_VERSION was {:?}",
        info.version
    );
}

#[test]
fn glinfo_reports_the_es_context() {
    let surface = TestEgl::new_es();
    let _gpu = Compositor::new(&surface).unwrap();
    let info = gl_info();
    assert!(!info.renderer.is_empty() && !info.vendor.is_empty());
    assert!(info.max_texture_size >= 2048);
    assert!(info.max_color_attachments >= 4);
    assert!(!info.extensions.is_empty());
    let line = info.line();
    assert!(line.starts_with("gl: version=\"OpenGL ES 3"), "{line}");
    assert!(!line.contains('\n'));
    for name in slot_gfx::KEY_EXTENSIONS {
        assert!(line.contains(&format!("{name}=")), "{name} missing: {line}");
    }
}
