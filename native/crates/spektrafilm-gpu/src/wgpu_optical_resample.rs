use super::{AuditBindGroupDescriptor, AuditBindGroupEntry, AuditBuffer, AuditCommandEncoder,
    BlurJob, TileConstant, AuditDeviceExt, DispatchJob, WgpuBackend};

/// One immutable RGB source, one output scratch plane, one mixture in
/// dispatch order. Never shared across stages, tiles, or cancelled jobs.
pub(super) struct ReductionRun {
    alignment: Option<u32>,
    previous: Option<u32>,
}

impl ReductionRun {
    pub(super) fn new(backend: &WgpuBackend, original: bool) -> Self {
        let alignment = (original && !cfg!(feature = "resource-audit"))
            .then(|| backend.device.limits().min_storage_buffer_offset_alignment.max(4));
        Self { alignment, previous: None }
    }

    // V writes the first reduced plane. Keep the input after it, aligned
    // for a storage-buffer binding, if BOTH fit in the original allocation.
    // Return the WGSL offset in f32 values and whether the input is ready.
    fn layout(&mut self, size: [u32; 2], small: [u32; 2], factor: u32,
        first: Option<bool>) -> (u32, bool) {
        let previous = self.previous.take();
        let (Some(alignment), Some(first)) = (self.alignment, first) else { return (0, false) };
        let bytes = |[w, h]: [u32; 2]| u64::from(w) * u64::from(h) * 12;
        let plane = bytes(small);
        let offset = plane.next_multiple_of(u64::from(alignment));
        if offset + plane > bytes(size) { return (0, false); }
        self.previous = Some(factor);
        ((offset / 4) as u32, !first && previous == Some(factor))
    }
}

pub(super) struct OpticalResampling {
    reduce: Option<DispatchJob>,
    input_offset: u32,
    expand: DispatchJob,
    expand_window: [u32; 4],
    stride: u32,
    factor: u32,
    tent: bool,
    pub(super) accumulated: bool,
    pub(super) width: u32,
    pub(super) height: u32,
}

impl OpticalResampling {
    pub(super) fn plan(
        backend: &WgpuBackend, run: &mut ReductionRun, size: [u32; 2], origin: Option<[u32; 2]>, factor: u32,
        expand_window: [u32; 4], channel: u32, source: &AuditBuffer, mid: &AuditBuffer, out: &AuditBuffer,
        tent: bool, mix: Option<(&AuditBuffer, bool, f32)>,
    ) -> Option<Self> {
        let Some(origin) = origin.filter(|_| factor > 1) else {
            run.previous = None;
            return None;
        };
        let [width, height] = size;
        let [phase_x, phase_y] = origin.map(|value| value % factor);
        // Extend the original edge, before reduction. Clamping a filtered
        // cell instead darkens thin bright edges, especially on partial cells.
        let guards = 2 * u32::from(tent);
        let small_width = (width + phase_x).div_ceil(factor) + guards;
        let small_height = (height + phase_y).div_ceil(factor) + guards;
        debug_assert!(small_width <= width && small_height <= height);
        let (input_offset, reuse) = run.layout(size, [small_width, small_height], factor,
            mix.map(|(_, first, _)| first));
        let pipeline = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/optical_resample.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let job = |expand, input: &AuditBuffer, output: &AuditBuffer| {
            let params = [
                width, height, small_width, small_height, phase_x, phase_y,
                factor, channel, expand, expand * expand_window[0], expand * expand_window[1], tent as u32,
                mix.map_or(0, |(_, first, _)| if first { 1 } else { 2 }),
                mix.map_or(1.0, |(_, _, weight)| weight).to_bits(), input_offset, 0,
            ];
            let uniform = backend.device.tile_uniform(
                &backend.queue, "optical_resampling_params", bytemuck::cast_slice(&params));
            let bg = backend.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("optical_resampling"),
                layout: &pipeline.layout,
                entries: &[
                    AuditBindGroupEntry { binding: 0, resource: uniform.as_entire_binding() },
                    AuditBindGroupEntry { binding: 1, resource: input.as_entire_binding() },
                    AuditBindGroupEntry { binding: 2, resource: output.as_entire_binding() },
                ],
            });
            DispatchJob { _params_buf: uniform, pipeline: pipeline.clone(), bg }
        };
        // A mixture expands from out into its separate accumulator. Only
        // this route leaves the second part of out untouched for the next H.
        Some(Self {
            expand_window,
            stride: width,
            factor,
            tent,
            input_offset,
            reduce: (!reuse).then(|| job(0, source, out)),
            expand: job(1, out, mix.map_or(mid, |(dst,_,_)| dst)),
            accumulated: mix.is_some(),
            width: small_width,
            height: small_height,
        })
    }

    /// RGB traffic outside the two FIR dispatches. A retained reduction
    /// contributes no second tent load. A cropped reconstruction still
    /// charges the final, partially clipped workgroup and any row copy.
    pub(super) fn traffic(&self) -> u64 {
        let area = |w: u32, h: u32| u64::from(w.div_ceil(16)) * u64::from(h.div_ceil(16)) * 256;
        let [_, _, w, h] = self.expand_window;
        let mut cost = if self.accumulated {
            area(w, h) * 6 // 4 bilinear reads, old accumulator, store
        } else {
            area(w, h) * 5 + u64::from(self.stride) * u64::from(h) * 2
        };
        if self.reduce.is_some() {
            let d = u64::from(self.factor) * if self.tent { 2 } else { 1 };
            cost += area(self.width, self.height) * (d * d + 1);
        }
        cost
    }

    /// The FIR shader retains its usual zero-based addressing. Offset only
    /// H's read binding. V and expansion still start at the first pixel.
    pub(super) fn horizontal_input<'a>(buffer: &'a AuditBuffer,
        sampling: Option<&Self>) -> AuditBindGroupEntry<'a> {
        #[cfg(not(feature = "resource-audit"))]
        if let Some(r) = sampling.filter(|r| r.input_offset != 0) {
            return AuditBindGroupEntry {
                binding: 1,
                resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                    buffer, offset: u64::from(r.input_offset) * 4,
                    size: wgpu::BufferSize::new(u64::from(r.width) * u64::from(r.height) * 12),
                }),
            };
        }
        #[cfg(feature = "resource-audit")]
        debug_assert!(sampling.is_none_or(|r| r.input_offset == 0));
        AuditBindGroupEntry { binding: 1, resource: buffer.as_entire_binding() }
    }
}

