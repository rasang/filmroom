use super::{AuditBindGroupDescriptor, AuditBindGroupEntry, AuditBuffer, AuditCommandEncoder,
    BlurJob, CensusDeviceExt, AuditDeviceExt, DispatchJob, WgpuBackend};

pub(super) struct OpticalResampling {
    reduce: DispatchJob,
    expand: DispatchJob,
    expand_window: [u32; 4],
    stride: u32,
    pub(super) accumulated: bool,
    pub(super) width: u32,
    pub(super) height: u32,
}

impl OpticalResampling {
    pub(super) fn new(
        backend: &WgpuBackend, size: [u32; 2], origin: [u32; 2], factor: u32,
        expand_window: [u32; 4], channel: u32, source: &AuditBuffer, mid: &AuditBuffer, out: &AuditBuffer,
        tent: bool, mix: Option<(&AuditBuffer, bool, f32)>,
    ) -> Self {
        let [width, height] = size;
        let [phase_x, phase_y] = origin.map(|value| value % factor);
        // Extend the original edge, before reduction. Clamping a filtered
        // cell instead darkens thin bright edges, especially on partial cells.
        let guards = 2 * u32::from(tent);
        let small_width = (width + phase_x).div_ceil(factor) + guards;
        let small_height = (height + phase_y).div_ceil(factor) + guards;
        debug_assert!(small_width <= width && small_height <= height);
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
                mix.map_or(1.0, |(_, _, weight)| weight).to_bits(), 0, 0,
            ];
            let uniform = backend.device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("optical_resampling_params"),
                contents: bytemuck::cast_slice(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });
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
        // Downsample and both FIR axes reuse the start of the two full-size
        // scratch buffers. Reconstruct into mid and copy out before accumulation.
        Self {
            expand_window,
            stride: width,
            reduce: job(0, source, out),
            expand: job(1, out, mix.map_or(mid, |(dst,_,_)| dst)),
            accumulated: mix.is_some(),
            width: small_width,
            height: small_height,
        }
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
                encode(encoder, &r.reduce, groups);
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
