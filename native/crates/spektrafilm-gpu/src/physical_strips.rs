//! One mapped upload, one submission and one readback for independent
//! rolling PSF strips. Each binding has its own aligned origin. Horizontal
//! history is copied unchanged and cannot alias the adjacent strip.
use super::WgpuBackend;

/// Input rows start with the already horizontally filtered history.
/// Output rows contain the vertical window and the next horizontal history.
#[derive(Clone, Copy)]
pub struct PhysicalBlurStrip<'a> {
    pub data: &'a [f32],
    pub width: u32,
    pub height: u32,
    pub sigma: f32,
    pub window: [u32; 2],
    pub history: [u32; 2],
}

#[cfg(not(feature = "resource-audit"))]
struct Layout {
    offsets: Vec<(u64, u64, u32)>,
    input: u64,
    output: u64,
    spare: u64,
}

impl WgpuBackend {
    #[cfg(not(feature = "resource-audit"))]
    fn strips_layout(&self, strips: &[PhysicalBlurStrip<'_>], budget_bytes: u64) -> Option<Layout> {
        if strips.is_empty() || strips.len() > 12 || !self.is_healthy() { return None; }
        let limits = self.device.limits();
        let align = u64::from(limits.min_storage_buffer_offset_alignment).max(wgpu::MAP_ALIGNMENT);
        let mut layout = Layout { offsets: Vec::with_capacity(strips.len()), input: 0, output: 0, spare: 0 };
        let mut taps = 0u64;
        let mut extra = 4096u64;
        for strip in strips {
            let [head, tail] = strip.history;
            let [start, kept] = strip.window;
            let (w,h) = (strip.width, strip.height);
            let n = u64::from(w) * u64::from(h);
            if n == 0 || n > 1024*1024 || strip.data.len() as u64 != n
                || head > h || tail > h || kept == 0 || start.checked_add(kept)? > h
                || !strip.sigma.is_finite() || strip.sigma < 0. { return None; }
            let r = crate::back_reflection_fir_radius(strip.sigma.max(0.01))?;
            let k = u64::from(r)*2 + 1;
            taps += u64::from(h-head+kept) * u64::from(w) * k;
            if taps > 256_000_000 { return None; }
            layout.offsets.push((layout.input, layout.output, r));
            layout.input += (n*4).next_multiple_of(align);
            layout.output += (4*u64::from(kept+tail)*u64::from(w)).next_multiple_of(align);
            extra += k * 16 + 2 * 48;
        }
        if layout.input.max(layout.output) > self.max_storage_buffer_binding_size().min(limits.max_buffer_size) {
            return None;
        }
        // CPU inputs, A/B on device, C for readback and CPU outputs.
        // On staging hardware, also charge the queue's source staging.
        let copies = if self.mappable_primary_buffers() { 3 } else { 4 };
        layout.spare = budget_bytes.min(64 << 20)
            .checked_sub(copies * layout.input + 2 * layout.output + extra)?;
        Some(layout)
    }

    pub fn physical_strips_fit(&self, strips: &[PhysicalBlurStrip<'_>], budget_bytes: u64) -> bool {
        #[cfg(feature = "resource-audit")]
        { let _ = (strips, budget_bytes); false }
        #[cfg(not(feature = "resource-audit"))]
        { self.strips_layout(strips, budget_bytes).is_some() }
    }

    #[cfg(feature = "resource-audit")]
    pub fn export_physical_blur_strips(&self, _: &[PhysicalBlurStrip<'_>], _: u64,
        _: &mut dyn FnMut() -> bool) -> Option<Vec<Vec<f32>>> { None }

    #[cfg(not(feature = "resource-audit"))]
    pub fn export_physical_blur_strips(&self, strips: &[PhysicalBlurStrip<'_>], budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<Vec<Vec<f32>>> {
        use super::{AuditDeviceExt, ResidentBatchAttempt, ResidentStage, TileConstant, TileSlot,
            CensusQueueExt, export_tiles, failure_trace, physical_fir_kernel, POINT_WORKGROUP_SIZE};
        use wgpu::{BufferBindingType::{Storage, Uniform}, BufferUsages as U};
        let plan = self.strips_layout(strips, budget_bytes)?;
        for s in strips { if !checkpoint() || !crate::finite_f32(s.data) { return None; } }
        let execution = self.acquire_dispatch_while(&mut *checkpoint)?;
        let setup = std::time::Instant::now();
        let direct = self.mappable_primary_buffers();
        let device = &self.device;
        export_tiles::trim_physical(device,
            [plan.input, plan.input, plan.output, 0, 0, 0, 0, 0, 0], plan.spare);
        let surface = |slot, label, size, usage| {
            export_tiles::acquire(device, slot, &wgpu::BufferDescriptor {
                label: Some(label), size, usage, mapped_at_creation: false,
            })
        };
        let common = U::STORAGE | U::COPY_SRC;
        let a = surface(TileSlot::Input, "export_psf_input", plan.input,
            common | if direct { U::MAP_WRITE } else { U::COPY_DST });
        let b = surface(TileSlot::Output, "export_psf_strip", plan.input, common | U::COPY_DST);
        let c = surface(TileSlot::Temp0, "export_psf_readback", plan.output,
            U::MAP_READ | U::COPY_DST | if direct { common } else { U::empty() });
        let upload = std::time::Instant::now();
        if direct {
            let slice = a.slice(..plan.input);
            let (tx, rx) = std::sync::mpsc::channel();
            slice.map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
            self.await_maps(&rx, 1);
            {
                let mut view = slice.get_mapped_range_mut();
                for (strip, &(offset, _, _)) in strips.iter().zip(&plan.offsets) {
                    let data: &[u8] = bytemuck::cast_slice(strip.data);
                    view[offset as usize..][..data.len()].copy_from_slice(data);
                }
            }
            a.unmap();
        } else {
            for (strip, &(offset, _, _)) in strips.iter().zip(&plan.offsets) {
                self.queue.census_write_buffer(&a, offset, bytemuck::cast_slice(strip.data));
            }
        }
        let upload_ms = upload.elapsed().as_secs_f64() * 1000.;
        let uniforms = export_tiles::begin_uniforms(device);
        let mut encoder = device.audit_create_command_encoder(&Default::default());
        let read = Storage { read_only: true };
        let bindings = [Uniform, read, read, Storage { read_only: false }];
        let source = include_str!("../../spektrafilm-shaders/wgsl/preview_halation_resident.wgsl");
        let mut jobs = Vec::with_capacity(2 * strips.len());
        for (strip, &(offset, output, r)) in strips.iter().zip(&plan.offsets) {
            let (w, h) = (strip.width, strip.height);
            let [head, _] = strip.history;
            let [start, kept] = strip.window;
            let bytes = |rows: u32| u64::from(rows) * u64::from(w) * 4;
            if head != 0 { encoder.copy_buffer_to_buffer(&a, offset, &b, offset, bytes(head)); }
            let reflect = u32::from(strip.sigma < 3.);
            let kernel = physical_fir_kernel(strip.sigma, r);
            let weights = device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("preview_blur_kernel"), contents: bytemuck::cast_slice(&kernel), usage: U::STORAGE,
            });
            for (p, src, dst, dst_offset, dst_bytes) in [
                ([w,h,r,1,reflect,0,w,h,head*w,(h-head)*w,0,0], &a, &b, offset, bytes(h)),
                ([w,h,r,0,reflect,start,w,kept,0,w*kept,0,0], &b,
                    if direct { &c } else { &a }, if direct { output } else { offset }, bytes(kept)),
            ] {
                if p[9] == 0 { continue; }
                let vector = Self::physical_axis4(&p);
                let pipe = self.cached_pipeline(vector.unwrap_or(source), &bindings);
                let lanes = if vector.is_some() { Self::export_axis4_lanes(&p) } else { p[9] };
                let params = device.tile_uniform(&self.queue, "preview_axis_params", bytemuck::cast_slice(&p));
                let bg = device.audit_create_bind_group(&wgpu::BindGroupDescriptor {
                    label: Some("export_psf_batch"), layout: &pipe.layout, entries: &[
                        wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::Buffer(
                            wgpu::BufferBinding { buffer: src, offset, size: wgpu::BufferSize::new(bytes(h)) }) },
                        wgpu::BindGroupEntry { binding: 2, resource: weights.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 3, resource: wgpu::BindingResource::Buffer(
                            wgpu::BufferBinding { buffer: dst, offset: dst_offset, size: wgpu::BufferSize::new(dst_bytes) }) },
                    ],
                });
                jobs.push((pipe, bg, lanes));
            }
        }
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("physical_strips"), timestamp_writes: None,
            });
            for (pipe, bg, lanes) in &jobs {
                pass.set_pipeline(&pipe.pipeline);
                pass.set_bind_group(0, bg, &[]);
                pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
            }
        }
        for (strip, &(offset, output, _)) in strips.iter().zip(&plan.offsets) {
            let bytes = |rows: u32| u64::from(rows) * u64::from(strip.width) * 4;
            let kept = bytes(strip.window[1]);
            let tail = bytes(strip.history[1]);
            if !direct { encoder.copy_buffer_to_buffer(&a, offset, &c, output, kept); }
            if tail != 0 {
                encoder.copy_buffer_to_buffer(&b, offset + bytes(strip.height) - tail, &c, output + kept, tail);
            }
        }
        let setup_ms = setup.elapsed().as_secs_f64() * 1000.;
        failure_trace::reset();
        let mut attempt = ResidentBatchAttempt { stage: ResidentStage::Halation,
            start: std::time::Instant::now(), completed: false };
        let mut submission = self.submit_tracked(encoder.finish());
        let slice = c.slice(..plan.output);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| { let _ = tx.send(r); });
        self.await_maps(&rx, 1);
        submission.complete();
        attempt.completed = true;
        Self::record_batch(attempt.stage, attempt.start.elapsed().as_secs_f64()*1000.);
        drop(execution);
        let at = std::time::Instant::now();
        let mut output = Vec::with_capacity(strips.len());
        {
            let view = slice.get_mapped_range();
            for (strip, &(_, offset, _)) in strips.iter().zip(&plan.offsets) {
                let n = (strip.window[1] + strip.history[1]) as usize * strip.width as usize;
                output.push(bytemuck::cast_slice::<u8,f32>(&view[offset as usize..][..n*4]).to_vec());
            }
        }
        c.unmap();
        uniforms.complete();
        export_tiles::retire(device, TileSlot::Input, &a);
        export_tiles::retire(device, TileSlot::Output, &b);
        export_tiles::retire(device, TileSlot::Temp0, &c);
        Self::record_transfer(setup_ms, upload_ms, at);
        (checkpoint() && output.iter().all(|v| crate::finite_f32(v))).then_some(output)
    }
}

