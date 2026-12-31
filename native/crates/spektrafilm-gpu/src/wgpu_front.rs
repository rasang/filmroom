//! The same pointwise camera shader drives resident chains and aligned
//! preview reductions. The latter need neither a print pipeline nor any
//! spatial, density, grain or scan resources.
use super::*;
use wgpu::BufferBindingType::{Storage, Uniform};

#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct FrontParams {
    width: u32,
    height: u32,
    lut_size: u32,
    _pad: u32,
    columns: [[f32; 4]; 3],
}

pub(super) struct FrontKernel {
    pub(super) shader: CachedPipelineRef,
    params: FrontParams,
    lut: Option<AuditBuffer>,
}

impl FrontKernel {
    pub(super) fn new(gpu: &WgpuBackend, front: &crate::FrontPass<'_>) -> Self {
        let read = Storage { read_only: true };
        let write = Storage { read_only: false };
        let (shader, matrix, lut_size, mono, lut) = match front {
            crate::FrontPass::Hanatos2025 {
                tc_lut,
                rgb_to_adapted_xyz,
            } => {
                let is_mono = tc_lut.data.len() >= 3
                    && tc_lut.data.len() % 3 == 0
                    && tc_lut
                        .data
                        .chunks_exact(3)
                        .all(|c| c[0] == c[1] && c[1] == c[2]);
                let buffer = if is_mono {
                    gpu.tables
                        .upload("tc_lut_mono", bytemuck::cast_slice(&tc_lut.data), || {
                            let values: Vec<f32> = tc_lut
                                .data
                                .chunks_exact(3)
                                .map(|c| c[0] as f32)
                                .collect();
                            gpu.device.census_create_buffer_init(
                                &wgpu::util::BufferInitDescriptor {
                                    label: Some("tc_lut_mono"),
                                    contents: bytemuck::cast_slice(&values),
                                    usage: wgpu::BufferUsages::STORAGE,
                                },
                            )
                        })
                } else {
                    gpu.tables
                        .upload("tc_lut", bytemuck::cast_slice(&tc_lut.data), || {
                            let values: Vec<f32> = tc_lut.data.iter().map(|&v| v as f32).collect();
                            gpu.device.census_create_buffer_init(
                                &wgpu::util::BufferInitDescriptor {
                                    label: Some("tc_lut"),
                                    contents: bytemuck::cast_slice(&values),
                                    usage: wgpu::BufferUsages::STORAGE,
                                },
                            )
                        })
                };
                let shader = gpu.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
                    &[Uniform, read, read, write],
                );
                (
                    shader,
                    rgb_to_adapted_xyz,
                    tc_lut.size as u32,
                    u32::from(is_mono),
                    Some(buffer),
                )
            }
            crate::FrontPass::Mallett2019 { matrix } => {
                let shader = gpu.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/mallett_rgb_to_raw.wgsl"),
                    &[Uniform, read, write],
                );
                (shader, matrix, 0, 0, None)
            }
        };
        let columns = std::array::from_fn(|c| {
            [
                matrix[0][c] as f32,
                matrix[1][c] as f32,
                matrix[2][c] as f32,
                0.,
            ]
        });
        let params = FrontParams {
            width: 0,
            height: 0,
            lut_size,
            _pad: mono,
            columns,
        };
        Self {
            shader,
            params,
            lut,
        }
    }

    pub(super) fn bind(
        &self,
        gpu: &WgpuBackend,
        [width, height]: [u32; 2],
        input: &AuditBuffer,
        raw: &AuditBuffer,
    ) -> AuditBindGroup {
        let uniform = gpu.device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("front_params"),
            contents: bytemuck::bytes_of(&FrontParams {
                width,
                height,
                ..self.params
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        fn binding(index: u32, buffer: &AuditBuffer) -> AuditBindGroupEntry<'_> {
            AuditBindGroupEntry {
                binding: index,
                resource: buffer.as_entire_binding(),
            }
        }
        let group = |label, entries| {
            gpu.device
                .audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some(label),
                    layout: &self.shader.layout,
                    entries,
                })
        };
        if let Some(lut) = &self.lut {
            group(
                "bg_hanatos",
                &[
                    binding(0, &uniform),
                    binding(1, input),
                    binding(2, lut),
                    binding(3, raw),
                ],
            )
        } else {
            group(
                "bg_mallett",
                &[binding(0, &uniform), binding(1, input), binding(2, raw)],
            )
        }
    }
}

