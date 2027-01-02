//! Device admission runs without camera input, JNI references, or render locks.
use super::{
    ComputeBackend, ImageBuf, POINT_WORKGROUP_SIZE, WgpuBackend, f32_to_scalars,
    supports_resident_workgroups,
};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitFailure {
    NoAdapter,
    UnsupportedAdapter,
    Limits,
    Device,
    Timeout,
    SelfTest,
}

impl InitFailure {
    pub fn reason(self) -> &'static str {
        match self {
            Self::NoAdapter => "no_adapter",
            Self::UnsupportedAdapter => "unsupported_adapter",
            Self::Limits => "limits_insufficient",
            Self::Device => "device_failure",
            Self::Timeout => "timeout_device",
            Self::SelfTest => "self_test_failed",
        }
    }
}

// Adapter and device requests may block *before* returning a Future. Bound the
// entire worker, including instance creation, shader compilation and readback.
// A late result is dropped on the worker and can never publish a second device.
pub(super) fn bounded_init<T: Send + 'static>(
    timeout: Duration,
    work: impl FnOnce() -> Result<T, InitFailure> + Send + 'static,
) -> Result<T, InitFailure> {
    let (tx, rx) = mpsc::sync_channel(0);
    std::thread::Builder::new()
        .name("film-gpu-init".into())
        .spawn(move || {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(work))
                .unwrap_or(Err(InitFailure::Device));
            let _ = tx.send(result);
        })
        .map_err(|_| InitFailure::Device)?;
    rx.recv_timeout(timeout).map_err(|e| match e {
        mpsc::RecvTimeoutError::Timeout => InitFailure::Timeout,
        mpsc::RecvTimeoutError::Disconnected => InitFailure::Device,
    })?
}

/// Only group zero and buffer bindings are used. Preserve hardware buffer
/// ceilings and offset alignment (a minimum, not a maximum). The unused
/// graphics limits must not exclude an otherwise capable compute adapter.
pub fn buffer_compute_limits(a: &wgpu::Limits, resident: bool) -> Option<wgpu::Limits> {
    if resident && !supports_resident_workgroups(a) {
        return None;
    }
    let lanes = if resident { POINT_WORKGROUP_SIZE } else { 64 };
    let mut l = wgpu::Limits::downlevel_defaults();
    macro_rules! cap {
        ($($f:ident),*) => { $( l.$f = l.$f.min(a.$f); )* };
    }
    cap!(
        max_texture_dimension_1d,
        max_texture_dimension_2d,
        max_texture_dimension_3d,
        max_texture_array_layers,
        max_vertex_buffers,
        max_vertex_attributes,
        max_vertex_buffer_array_stride,
        max_inter_stage_shader_components,
        max_color_attachments,
        max_color_attachment_bytes_per_sample,
        max_sampled_textures_per_shader_stage,
        max_samplers_per_shader_stage,
        max_storage_textures_per_shader_stage,
        max_non_sampler_bindings
    );
    l.min_uniform_buffer_offset_alignment = a.min_uniform_buffer_offset_alignment;
    l.min_storage_buffer_offset_alignment = a.min_storage_buffer_offset_alignment;
    l.max_bind_groups = 1;
    // Fused print/scan with grain and gamut uses 8 SSBOs and 4 uniforms.
    l.max_bindings_per_bind_group = if resident { 12 } else { 5 };
    l.max_storage_buffers_per_shader_stage = if resident { 8 } else { 4 };
    l.max_uniform_buffers_per_shader_stage = if resident { 4 } else { 1 };
    l.max_dynamic_storage_buffers_per_pipeline_layout = 0;
    l.max_dynamic_uniform_buffers_per_pipeline_layout = 0;
    l.max_uniform_buffer_binding_size = a.max_uniform_buffer_binding_size.min(16 * 1024);
    l.max_storage_buffer_binding_size = a.max_storage_buffer_binding_size;
    l.max_buffer_size = a.max_buffer_size;
    l.max_compute_workgroups_per_dimension = a.max_compute_workgroups_per_dimension;
    l.max_compute_invocations_per_workgroup = lanes;
    l.max_compute_workgroup_size_x = lanes;
    l.max_compute_workgroup_size_y = if resident { 16 } else { 1 };
    l.max_compute_workgroup_size_z = 1;
    l.max_compute_workgroup_storage_size = if resident { 12288 } else { 0 };
    if l.max_uniform_buffer_binding_size < (if resident { 4096 } else { 64 })
        || l.max_storage_buffer_binding_size < 4096
        || l.max_buffer_size < 4096
        || l.max_compute_workgroups_per_dimension < 2
    {
        return None;
    }
    l.check_limits(a).then_some(l)
}

