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
        let (shader, matrix, lut_size, lut) = match front {
            crate::FrontPass::Hanatos2025 {
                tc_lut,
                rgb_to_adapted_xyz,
            } => {
                let buffer =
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
                        });
                let shader = gpu.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
                    &[Uniform, read, read, write],
                );
                (shader, rgb_to_adapted_xyz, tc_lut.size as u32, Some(buffer))
            }
            crate::FrontPass::Mallett2019 { matrix } => {
                let shader = gpu.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/mallett_rgb_to_raw.wgsl"),
                    &[Uniform, read, write],
                );
                (shader, matrix, 0, None)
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
            _pad: 0,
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

    pub(super) struct Pass<'a> {
        gpu: &'a WgpuBackend,
        exposure: crate::FrontPass<'a>,
        kernel: Option<FrontKernel>,
        downsample: CachedPipelineRef,
        factor: u32,
        // One completed scratch plane. A shape change cannot accumulate
        // old and new surfaces. Never share a mapping between dispatches.
        scratch: Option<AuditBuffer>,
    }

    pub(in super::super) fn prepare<'a>(
        gpu: &'a WgpuBackend,
        front: &crate::FrontPass<'a>,
        factor: u32,
        maximum: bool,
    ) -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        if !gpu.is_healthy() || !(2..=32).contains(&factor) {
            return None;
        }
        let _guard = gpu.acquire_dispatch();
        let downsample = gpu.cached_pipeline(
            if maximum { include_str!("../../spektrafilm-shaders/wgsl/front_maximum.wgsl") }
            else { include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl") },
            &[
                Uniform,
                Storage { read_only: true },
                Storage { read_only: false },
            ],
        );
        Some(Box::new(Pass {
            gpu,
            exposure: front.clone(),
            kernel: None,
            downsample,
            factor,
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
            let limit = gpu.device.limits();
            let groups =
                point_dispatch_groups(n as u64, limit.max_compute_workgroups_per_dimension)?;
            let d = self.factor;
            let (rw, rh) = (w.div_ceil(d), h.div_ceil(d));
            if n > 1024 * 1024
                || bytes > gpu.max_storage_buffer_binding_size()
                || bytes > limit.max_buffer_size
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
            let a = if mapped && prepared.is_some() {
                prepared.take()?.1
            } else if mapped {
                let a = plane("front_input", bytes, common | Usage::MAP_WRITE, true);
                a.slice(..)
                    .get_mapped_range_mut()
                    .copy_from_slice(bytemuck::cast_slice(data));
                a.unmap();
                a
            } else {
                let a = plane("front_input", bytes, common, false);
                if prepared.is_none() {
                    gpu.queue
                        .census_write_buffer(&a, 0, bytemuck::cast_slice(data));
                }
                a
            };
            let upload_ms = upload.elapsed().as_secs_f64() * 1000.;
            let b = self
                .scratch
                .take()
                .filter(|b| b.size() >= bytes)
                .unwrap_or_else(|| {
                    plane(
                        "front_raw",
                        bytes,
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
            let params = gpu
                .device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("front_box"),
                    usage: Usage::UNIFORM,
                    contents: bytemuck::cast_slice(&[w, h, rw, rh, d, 0, 0, 0]),
                });
            let reduce = gpu
                .device
                .audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("front_reduce"),
                    layout: &self.downsample.layout,
                    entries: &[
                        AuditBindGroupEntry {
                            binding: 0,
                            resource: params.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: b.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 2,
                            resource: a.as_entire_binding(),
                        },
                    ],
                });
            let mut encoder = gpu.device.audit_create_command_encoder(&Default::default());
            if let Some((_, staging)) = &prepared {
                encoder.copy_buffer_to_buffer(staging, 0, &a, 0, bytes);
            }
            for (job, bg, x, y) in [
                (&kernel.shader, &front, groups, 1),
                (&self.downsample, &reduce, rw.div_ceil(16), rh.div_ceil(16)),
            ] {
                let mut pass = encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&job.pipeline);
                pass.set_bind_group(0, bg, &[]);
                pass.dispatch_workgroups(x, y, 1);
            }
            let reduced = u64::from(rw * rh) * 12;
            let staging = (!mapped).then(|| {
                plane(
                    "front_readback",
                    reduced,
                    Usage::MAP_READ | Usage::COPY_DST,
                    false,
                )
            });
            let target = staging.as_ref().unwrap_or(&b);
            encoder.copy_buffer_to_buffer(&a, 0, target, 0, reduced);
            let setup_ms = setup.elapsed().as_secs_f64() * 1000.;
            failure_trace::reset();
            let mut attempt = ResidentBatchAttempt {
                stage: ResidentStage::Front,
                start: Instant::now(),
                completed: false,
            };
            let mut submission = gpu.submit_tracked(encoder.finish());
            let slice = target.slice(..reduced);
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
            let pixels = bytemuck::cast_slice(&slice.get_mapped_range()).to_vec();
            target.unmap();
            self.scratch = Some(b);
            THREAD_TRANSFER_MS.with(|v| {
                let [setup, upload, read] = v.get();
                v.set([
                    setup + setup_ms,
                    upload + upload_ms,
                    read + copy.elapsed().as_secs_f64() * 1000.,
                ]);
            });
            Some(ImageBuf::from_data(rw, rh, f32_to_scalars(pixels)))
        }
    }
}
