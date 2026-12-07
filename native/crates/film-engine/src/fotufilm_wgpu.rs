//! C ABI used by the native Fotufilm AOT host.
use crate::mobile::full_chain_gpu;
use spektrafilm_gpu::wgpu_backend::{
    fotufilm::{Buffer, Pipeline},
    WgpuBackend,
};
use std::ffi::{c_char, CStr};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::{ptr, slice, str};

fn guarded<T>(run: impl FnOnce(&WgpuBackend) -> Option<T>) -> Option<T> {
    catch_unwind(AssertUnwindSafe(|| run(full_chain_gpu()?)))
        .ok()
        .flatten()
}

#[unsafe(no_mangle)]
extern "C" fn filmroom_fotu_gpu_available() -> bool {
    guarded(|gpu| gpu.is_healthy().then_some(())).is_some()
}

#[unsafe(no_mangle)]
extern "C" fn filmroom_fotu_gpu_allocate(bytes: u64) -> *mut Buffer {
    guarded(|gpu| gpu.fotu_allocate(bytes).map(|b| Box::into_raw(Box::new(b))))
        .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_free(buffer: *mut Buffer) {
    if !buffer.is_null() {
        drop(unsafe { Box::from_raw(buffer) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_write(
    buffer: *const Buffer,
    data: *const u8,
    size: usize,
) -> bool {
    guarded(|gpu| {
        gpu.fotu_write(unsafe { buffer.as_ref()? }, unsafe {
            slice::from_raw_parts(data, size)
        })
    })
    .is_some()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_read(
    buffer: *const Buffer,
    data: *mut u8,
    size: usize,
) -> bool {
    guarded(|gpu| {
        gpu.fotu_read(unsafe { buffer.as_ref()? }, unsafe {
            slice::from_raw_parts_mut(data, size)
        })
    })
    .is_some()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_compile(
    code: *const u8,
    size: usize,
    entry: *const c_char,
    threads: *const [u32; 3],
    shared: u32,
    uniforms: bool,
) -> *mut Pipeline {
    guarded(|gpu| {
        let code = str::from_utf8(unsafe { slice::from_raw_parts(code, size) }).ok()?;
        let entry = unsafe { CStr::from_ptr(entry) }.to_str().ok()?;
        gpu.fotu_pipeline(code, entry, unsafe { *threads }, shared, uniforms)
            .map(|p| Box::into_raw(Box::new(p)))
    })
    .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_release_pipeline(pipeline: *mut Pipeline) {
    if !pipeline.is_null() {
        drop(unsafe { Box::from_raw(pipeline) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn filmroom_fotu_gpu_dispatch(
    pipeline: *const Pipeline,
    buffers: *const *const Buffer,
    count: usize,
    uniforms: *const u32,
    word_count: usize,
    groups: *const [u32; 3],
) -> bool {
    if count == 0 {
        return false;
    }
    guarded(|gpu| {
        let buffers = unsafe { slice::from_raw_parts(buffers, count) }
            .iter()
            .map(|p| unsafe { p.as_ref() })
            .collect::<Option<Vec<_>>>()?;
        let uniforms = if word_count == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(uniforms, word_count) }
        };
        gpu.fotu_dispatch(unsafe { pipeline.as_ref()? }, &buffers, uniforms, unsafe { *groups })
    })
    .is_some()
}