pub(super) fn watch_device(device: &wgpu::Device) -> Arc<AtomicBool> {
    let healthy = Arc::new(AtomicBool::new(true));
    // Never call the driver or take a dispatch/cache lock from a callback.
    // SubmittedWork independently tracks whether completion has been proved.
    let error = healthy.clone();
    device.on_uncaptured_error(Box::new(move |_e| {
        #[cfg(all(test, not(target_os = "android")))]
        eprintln!("wgpu validation: {_e}");
        error.store(false, Ordering::SeqCst)
    }));
    let lost = healthy.clone();
    device.set_device_lost_callback(move |_, _| lost.store(false, Ordering::SeqCst));
    healthy
}

fn matches_reference(actual: &ImageBuf, expected: &[f32]) -> bool {
    actual.data.len() == expected.len()
        && !expected.is_empty()
        && actual.data.iter().zip(expected).all(|(&v, &reference)| {
            let v = v as f32;
            v.is_finite() && (v - reference).abs() <= 0.0001 + 0.0001 * reference.abs()
        })
}

impl WgpuBackend {
    pub(super) fn startup_check(&self) -> bool {
        // A partial second point group, four spatial groups, uneven curve
        // knots, boundary clamps, dark/negative inputs and unclipped highlights.
        const W: usize = 17;
        let values: Vec<f32> = (0..W * W * 3)
            .map(|i| ((i * 73) % 257) as f32 / 64.0 - 1.5)
            .collect();
        let frame = ImageBuf::from_data(W as u32, W as u32, f32_to_scalars(values.clone()));
        let start = self.thread_submits();
        let axis = [-1.0, -0.25, 0.0, 0.5, 2.0];
        let curves = [
            [0.01, 0.10, 0.05],
            [0.21, 0.25, 0.19],
            [0.53, 0.47, 0.44],
            [0.89, 0.91, 0.87],
            [1.52, 1.42, 1.33],
        ];
        let density = self.density_curve_interp(&frame, &axis, &curves, 1.0);
        let expected: Vec<f32> = values
            .iter()
            .enumerate()
            .map(|(i, &x)| {
                let x = (x as f64).clamp(axis[0], axis[4]);
                let k = axis.partition_point(|&a| a < x).clamp(1, 4);
                let t = (x - axis[k - 1]) / (axis[k] - axis[k - 1]);
                (curves[k - 1][i % 3] * (1.0 - t) + curves[k][i % 3] * t) as f32
            })
            .collect();
        if !self.is_healthy() || !matches_reference(&density, &expected) {
            return false;
        }
        let encoded = self.cctf_encode_srgb(&frame);
        let reference: Vec<f32> = values
            .iter()
            .map(|&x| {
                if x <= 0.0031308 {
                    12.92 * x
                } else {
                    1.055 * x.powf(1.0 / 2.4) - 0.055
                }
            })
            .collect();
        if !self.is_healthy() || !matches_reference(&encoded, &reference) {
            return false;
        }
        let blurred = self.gaussian_blur_gpu(&frame, 1.0);
        // Independent scalar 2D convolution, matching the FIR clamp boundary.
        let kernel = [-3i32, -2, -1, 0, 1, 2, 3].map(|v| (-0.5 * f64::from(v * v)).exp());
        let norm = kernel.iter().sum::<f64>().powi(2);
        let reference: Vec<f32> = (0..values.len())
            .map(|i| {
                let coord = |p: usize, k: usize| (p + k).saturating_sub(3).min(W - 1);
                let mut sum = 0.0;
                for (v, wy) in kernel.iter().enumerate() {
                    for (u, wx) in kernel.iter().enumerate() {
                        let p = coord(i / 3 / W, v) * W + coord(i / 3 % W, u);
                        sum += wx * wy * f64::from(values[p * 3 + i % 3]);
                    }
                }
                (sum / norm) as f32
            })
            .collect();
        self.is_healthy()
            && self.thread_submits() - start == 3
            && matches_reference(&blurred, &reference)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compute_limits_admit_mobile_graphics_and_reject_missing_compute() {
        let mut a = wgpu::Limits::default();
        a.max_color_attachments = 4;
        a.max_texture_dimension_1d = 2048;
        a.max_texture_dimension_2d = 4096;
        a.max_texture_dimension_3d = 256;
        a.max_uniform_buffer_binding_size = 16384;
        a.max_bind_groups = 4;
        a.min_storage_buffer_offset_alignment = 512;
        a.max_compute_workgroup_storage_size = 12288;
        a.max_buffer_size = 512 << 20;
        let l = buffer_compute_limits(&a, true).unwrap();
        assert!(l.check_limits(&a));
        assert_eq!(l.max_buffer_size, a.max_buffer_size);
        assert_eq!(l.max_compute_workgroup_size_x, 256);
        assert_eq!(l.max_compute_workgroup_size_y, 16);
        for missing in 0..8 {
            let mut b = a.clone();
            match missing {
                0 => b.max_storage_buffers_per_shader_stage = 7,
                1 => b.max_compute_invocations_per_workgroup = 128,
                2 => b.max_compute_workgroup_size_x = 128,
                3 => b.max_compute_workgroup_size_y = 15,
                4 => b.max_compute_workgroup_storage_size = 12287,
                5 => b.max_bindings_per_bind_group = 11,
                6 => b.max_uniform_buffers_per_shader_stage = 3,
                _ => b.max_uniform_buffer_binding_size = 2048,
            }
            assert!(buffer_compute_limits(&b, true).is_none(), "{missing}");
            assert!(buffer_compute_limits(&b, false).unwrap().check_limits(&b));
        }
    }

    #[test]
    fn deadline_covers_blocking_before_first_poll_and_late_return() {
        let (release, wait) = mpsc::channel();
        let (done, observed) = mpsc::channel();
        let start = std::time::Instant::now();
        let result = bounded_init(Duration::from_millis(30), move || {
            wait.recv_timeout(Duration::from_secs(3)).unwrap();
            done.send(()).unwrap();
            Ok(7)
        });
        assert_eq!(result, Err(InitFailure::Timeout));
        assert!(start.elapsed() < Duration::from_secs(2));
        release.send(()).unwrap();
        observed.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(
            bounded_init::<()>(Duration::from_secs(2), || panic!("test driver")),
            Err(InitFailure::Device)
        );
    }

    #[test]
    fn admission_detects_bias_nonfinite_and_partial_readback() {
        let image = ImageBuf::from_data(1, 1, f32_to_scalars(vec![0.0, 0.25, 1.0]));
        assert!(matches_reference(&image, &[0.0, 0.25, 1.00001]));
        assert!(!matches_reference(&image, &[0.0, 0.25, 1.01]));
        assert!(!matches_reference(&image, &[0.0, 0.25]));
        let bad = ImageBuf::from_data(1, 1, f32_to_scalars(vec![0.0, f32::NAN, 1.0]));
        assert!(!matches_reference(&bad, &[0.0, 0.25, 1.0]));
    }
}

/// The Android wait deadline is unchanged. React to measured latency, never
/// adapter names. One slow completion halves the next batch, two can quarter
/// it. A run of quick completions restores the original grouping automatically.
#[derive(Default)]
pub(super) struct BatchPressure(std::sync::atomic::AtomicU8);

impl BatchPressure {
    #[cfg(any(target_os = "android", test))]
    pub(super) fn observe(&self, elapsed: Duration) {
        // An export ticket or FIR readback may drain outside the dispatch lock.
        let _ = self
            .0
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |current| {
                if elapsed >= Duration::from_millis(250) {
                    Some(current.saturating_add(8).min(16))
                } else if elapsed < Duration::from_millis(100) && current > 0 {
                    Some(current - 1)
                } else {
                    None
                }
            });
    }

