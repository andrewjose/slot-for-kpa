//! Linux-only real EGL fixture for lifecycle regression tests. No window server.
use crate::{GfxError, Surface};
use libloading::Library;
use std::ffi::{c_char, c_void, CString};
use std::sync::{Mutex, MutexGuard};
type Ptr = *mut c_void;

/// Every fixture shares the process's one surfaceless `EGLDisplay`, and `eglTerminate` tears it down for
/// all of them, so tests running in parallel failed to create contexts or corrupted the heap. This counts
/// the live fixtures (only the last one terminates) and serialises set-up and tear-down.
static LIVE: Mutex<usize> = Mutex::new(0);

fn live() -> MutexGuard<'static, usize> {
    // A test that panicked during set-up must not fail every test after it.
    LIVE.lock().unwrap_or_else(|e| e.into_inner())
}

pub struct TestEgl {
    lib: Library,
    display: Ptr,
    surface: Ptr,
    context: Ptr,
}
impl Default for TestEgl {
    fn default() -> Self {
        Self::new()
    }
}

impl TestEgl {
    pub fn new() -> Self {
        let mut count_guard = live();
        unsafe {
            let lib = Library::new("libEGL.so.1").expect("Mesa EGL must be installed");
            let platform = lib
                .get::<unsafe extern "C" fn(u32, Ptr, *const isize) -> Ptr>(
                    b"eglGetPlatformDisplay\0",
                )
                .unwrap();
            let display = platform(0x31dd, std::ptr::null_mut(), std::ptr::null());
            let initialize = lib
                .get::<unsafe extern "C" fn(Ptr, *mut i32, *mut i32) -> u32>(b"eglInitialize\0")
                .unwrap();
            assert_ne!(
                initialize(display, std::ptr::null_mut(), std::ptr::null_mut()),
                0
            );
            let bind = lib
                .get::<unsafe extern "C" fn(u32) -> u32>(b"eglBindAPI\0")
                .unwrap();
            assert_ne!(bind(0x30a2), 0); // Desktop GL matches Linux compositor upload format.
            let choose = lib
                .get::<unsafe extern "C" fn(Ptr, *const i32, *mut Ptr, i32, *mut i32) -> u32>(
                    b"eglChooseConfig\0",
                )
                .unwrap();
            let attrs = [
                0x3033, 1, 0x3040, 8, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3038,
            ];
            let mut config = std::ptr::null_mut();
            let mut count = 0;
            assert_ne!(
                choose(display, attrs.as_ptr(), &mut config, 1, &mut count),
                0
            );
            assert!(count > 0);
            let create = lib
                .get::<unsafe extern "C" fn(Ptr, Ptr, Ptr, *const i32) -> Ptr>(
                    b"eglCreateContext\0",
                )
                .unwrap();
            let context = create(
                display,
                config,
                std::ptr::null_mut(),
                [0x3098, 3, 0x30fb, 3, 0x3038].as_ptr(),
            );
            assert!(!context.is_null());
            let pbuffer = lib
                .get::<unsafe extern "C" fn(Ptr, Ptr, *const i32) -> Ptr>(
                    b"eglCreatePbufferSurface\0",
                )
                .unwrap();
            let surface = pbuffer(display, config, [0x3057, 960, 0x3056, 640, 0x3038].as_ptr());
            assert!(!surface.is_null());
            let mut result = Self {
                lib,
                display,
                surface,
                context,
            };
            *count_guard += 1;
            drop(count_guard); // Drop takes the lock, should make-current panic.
            result.make_current().unwrap();
            result
        }
    }

    /// OpenGL ES 3.x surfaceless context (for ES-only shader work). `new()` stays desktop GL 3.3.
    pub fn new_es() -> Self {
        let mut count_guard = live();
        unsafe {
            let lib = Library::new("libEGL.so.1").expect("Mesa EGL must be installed");
            let platform = lib
                .get::<unsafe extern "C" fn(u32, Ptr, *const isize) -> Ptr>(
                    b"eglGetPlatformDisplay\0",
                )
                .unwrap();
            let display = platform(0x31dd, std::ptr::null_mut(), std::ptr::null());
            let initialize = lib
                .get::<unsafe extern "C" fn(Ptr, *mut i32, *mut i32) -> u32>(b"eglInitialize\0")
                .unwrap();
            assert_ne!(
                initialize(display, std::ptr::null_mut(), std::ptr::null_mut()),
                0
            );
            let bind = lib
                .get::<unsafe extern "C" fn(u32) -> u32>(b"eglBindAPI\0")
                .unwrap();
            assert_ne!(bind(0x30a0), 0); // EGL_OPENGL_ES_API
            let create = lib
                .get::<unsafe extern "C" fn(Ptr, Ptr, Ptr, *const i32) -> Ptr>(
                    b"eglCreateContext\0",
                )
                .unwrap();
            // EGL_NO_CONFIG_KHR is (EGLConfig)0: config selection fails for ES on surfaceless Mesa.
            let context = create(
                display,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                [0x3098, 3, 0x3038].as_ptr(),
            );
            assert!(!context.is_null(), "no OpenGL ES 3 context");
            let mut result = Self {
                lib,
                display,
                surface: std::ptr::null_mut(),
                context,
            };
            *count_guard += 1;
            drop(count_guard); // Drop takes the lock, should make-current panic.
            result.make_current().unwrap();
            result
        }
    }
}
impl Surface for TestEgl {
    fn make_current(&mut self) -> Result<(), GfxError> {
        let ok = unsafe {
            self.lib
                .get::<unsafe extern "C" fn(Ptr, Ptr, Ptr, Ptr) -> u32>(b"eglMakeCurrent\0")
                .unwrap()(self.display, self.surface, self.surface, self.context)
        };
        if ok != 0 {
            Ok(())
        } else {
            Err(GfxError::Context("test make-current failed".into()))
        }
    }
    fn window_size(&self) -> (u32, u32) {
        (960, 640)
    }
    fn swap(&mut self) -> Result<(), GfxError> {
        Ok(())
    }
    fn proc_address(&self, name: &str) -> *const c_void {
        let name = CString::new(name).unwrap();
        unsafe {
            self.lib
                .get::<unsafe extern "C" fn(*const c_char) -> *const c_void>(b"eglGetProcAddress\0")
                .unwrap()(name.as_ptr())
        }
    }
}
impl Drop for TestEgl {
    fn drop(&mut self) {
        let mut count_guard = live();
        *count_guard -= 1;
        unsafe {
            self.lib
                .get::<unsafe extern "C" fn(Ptr, Ptr, Ptr, Ptr) -> u32>(b"eglMakeCurrent\0")
                .unwrap()(
                self.display,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            );
            self.lib
                .get::<unsafe extern "C" fn(Ptr, Ptr) -> u32>(b"eglDestroyContext\0")
                .unwrap()(self.display, self.context);
            self.lib
                .get::<unsafe extern "C" fn(Ptr, Ptr) -> u32>(b"eglDestroySurface\0")
                .unwrap()(self.display, self.surface);
            if *count_guard == 0 {
                self.lib
                    .get::<unsafe extern "C" fn(Ptr) -> u32>(b"eglTerminate\0")
                    .unwrap()(self.display);
            }
        }
    }
}