fn encode(encoder: &mut AuditCommandEncoder, job: &DispatchJob, groups: (u32, u32)) {
    let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
        label: Some("optical_resampling"),
        timestamp_writes: None,
    });
    pass.set_pipeline(&job.pipeline.pipeline);
    pass.set_bind_group(0, &job.bg, &[]);
    pass.dispatch_workgroups(groups.0, groups.1, 1);
}

impl BlurJob {
    pub(super) fn reduce(
        &self, encoder: &mut AuditCommandEncoder, full_groups: (u32, u32),
    ) -> (u32, u32) {
        match &self.resampling {
            None => full_groups,
            Some(r) => {
                let groups = (r.width.div_ceil(16), r.height.div_ceil(16));
                if let Some(reduce) = &r.reduce { encode(encoder, reduce, groups); }
                groups
            }
        }
    }

    pub(super) fn expand(
        &self, encoder: &mut AuditCommandEncoder, mid: &AuditBuffer, out: &AuditBuffer,
    ) {
        if let Some(r) = &self.resampling {
            let [_, y, width, height] = r.expand_window;
            encode(encoder, &r.expand, (width.div_ceil(16), height.div_ceil(16)));
            if r.accumulated { return; }
            // A single contiguous copy keeps the original row pitch for accumulation.
            let row_bytes = u64::from(r.stride) * 12;
            let start = u64::from(y) * row_bytes;
            encoder.copy_buffer_to_buffer(mid, start, out, start, u64::from(height) * row_bytes);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn original_reduction_reuses_only_adjacent_compatible_planes() {
        let mut run = ReductionRun { alignment: Some(256), previous: None };
        let size = [1024, 1024];
        let small = [259, 258];
        let (offset, reused) = run.layout(size, small, 4, Some(true));
        assert!(!reused);
        assert!(offset >= 259 * 258 * 3);
        assert_eq!(offset * 4 % 256, 0);
        assert!(offset + 259 * 258 * 3 <= 1024 * 1024 * 3);
        assert_eq!(run.layout(size, small, 4, Some(false)), (offset, true));
        assert_eq!(run.layout(size, small, 4, Some(true)), (offset, false));
        assert!(!run.layout(size, [515, 515], 2, Some(false)).1);
        assert!(!run.layout(size, small, 4, Some(false)).1);
        assert_eq!(run.layout(size, small, 4, None), (0, false));
        assert_eq!(run.layout(size, small, 4, Some(false)), (offset, false));
        // Two planes fit without padding, but cannot be bound when aligned.
        assert_eq!(run.layout([9, 14], [7, 9], 2, Some(false)), (0, false));
        assert_eq!(run.layout([5, 5], [5, 5], 2, Some(false)), (0, false));
        run.alignment = None;
        assert_eq!(run.layout(size, small, 4, Some(true)), (0, false));
        assert_eq!(run.layout(size, small, 4, Some(false)), (0, false));
    }
}