    pub(super) fn limit(&self, ceiling: u64) -> u64 {
        ceiling >> self.0.load(Ordering::Relaxed).div_ceil(8)
    }
}

#[cfg(test)]
#[test]
fn completed_slow_maps_split_later_work_without_cutting_any_kernel() {
    let pressure = BatchPressure::default();
    let cap = 192 * 1024 * 1024;
    let jobs = [19, 19, 19];
    let groups = || super::hd_optical_fences((64, 64), jobs.into_iter(), pressure.limit(cap));
    assert_eq!(groups(), Some(0));
    pressure.observe(Duration::from_millis(270));
    assert_eq!(groups(), Some(0b10));
    pressure.observe(Duration::from_millis(450));
    assert_eq!(pressure.limit(256_000_000), 64_000_000);
    assert_eq!(groups(), Some(0b11));
    for _ in 0..16 {
        pressure.observe(Duration::from_millis(10));
    }
    assert_eq!(groups(), Some(0));
}

#[cfg(all(any(test, target_os = "android"), not(feature = "resource-audit")))]
impl WgpuBackend {
    /// Compare the same warmed FIR and full upload/readback, around 1 MiB
    /// per plane. Both modes use the same packing, radius and dispatch.
    /// Repeat in reverse order only if the first sample suggests a regression.
    fn prefer_staging(mapped: Duration, staged: Duration) -> bool {
        mapped > staged + staged / 4 + Duration::from_millis(1)
    }

