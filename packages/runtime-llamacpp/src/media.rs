//! Projector (mmproj) support through `nova_chat`'s media API: images and audio in, speech out.

use std::ffi::{c_char, CString};
use std::ptr;

use nova_types::Speech;

use crate::chat::take_err;
use crate::ffi;

/// Most tokens one image may take (owner design 2026-12-24: 64 misread a receipt, 256 read it).
pub(crate) const IMAGE_MAX_TOKENS: i32 = 256;

pub(crate) struct NativeMedia {
    ptr: *mut ffi::nova_media,
}

// Safety: used only while holding LlamaRuntime's Mutex, like the model and context.
unsafe impl Send for NativeMedia {}

fn c_string(s: &str, what: &str) -> Result<CString, String> {
    CString::new(s).map_err(|_| format!("{what} contains a NUL byte"))
}

impl NativeMedia {
    pub(crate) fn new(
        model: *const ffi::llama_model,
        mmproj: &str,
        threads: i32,
    ) -> Result<Self, String> {
        let path = c_string(mmproj, "projector path")?;
        let mut err: *mut c_char = ptr::null_mut();
        let ptr = unsafe {
            ffi::nova_media_init(model, path.as_ptr(), threads, IMAGE_MAX_TOKENS, &mut err)
        };
        if ptr.is_null() {
            return Err(take_err(err, "nova_media_init failed"));
        }
        Ok(Self { ptr })
    }

    /// Evaluates `tail` (from the first marker on) with `media` on seq 0 from `n_past`; returns the new position.
    pub(crate) fn eval(
        &self,
        ctx: *mut ffi::llama_context,
        tail: &str,
        media: &[String],
        n_past: i32,
        n_batch: i32,
    ) -> Result<i32, String> {
        let tail = c_string(tail, "prompt")?;
        let paths: Vec<CString> = media
            .iter()
            .map(|p| c_string(p, "media path"))
            .collect::<Result<_, _>>()?;
        let ptrs: Vec<*const c_char> = paths.iter().map(|p| p.as_ptr()).collect();
        let mut out = 0i32;
        let mut err: *mut c_char = ptr::null_mut();
        let rc = unsafe {
            ffi::nova_media_eval(
                self.ptr,
                ctx,
                tail.as_ptr(),
                ptrs.as_ptr(),
                ptrs.len(),
                n_past,
                n_batch,
                &mut out,
                &mut err,
            )
        };
        if rc != 0 {
            return Err(take_err(err, "nova_media_eval failed"));
        }
        Ok(out)
    }

    pub(crate) fn speak(
        &self,
        ctx: *mut ffi::llama_context,
        text: &str,
        voice: &str,
    ) -> Result<Speech, String> {
        let text = c_string(text, "text")?;
        let voice = c_string(voice, "voice")?;
        let mut pcm: *mut f32 = ptr::null_mut();
        let mut n = 0usize;
        let mut rate = 0i32;
        let mut err: *mut c_char = ptr::null_mut();
        let rc = unsafe {
            ffi::nova_media_speak(
                self.ptr,
                ctx,
                text.as_ptr(),
                voice.as_ptr(),
                &mut pcm,
                &mut n,
                &mut rate,
                &mut err,
            )
        };
        if rc != 0 {
            return Err(take_err(err, "nova_media_speak failed"));
        }
        let samples = unsafe {
            let s = std::slice::from_raw_parts(pcm, n).to_vec();
            ffi::nova_free_pcm(pcm);
            s
        };
        Ok(Speech {
            sample_rate: rate.max(0) as u32,
            samples,
        })
    }
}

impl Drop for NativeMedia {
    fn drop(&mut self) {
        unsafe { ffi::nova_media_free(self.ptr) };
    }
}
