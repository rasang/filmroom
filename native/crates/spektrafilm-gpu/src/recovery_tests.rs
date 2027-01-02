//! Execute the production bind groups on Vulkan. A required smoke run may
//! never pass by silently substituting CPU output.
use super::*;
use bytemuck::cast_slice;
use std::panic::{AssertUnwindSafe, catch_unwind};

fn device() -> Option<WgpuBackend> {
    let result = WgpuBackend::try_new_with_adapter_filter(|_| true);
    if std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref() == Ok("1") {
        assert!(
            result.is_ok(),
            "backend admission failed: {:?}",
            result.as_ref().err()
        );
    }
    result.ok()
}

#[test]
fn validation_failure_retires_device_without_poisoning_pipeline_cache() {
    let Some(gpu) = device() else { return };
    assert!(gpu.startup_self_test_passed());
    let before = gpu.submits();
    let result = catch_unwind(AssertUnwindSafe(|| {
        gpu.cached_pipeline("this is not WGSL", &[])
    }));
    assert!(result.is_err());
    assert!(!gpu.is_healthy() && !gpu.completion_uncertain());
    assert!(!gpu.pipeline_cache.is_poisoned());
    assert_eq!(gpu.submits(), before);
    assert!(gpu.acquire_dispatch_while(|| true).is_none());
    let frame = ImageBuf::from_data(1, 1, f32_to_scalars(vec![0.0, 0.25, 1.0]));
    let expected = crate::cpu_backend::CpuBackend.cctf_encode_srgb(&frame);
    assert_eq!(gpu.cctf_encode_srgb(&frame).data, expected.data);
    assert_eq!(gpu.submits(), before);
}

#[test]
fn device_lost_callback_retires_idle_device_without_inventing_pending_work() {
    let Some(gpu) = device() else { return };
    gpu.device.destroy();
    gpu.device.poll(wgpu::Maintain::Poll);
    assert!(!gpu.is_healthy() && !gpu.completion_uncertain());
}

#[test]
fn oversize_and_empty_dispatch_decline_before_shader_or_buffer_creation() {
    let Some(gpu) = device() else { return };
    let before = gpu.submits();
    let data = [0u8; 16];
    let bindings = [GpuBuffer::storage_rw(&data)];
    let limit = gpu.device.limits().max_compute_workgroups_per_dimension;
    for n in [0, limit.saturating_mul(256).saturating_add(1)] {
        if point_dispatch_groups(n as u64, limit).is_none() {
            assert!(
                gpu.try_dispatch_compute("must not compile", &bindings, n, 0)
                    .is_none()
            );
        }
    }
    let too_large = vec![0u8; gpu.device.limits().max_uniform_buffer_binding_size as usize + 4];
    assert!(
        gpu.try_dispatch_compute("must not compile", &[GpuBuffer::uniform(&too_large)], 1, 0)
            .is_none()
    );
    assert_eq!(before, gpu.submits());
    assert!(gpu.is_healthy());
}

#[test]
fn headroom_cannot_narrow_to_a_zero_width_smoothstep() {
    let mut p = crate::HighlightBoostGpuParams {
        headroom_ev: 0.35,
        headroom_from_ev: 1.0,
        headroom_to_ev: (1.0f64 + 1e-9) as f32,
        max_raw_override: None,
        boost_ev: 0.0,
        boost_range: 1.0,
        protect_ev: 0.0,
    };
    assert!(!p.valid_headroom());
    p.headroom_to_ev = f32::NAN;
    assert!(!p.valid_headroom());
    p.headroom_to_ev = 1.1;
    assert!(p.valid_headroom());
}

#[test]
fn first_scattered_texel_survives_both_rounding_modes_and_stale_pool_tail() {
    let Some(gpu) = device() else { return };
    let shader = include_str!("../../spektrafilm-shaders/wgsl/diffusion_mix_scattered.wgsl");
    let mut crossed = false;
    let expected = [0.125f32, 0.25, 0.75];
    for (d, start) in [(31u32, 511u32), (25, 37), (31, 7951)] {
        let [x, y, w, h] =
            crate::DiffusionScatteredGpu::required_crop(512, 512, d, start, start, 1, 1).unwrap();
        let inv = 1.0 / d as f32;
        crossed |= (start as f32 + 0.5).mul_add(inv, -0.5) < x as f32;
        // A cached whole field may still contain old values just outside
        // this tile's verified footprint. Check the cropped upload too.
        for [cx, cy, cw, ch] in [[x, y, w, h], [0, 0, 512, 512]] {
            let mut scattered = vec![90.0f32; (cw * ch * 3) as usize + 12];
            let first = (((y - cy) * cw + x - cx) * 3) as usize;
            scattered[first..first + 3].copy_from_slice(&expected);
            for r in [inv, f32::from_bits(inv.to_bits() - 1)] {
                let params = [
                    1,
                    1,
                    512,
                    512,
                    ch,
                    start,
                    1.0f32.to_bits(),
                    r.to_bits(),
                    start,
                    cx,
                    cy,
                    cw,
                    x,
                    y,
                    x + w - 1,
                    y + h - 1,
                ];
                let result = gpu.dispatch_compute(
                    shader,
                    &[
                        GpuBuffer::uniform(cast_slice(&params)),
                        GpuBuffer::storage_ro(cast_slice(&scattered)),
                        GpuBuffer::storage_rw(&[0u8; 12]),
                    ],
                    1,
                    2,
                );
                assert_eq!(result, expected, "{d} {start} {cw}");
            }
        }
    }
    assert!(crossed);
}