    pub(super) fn compare_mapping_paths(&self) -> bool {
        const W: u32 = 256;
        const H: u32 = 341;
        if self
            .max_storage_buffer_binding_size()
            .min(self.device.limits().max_buffer_size)
            < u64::from(W * H * 12)
        {
            return false;
        }
        let values = (0..W * H * 3)
            .map(|i| ((i * 37) % 251) as f32 / 251.0)
            .collect();
        let image = ImageBuf::from_data(W, H, f32_to_scalars(values));
        let timed = |direct: bool| {
            let start = std::time::Instant::now();
            let mut shared = None;
            let result =
                self.gaussian_component(&image, 1.0, direct.then_some(&mut shared), [0, 0, W, H]);
            (start.elapsed(), result)
        };
        let run = |reverse: bool| {
            let (a, b) = (timed(!reverse), timed(reverse));
            let ((mapped, direct), (staged, reference)) = if reverse { (b, a) } else { (a, b) };
            if direct.data != reference.data {
                return None;
            }
            Some((mapped, staged))
        };
        let Some((direct, staged)) = run(false) else {
            return false;
        };
        if !Self::prefer_staging(direct, staged) {
            return true;
        }
        if direct + staged > Duration::from_millis(250) {
            return false;
        }
        run(true).is_some_and(|(d, s)| !Self::prefer_staging(d, s))
    }
}

#[cfg(all(test, not(feature = "resource-audit")))]
#[test]
fn mapping_probe_requires_confirmed_slowdown_and_real_transfers() {
    let ms = Duration::from_millis;
    assert!(!WgpuBackend::prefer_staging(ms(11), ms(10)));
    assert!(WgpuBackend::prefer_staging(ms(16), ms(10)));
    if std::env::var("FILMROOM_GPU_TEST_DIRECT").as_deref() != Ok("1") {
        return;
    }
    let gpu = WgpuBackend::new().expect("direct Vulkan backend");
    assert!(gpu.mappable_primary_buffers() && gpu.startup_self_test_passed());
    let before = gpu.thread_submits();
    let _chosen = gpu.compare_mapping_paths();
    assert!(gpu.is_healthy() && !gpu.completion_uncertain());
    assert!(matches!(gpu.thread_submits() - before, 2 | 4));
}
