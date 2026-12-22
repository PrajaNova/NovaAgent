#[cfg(target_os = "android")]
pub(crate) fn info(msg: &str) {
    use std::ffi::{c_char, c_int, CString};

    const ANDROID_LOG_INFO: c_int = 4;
    const TAG: &[u8] = b"NovaLlama\0";

    extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    let c_msg = CString::new(msg).unwrap_or_else(|_| {
        // Interior NUL bytes are removed above, so CString::new cannot fail.
        CString::new(msg.replace('\0', " ")).unwrap()
    });
    unsafe {
        __android_log_write(ANDROID_LOG_INFO, TAG.as_ptr().cast(), c_msg.as_ptr());
    }
}

#[cfg(not(target_os = "android"))]
pub(crate) fn info(msg: &str) {
    eprintln!("[NovaLlama] {msg}");
}
