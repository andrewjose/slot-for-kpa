//! A panic in a frame must not take the game's save with it: a panic leaving
//! an `extern "system"` function ends the app at once. Needs panic="unwind"
//! (the default; no profile here sets "abort").

use std::panic::{catch_unwind, AssertUnwindSafe};

/// Runs `frame`. If it panics, `rescue` gets the panic's message, and its own
/// panic is contained too. True: the frame panicked and the caller must stop
/// the process, as nothing the frame touched can be trusted to go on.
pub(crate) fn run(frame: impl FnOnce(), rescue: impl FnOnce(&str)) -> bool {
    let Err(panic) = catch_unwind(AssertUnwindSafe(frame)) else { return false };
    let what = panic.downcast_ref::<&str>().copied()
        .or_else(|| panic.downcast_ref::<String>().map(String::as_str))
        .unwrap_or("unknown");
    let _ = catch_unwind(AssertUnwindSafe(|| rescue(what)));
    true
}

#[cfg(test)]
mod tests {
    use super::run;
    use std::cell::RefCell;

    #[test]
    fn a_frame_without_a_panic_is_not_rescued() {
        let mut frames = 0;
        assert!(!run(|| frames += 1, |_| panic!("rescue must not run")));
        assert_eq!(frames, 1);
    }

    #[test]
    fn an_injected_panic_reaches_the_rescue_with_the_engine_free_again() {
        // The frame holds the engine's RefCell when it panics, as draw does.
        let engine = RefCell::new(0);
        let mut heard = String::new();
        assert!(run(
            || { let _held = engine.borrow_mut(); panic!("injected {}", 7) },
            |what| {
                heard = what.to_string();
                *engine.try_borrow_mut().expect("released by unwinding") = 1;
            }));
        assert_eq!(heard, "injected 7");
        assert_eq!(*engine.borrow(), 1);
    }

    #[test]
    fn a_panic_while_saving_is_contained() {
        assert!(run(|| panic!("frame"), |_| panic!("save")));
    }
}