// An audited pass owns its own device scope. Keep that independent reference
// and the export route on the full resident chain.
#[cfg(not(feature = "resource-audit"))]
pub(super) mod boxes {
    use super::*;
    use std::time::Instant;
    use wgpu::BufferUsages as Usage;

    #[derive(Clone, Copy)]
    pub(in super::super) enum Method {
        Mean,
        Exact,
        Maxima,
        Maximum,
        Boosted(crate::HighlightBoostGpuParams),
    }

    // The existing highlight + camera prepass sums *post*-boost f32 values
    // in an f64 accumulator in row-major order. Fold the mapped raw plane
    // directly into disjoint cell rows. Never narrow the quotient, allocate
    // a full f64 image, or expose a mapped buffer outside this scoped join.
    fn exact_boxes(src: &[f32], [w, h]: [u32; 2], d: u32) -> Option<ImageBuf> {
        let (rw, rh) = (w.div_ceil(d), h.div_ceil(d));
        let mut data = Vec::new();
        let stride = rw as usize * 3;
        let len = stride * rh as usize;
        data.try_reserve_exact(len).ok()?;
        if data.capacity() > len { return None; }
        data.resize(len, 0.);
        let rows = rh as usize / 3;
        let (a, rest) = data.split_at_mut(rows * stride);
        let (b, c) = rest.split_at_mut(rows * stride);
        let mut valid = [true; 3];
        let [av, bv, cv] = &mut valid;
        crate::PreviewBands::for_pixels(src.len() / 3).run(
            [(0, a, av), (rows, b, bv), (2 * rows, c, cv)], |(sy, out, valid)| {
                let w = w as usize;
                let h = h as usize;
                let d = d as usize;
                for (j, line) in out.chunks_exact_mut(stride).enumerate() {
                    let y0 = (sy + j) * d;
                    let y1 = (y0 + d).min(h);
                    for (i, pixel) in line.chunks_exact_mut(3).enumerate() {
                        let x0 = i * d;
                        let x1 = (x0 + d).min(w);
                        let mut sum = [0f64; 3];
                        for y in y0..y1 {
                            let start = (y * w + x0) * 3;
                            for v in src[start..start + (x1 - x0) * 3].chunks_exact(3) {
                                for k in 0..3 { sum[k] += f64::from(v[k]); }
                            }
                        }
                        // Nonfinite values cannot disappear through f64
                        // addition; all finite f32 sums here fit into f64.
                        let count = ((x1 - x0) * (y1 - y0)) as f64;
                        for k in 0..3 {
                            *valid &= sum[k].is_finite();
                            pixel[k] = spektrafilm_math::precision::from_f64(sum[k] / count);
                        }
                    }
                }
            });
        valid.into_iter().all(|v| v).then(|| ImageBuf::from_data(rw, rh, data))
    }

    #[test]
    fn preview_exact_boxes_match_row_major_f64_and_reject_nonfinite_tail() {
        let (w,h)=(517u32,389u32);
        let mut src=(0..w*h*3).map(|i| match i%17 {
            0=>1.0e6, 1=>-1.0e6, _=>(i%91) as f32/73.-0.37,
        }).collect::<Vec<_>>();
        for d in [2u32,32,33,48,250,1024] {
            let got=exact_boxes(&src,[w,h],d).unwrap();
            let mut sum=vec![0f64;got.data.len()];
            let mut count=vec![0u32;got.data.len()/3];
            for (idx,pixel) in src.chunks_exact(3).enumerate() {
                let at=((idx as u32/w/d)*w.div_ceil(d)+(idx as u32%w/d)) as usize;
                count[at]+=1;
                for k in 0..3 { sum[at*3+k]+=f64::from(pixel[k]); }
            }
            for (i,value) in got.data.iter().enumerate() {
                assert_eq!(*value,spektrafilm_math::precision::from_f64(sum[i]/count[i/3] as f64));
            }
        }
        for value in [f32::NAN,f32::INFINITY,f32::NEG_INFINITY] {
            *src.last_mut().unwrap()=value;
            assert!(exact_boxes(&src,[w,h],48).is_none());
        }
    }