#[test]
fn cam16_domain_extremes_are_finite_and_in_gamut_samples_are_unchanged() {
    let Some(gpu) = device() else { return };
    let input = [
        -0.05f32, 0.005, 0.02, 0., 0., 0., 1e6, 1e6, 1e6, 0.18, 0.18, 0.18, 0.2, 0.24, 0.23,
    ];
    let mut params = [5u32, 3, 2, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
    for (dst, v) in params[4..]
        .iter_mut()
        .zip([0.85f32, 1., 6., 0., 0.9, 1., 2., 1., 100., 0., 100., 0.])
    {
        *dst = v.to_bits();
    }
    let data = gpu.dispatch_compute(
        include_str!("../../spektrafilm-shaders/wgsl/gamut_compress.wgsl"),
        &[
            GpuBuffer::uniform(cast_slice(&params)),
            GpuBuffer::storage_ro(cast_slice(&[50.0f32; 8])),
            GpuBuffer::storage_rw(cast_slice(&input)),
        ],
        5,
        2,
    );
    assert!(data.iter().all(|x| x.is_finite()), "{data:?}");
    assert_eq!(
        cast_slice::<_, u32>(&data[9..]),
        cast_slice::<_, u32>(&input[9..])
    );
}

#[test]
fn maximum_does_not_erase_invalid_lanes() {
    let Some(gpu) = device() else { return };
    let mut data = [0.25f32; 2048];
    for bad in [f32::NAN, f32::NEG_INFINITY, f32::INFINITY] {
        data[1027] = bad;
        let output = gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/max_reduce.wgsl"),
            &[
                GpuBuffer::uniform(cast_slice(&[2048u32, 0, 0, 0, 0, 0, 0, 0])),
                GpuBuffer::storage_ro(cast_slice(&data)),
                GpuBuffer::storage_rw(&[0; 4]),
            ],
            1,
            2,
        );
        assert!(output[0].is_nan());
    }
}

#[test]
fn failed_device_with_pending_ticket_blocks_fallback_before_drop() {
    let Some(gpu) = device() else { return };
    let encoder = gpu.device.audit_create_command_encoder(&Default::default());
    let ticket = gpu.submit_tracked(encoder.finish());
    assert!(!gpu.completion_uncertain());
    // An uncaptured validation callback is synchronous. Device destruction
    // may itself wait for the queue to drain on some drivers.
    let _ = gpu.create_compute_shader("invalid shader while another ticket is pending");
    assert!(!gpu.is_healthy());
    std::thread::scope(|scope| {
        scope
            .spawn(|| assert!(gpu.completion_uncertain()))
            .join()
            .unwrap();
    });
    drop(ticket);
    assert_eq!(gpu.in_flight.load(std::sync::atomic::Ordering::SeqCst), 0);
    assert!(gpu.completion_uncertain());
}

#[test]
fn pre_submit_map_failure_allows_cpu_after_retirement() {
    let Some(gpu) = device() else { return };
    let (sender, rx) = std::sync::mpsc::channel();
    drop(sender);
    assert!(catch_unwind(AssertUnwindSafe(|| gpu.await_maps(&rx, 1))).is_err());
    assert!(!gpu.is_healthy() && !gpu.completion_uncertain());
}

#[test]
fn failed_device_can_drain_a_real_readback_but_cannot_publish_it() {
    let Some(gpu) = device() else { return };
    let output = gpu.device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("recovery readback"),
        size: 16,
        usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
        mapped_at_creation: false,
    });
    let encoder = gpu.device.audit_create_command_encoder(&Default::default());
    let mut ticket = gpu.submit_tracked(encoder.finish());
    let (tx, rx) = std::sync::mpsc::channel();
    output.slice(..).map_async(wgpu::MapMode::Read, move |r| {
        let _ = tx.send(r);
    });
    let _ = gpu.create_compute_shader("invalid shader to retire device after submission");
    assert!(!gpu.is_healthy() && gpu.completion_uncertain());
    gpu.await_maps(&rx, 1);
    assert!(catch_unwind(AssertUnwindSafe(|| ticket.complete())).is_err());
    drop(ticket);
    assert!(!gpu.is_healthy() && !gpu.completion_uncertain());
    output.unmap();
}

#[test]
fn empty_blurs_preserve_extent_and_count_without_a_dispatch() {
    let Some(gpu) = device() else { return };
    let before = gpu.submits();
    for (w, h) in [(0, 1), (1, 0), (0, 0)] {
        let image = ImageBuf::new(w, h);
        let mut outputs = gpu.gaussian_blur_multi_gpu(&image, &[1.0, 3.0]);
        assert_eq!(outputs.len(), 2);
        outputs.push(gpu.gaussian_blur_gpu(&image, 1.0));
        for out in outputs {
            assert!(out.data.is_empty());
            assert_eq!((out.width, out.height), (w, h));
        }
    }
    assert_eq!(gpu.submits(), before);
}

#[test]
fn expired_probe_cannot_submit_a_late_command() {
    let Some(mut gpu) = device() else { return };
    let before = gpu.submits();
    gpu.startup_deadline = Some(std::time::Instant::now());
    let command = gpu
        .device
        .audit_create_command_encoder(&Default::default())
        .finish();
    assert!(catch_unwind(AssertUnwindSafe(|| drop(gpu.submit_tracked(command)))).is_err());
    assert_eq!(gpu.submits(), before);
    assert!(!gpu.completion_uncertain());
}