#[cfg(all(test, not(feature = "resource-audit")))]
mod tests {
    use super::*;

    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn physical_strips_match_separate_pairs_and_cancel_cleanly() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let _pass = gpu.export_physical_scope();
        let (w,h) = (128, 73);
        let input: Vec<_> = (0..w*h).map(|i| (i%193) as f32 / 113.).collect();
        let strips = [PhysicalBlurStrip { data: &input, width: w, height: h, sigma: 7.,
                window: [12, 52], history: [8, 10] },
            PhysicalBlurStrip { data: &input[..(93*41) as usize], width: 93, height: 41, sigma: 1.5,
                window: [0, 15], history: [0, 0] },
            PhysicalBlurStrip { data: &input, width: w, height: h, sigma: 12.,
                window: [5, 25], history: [3, 12] }];
        let budget = 64 << 20;
        let expected: Vec<_> = strips.iter().map(|v| gpu.export_physical_blur_axis(
            v.data, v.width, v.height, v.sigma, false, v.window, Some(v.history),
            budget, &mut || true, (0,0)).unwrap()).collect();
        assert!(gpu.physical_strips_fit(&strips, budget));
        assert!(!gpu.physical_strips_fit(&strips, 1024));
        assert!(!gpu.physical_strips_fit(&[PhysicalBlurStrip { history: [h+1,0], ..strips[0] }], budget));
        let before = gpu.thread_submits();
        assert!(gpu.export_physical_blur_strips(&strips, budget, &mut || false).is_none());
        assert_eq!(gpu.thread_submits(), before);
        for _ in 0..3 {
            let actual = gpu.export_physical_blur_strips(&strips, budget, &mut || true).unwrap();
            assert_eq!(actual.len(), expected.len());
            for (output, reference) in actual.iter().zip(&expected) {
                assert_eq!(output.len(), reference.len());
                assert!(output.iter().zip(reference).all(|(a,b)| a.to_bits() == b.to_bits()));
            }
        }
        assert_eq!(gpu.thread_submits() - before, 3);
        let before = gpu.thread_submits();
        assert!(gpu.export_physical_blur_strips(&strips, budget, &mut || gpu.thread_submits() == before).is_none());
        assert!(gpu.is_healthy());
    }
}
