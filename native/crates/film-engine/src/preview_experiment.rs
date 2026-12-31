//! Process-local only. The bench switches between drained sessions. Production
//! never calls the setter, and export jobs never consult these options.
use std::sync::atomic::{AtomicU32, Ordering};

const ALL: u32 = 127;
static MODE: AtomicU32 = AtomicU32::new(ALL);

#[cfg(test)]
std::thread_local! { static TEST: std::cell::Cell<Option<u32>> = const { std::cell::Cell::new(None) }; }

#[cfg(test)]
pub(crate) fn with_mask<T>(mask: u32, f: impl FnOnce() -> T) -> T {
    assert!(mask <= ALL);
    struct Reset(Option<u32>);
    impl Drop for Reset {
        fn drop(&mut self) { TEST.set(self.0); }
    }
    let _reset = Reset(TEST.replace(Some(mask)));
    f()
}

fn enabled(bit: u32) -> bool {
    #[cfg(test)]
    if let Some(mode) = TEST.get() { return mode & bit != 0; }
    MODE.load(Ordering::Acquire) & bit != 0
}
// Isolate the combined preview changes without turning off the shipping
// v18 planning, admission or dual-filter paths in the control arm.
pub(crate) fn unified() -> bool { enabled(64) && v18() }
pub(crate) fn v18() -> bool { enabled(32) }
pub(crate) fn geometry() -> bool { enabled(1) }
pub(crate) fn transport() -> bool { enabled(2) }
pub(crate) fn fields() -> bool { enabled(4) }
pub(crate) fn hd() -> bool { enabled(8) }
pub(crate) fn scheduling() -> bool { enabled(16) }

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_filmroom_PreviewExperiment_nativeSelect(
    _: jni::JNIEnv, _: jni::objects::JObject, mask: jni::sys::jint,
) -> jni::sys::jint {
    if mask as u32 > ALL { return -1; }
    MODE.swap(mask as u32, Ordering::AcqRel) as i32
}

#[test]
fn independent_arms_restore_even_after_unwind() {
    with_mask(31, || assert!(!v18() && geometry() && transport() && fields() && hd() && scheduling()));
    assert!(v18() && unified());
    with_mask(63, || assert!(v18() && !unified() && geometry() && scheduling()));
    with_mask(64, || assert!(!unified()));
    with_mask(0, || {
        assert!(!geometry() && !transport() && !fields() && !hd() && !scheduling());
        let result = std::panic::catch_unwind(|| with_mask(4, || {
            assert!(fields() && !geometry() && !transport() && !hd());
            panic!("cancel trial");
        }));
        assert!(result.is_err() && !fields());
        with_mask(24, || assert!(hd() && scheduling() && !transport() && !fields() && !geometry()));
        assert!(!hd());
    });
    assert!(geometry() && transport() && fields() && hd() && scheduling());
}