    pub(super) struct Pass<'a> {
        gpu: &'a WgpuBackend,
        exposure: crate::FrontPass<'a>,
        kernel: Option<FrontKernel>,
        downsample: Option<CachedPipelineRef>,
        method: Method,
        factor: u32,
        // Completed scratch planes. A shape change cannot accumulate
        // old and new surfaces. Never share a mapping between dispatches.
        input_scratch: Option<AuditBuffer>,
        scratch: Option<AuditBuffer>,
    }

    pub(in super::super) fn prepare<'a>(
        gpu: &'a WgpuBackend,
        front: &crate::FrontPass<'a>,
        factor: u32,
        method: Method,
    ) -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        let cpu_fold = matches!(method, Method::Boosted(_) | Method::Exact);
        if !gpu.is_healthy() || factor < 2 || factor > if cpu_fold { 1024 } else { 32 } {
            return None;
        }
        let _guard = gpu.acquire_dispatch();
        let source = match method {
            Method::Exact => None,
            Method::Mean => Some(include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl")),
            Method::Maxima => Some(include_str!("../../spektrafilm-shaders/wgsl/front_maximum.wgsl")),
            Method::Maximum => Some(include_str!("../../spektrafilm-shaders/wgsl/preview_front_max.wgsl")),
            Method::Boosted(hp) => {
                if !hp.max_raw_override.is_some_and(|v| v.is_finite() && v >= 0.) { return None; }
                None
            }
        };
        let downsample = source.map(|shader| gpu.cached_pipeline(shader,
            &[Uniform, Storage { read_only: true }, Storage { read_only: false }]));
        Some(Box::new(Pass {
            gpu,
            exposure: front.clone(),
            kernel: None,
            downsample,
            method,
            factor,
            input_scratch: None,
            scratch: None,
        }))
    }

    impl crate::FrontBoxPass for Pass<'_> {
        fn run(
            &mut self,
            data: &[f32],
            extent: [u32; 2],
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<ImageBuf> {
            self.reduce(data, None, extent, checkpoint)
        }

        fn run_checked(
            &mut self,
            input: &crate::ExportInput,
            extent: [u32; 2],
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<ImageBuf> {
            self.reduce(input, Some(input), extent, checkpoint)
        }
    }

    impl Pass<'_> {
        fn reduce(
            &mut self,
            data: &[f32],
            checked: Option<&crate::ExportInput>,
            [w, h]: [u32; 2],
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<ImageBuf> {
            let gpu = self.gpu;
            gpu.reset_thread_resident_progress();
            if !gpu.is_healthy() || !checkpoint() {
                return None;
            }
            let n = w.checked_mul(h)?;
            let bytes = u64::from(n) * 12;
            let align_map = |v: u64| v.next_multiple_of(wgpu::MAP_ALIGNMENT);
            let mapped_bytes = align_map(bytes);
            let limit = gpu.device.limits();
            let groups =
                point_dispatch_groups(n as u64, limit.max_compute_workgroups_per_dimension)?;
            let d = self.factor;
            let (rw, rh) = (w.div_ceil(d), h.div_ceil(d));
            if n == 0 || n > 1024 * 1024
                || mapped_bytes > gpu.max_storage_buffer_binding_size()
                || mapped_bytes > limit.max_buffer_size
                || rw.max(rh).div_ceil(16) > limit.max_compute_workgroups_per_dimension
                || data.len() != n as usize * 3
                || !checked.map_or_else(|| crate::finite_f32(data), |v| {
                    std::ptr::eq(&**v, data) && v.all_finite()
                })
            {
                return None;
            }

            let _guard = gpu.acquire_dispatch_while(&mut *checkpoint)?;
            if !gpu.is_healthy() { return None; }
            let setup = Instant::now();
            let mapped = gpu
                .device
                .features()
                .contains(wgpu::Features::MAPPABLE_PRIMARY_BUFFERS);
            let plane = |name, size, usage, mapped_at_creation| {
                gpu.device.census_create_buffer(&wgpu::BufferDescriptor {
                    label: Some(name),
                    size,
                    usage,
                    mapped_at_creation,
                })
            };
            let common = Usage::STORAGE | Usage::COPY_SRC | Usage::COPY_DST;
            let upload = Instant::now();
            // Preloaded primaries replace the normal input. On a staging
            // backend the explicit copy replaces the queue's staging write.
            // The upload is consumed once, never bound on another device.
            let mut prepared = checked.and_then(|input| input.ready.take())
                .filter(|(device, buffer)| {
                    *device == gpu.device && buffer.size() == bytes
                        && buffer.usage().contains(if mapped { common } else { Usage::COPY_SRC })
                });
            let prepared_primary = mapped && prepared.is_some();
            let a = if prepared_primary {
                prepared.take()?.1
            } else if mapped {
                if let Some(a) = self.input_scratch.take().filter(|buf| buf.size() >= mapped_bytes) {
                    let slice = a.slice(..mapped_bytes);
                    let (tx, rx) = std::sync::mpsc::channel();
                    slice.map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
                    gpu.await_maps(&rx, 1);
                    slice.get_mapped_range_mut()[..bytes as usize]
                        .copy_from_slice(bytemuck::cast_slice(data));
                    a.unmap();
                    a
                } else {
                    let a = plane("front_input", mapped_bytes, common | Usage::MAP_WRITE, true);
                    a.slice(..mapped_bytes)
                        .get_mapped_range_mut()[..bytes as usize]
                        .copy_from_slice(bytemuck::cast_slice(data));
                    a.unmap();
                    a
                }
            } else {
                let a = self
                    .input_scratch
                    .take()
                    .filter(|buf| buf.size() >= bytes)
                    .unwrap_or_else(|| plane("front_input", bytes, common, false));
                if prepared.is_none() {
                    gpu.queue
                        .census_write_buffer(&a, 0, bytemuck::cast_slice(data));
                }
                a
            };
            let upload_ms = upload.elapsed().as_secs_f64() * 1000.;
            let b_size = if mapped { mapped_bytes } else { bytes };
            let b = self
                .scratch
                .take()
                .filter(|b| b.size() >= b_size)
                .unwrap_or_else(|| {
                    plane(
                        "front_raw",
                        b_size,
                        if mapped {
                            common | Usage::MAP_READ
                        } else {
                            common
                        },
                        false,
                    )
                });
            // First upload is delayed until a validated strip is going
            // to submit. No pending write can escape a cancelled read.
            let kernel = self
                .kernel
                .get_or_insert_with(|| FrontKernel::new(gpu, &self.exposure));
            let front = kernel.bind(gpu, [w, h], &a, &b);
            let mut encoder = gpu.device.audit_create_command_encoder(&Default::default());
            if let Some((_, staging)) = &prepared {
                encoder.copy_buffer_to_buffer(staging, 0, &a, 0, bytes);
            }
            {
                let mut pass = encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&kernel.shader.pipeline);
                pass.set_bind_group(0, &front, &[]);
                pass.dispatch_workgroups(groups, 1, 1);
            }
            let reduced = if let Method::Boosted(hp) = self.method {
                let state = build_highlight_boost_state(&gpu.device, &hp, n, &b, gpu);
                state.encode_passes(&mut encoder);
                bytes
            } else if matches!(self.method, Method::Exact) {
                bytes
            } else {
                let job = self.downsample.as_ref()?;
                let params = gpu.device.tile_constant(&wgpu::util::BufferInitDescriptor {
                    label: Some("front_box"),
                    usage: Usage::UNIFORM,
                    contents: bytemuck::cast_slice(&[w, h, rw, rh, d, 0, 0, 0]),
                });
                let reduce = gpu.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("front_reduce"),
                    layout: &job.layout,
                    entries: &[
                        AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                        AuditBindGroupEntry { binding: 1, resource: b.as_entire_binding() },
                        AuditBindGroupEntry { binding: 2, resource: a.as_entire_binding() },
                    ],
                });
                let mut pass = encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&job.pipeline);
                pass.set_bind_group(0, &reduce, &[]);
                if matches!(self.method, Method::Maximum) {
                    let blocks = (n * 3).div_ceil(FRONT_MAXIMUM_SAMPLES);
                    pass.dispatch_workgroups(blocks, 1, 1);
                    u64::from(blocks) * 4
                } else {
                    pass.dispatch_workgroups(rw.div_ceil(16), rh.div_ceil(16), 1);
                    u64::from(rw * rh) * 12
                }
            };
            let reduced_map = align_map(reduced);
            let staging = (!mapped).then(|| {
                plane("front_readback", reduced_map, Usage::MAP_READ | Usage::COPY_DST, false)
            });
            let target = staging.as_ref().unwrap_or(&b);
            if matches!(self.method, Method::Boosted(_) | Method::Exact) {
                if staging.is_some() { encoder.copy_buffer_to_buffer(&b, 0, target, 0, reduced); }
            } else {
                encoder.copy_buffer_to_buffer(&a, 0, target, 0, reduced);
            }
            let setup_ms = setup.elapsed().as_secs_f64() * 1000.;
            failure_trace::reset();
            let mut attempt = ResidentBatchAttempt {
                stage: ResidentStage::Front,
                start: Instant::now(),
                completed: false,
            };
            let mut submission = gpu.submit_tracked(encoder.finish());
            let slice = target.slice(..reduced_map);
            let (tx, rx) = std::sync::mpsc::channel();
            slice.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(r);
            });
            gpu.await_maps(&rx, 1);
            submission.complete();
            attempt.completed = true;
            let ms = attempt.start.elapsed().as_secs_f64() * 1000.;
            WgpuBackend::record_batch(ResidentStage::Front, ms);
            THREAD_RESIDENT_PROGRESS.with(|v| {
                v.set(Some(ResidentBatchProgress {
                    stage: ResidentStage::Front,
                    completed_batches: 1,
                    batch_elapsed_ms: ms,
                    chain_gpu_wait_ms: ms,
                }))
            });
            let copy = Instant::now();
            let result = {
                let guard = slice.get_mapped_range();
                let pixels: &[f32] = bytemuck::cast_slice(&guard[..reduced as usize]);
                match self.method {
                    Method::Boosted(_) | Method::Exact => {
                        // The only submission and map are confirmed. Only this
                        // pass owns these private bytes. No GPU pool or
                        // callback can see them until after unmap and join.
                        // Leave the device free during the longer CPU fold.
                        drop(submission);
                        drop(_guard);
                        exact_boxes(pixels, [w, h], d)
                    }
                    Method::Maximum => pixels.iter().try_fold(0f32, |a, &b| {
                        (b.is_finite() && b >= 0.).then_some(a.max(b))
                    }).map(|maximum| ImageBuf::from_data(1, 1, f32_to_scalars(vec![maximum; 3]))),
                    _ => Some(ImageBuf::from_data(rw, rh, f32_to_scalars(pixels.to_vec()))),
                }
            };
            target.unmap();
            if matches!(self.method, Method::Boosted(_) | Method::Exact) && !gpu.is_healthy() { return None; }
            if !prepared_primary {
                self.input_scratch = Some(a);
            }
            self.scratch = Some(b);
            THREAD_TRANSFER_MS.with(|v| {
                let [setup, upload, read] = v.get();
                v.set([
                    setup + setup_ms,
                    upload + upload_ms,
                    read + copy.elapsed().as_secs_f64() * 1000.,
                ]);
            });
            result
        }
    }
}
