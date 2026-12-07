//! Execution of Halide-generated still-image kernels on Filmroom's resident device.
use super::{
    AuditBindGroupDescriptor, AuditBindGroupEntry, AuditBuffer, AuditDeviceExt, CensusDeviceExt,
    CensusQueueExt, WgpuBackend,
};
use std::borrow::Cow;
use std::collections::HashMap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::mpsc;

pub struct Buffer(AuditBuffer);

pub struct Pipeline {
    pipeline: wgpu::ComputePipeline,
    storage: wgpu::BindGroupLayout,
    uniforms: Option<wgpu::BindGroupLayout>,
}

impl WgpuBackend {
    fn fotu_checked<T>(&self, operation: impl FnOnce() -> T) -> Option<T> {
        let _guard = self.acquire_dispatch();
        for filter in [
            wgpu::ErrorFilter::OutOfMemory,
            wgpu::ErrorFilter::Internal,
            wgpu::ErrorFilter::Validation,
        ] {
            self.device.push_error_scope(filter);
        }
        let result = catch_unwind(AssertUnwindSafe(operation));
        let mut failed = false;
        for _ in 0..3 {
            if let Some(error) = pollster::block_on(self.device.pop_error_scope()) {
                #[cfg(not(target_os = "android"))]
                eprintln!("Fotufilm wgpu: {error}");
                #[cfg(target_os = "android")]
                let _ = error;
                failed = true;
            }
        }
        if failed {
            None
        } else {
            result.ok()
        }
    }

    pub fn fotu_allocate(&self, bytes: u64) -> Option<Buffer> {
        if bytes == 0 || bytes % 4 != 0 || bytes > self.max_storage_buffer_binding_size() {
            return None;
        }
        self.fotu_checked(|| {
            Buffer(self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("Fotufilm working buffer"),
                size: bytes,
                usage: wgpu::BufferUsages::STORAGE
                    | wgpu::BufferUsages::COPY_SRC
                    | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            }))
        })
    }

    pub fn fotu_write(&self, buffer: &Buffer, bytes: &[u8]) -> Option<()> {
        self.fotu_checked(|| self.queue.census_write_buffer(&buffer.0, 0, bytes))
    }

    pub fn fotu_read(&self, buffer: &Buffer, bytes: &mut [u8]) -> Option<()> {
        self.fotu_checked(|| {
            let staging = self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("Fotufilm readback"),
                size: bytes.len() as u64,
                usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            let mut encoder = self.device.audit_create_command_encoder(&Default::default());
            encoder.copy_buffer_to_buffer(&buffer.0, 0, &staging, 0, bytes.len() as u64);
            let mut submission = self.submit_tracked(encoder.finish());
            let (sender, receiver) = mpsc::channel();
            let slice = staging.slice(..);
            slice.map_async(wgpu::MapMode::Read, move |result| {
                let _ = sender.send(result);
            });
            self.await_maps(&receiver, 1);
            bytes.copy_from_slice(&slice.get_mapped_range());
            staging.unmap();
            submission.complete();
        })
    }

    pub fn fotu_pipeline(
        &self,
        code: &str,
        entry: &str,
        threads: [u32; 3],
        shared: u32,
        has_uniforms: bool,
    ) -> Option<Pipeline> {
        self.fotu_checked(|| {
            let module = self.device.create_shader_module(wgpu::ShaderModuleDescriptor {
                label: Some(entry),
                source: wgpu::ShaderSource::Wgsl(Cow::Borrowed(code)),
            });
            let constants = HashMap::from([
                ("wgsize_x".into(), f64::from(threads[0])),
                ("wgsize_y".into(), f64::from(threads[1])),
                ("wgsize_z".into(), f64::from(threads[2])),
                ("workgroup_mem_bytes".into(), f64::from(shared)),
            ]);
            let pipeline = self.device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some(entry),
                layout: None,
                module: &module,
                entry_point: Some(entry),
                compilation_options: wgpu::PipelineCompilationOptions {
                    constants: &constants,
                    ..Default::default()
                },
                cache: None,
            });
            Pipeline {
                storage: pipeline.get_bind_group_layout(0),
                uniforms: has_uniforms.then(|| pipeline.get_bind_group_layout(1)),
                pipeline,
            }
        })
    }

    pub fn fotu_dispatch(
        &self,
        pipeline: &Pipeline,
        buffers: &[&Buffer],
        uniforms: &[u32],
        groups: [u32; 3],
    ) -> Option<()> {
        self.fotu_checked(|| {
            let entries: Vec<_> = buffers
                .iter()
                .enumerate()
                .map(|(binding, buffer)| AuditBindGroupEntry {
                    binding: binding as u32,
                    resource: buffer.0.as_entire_binding(),
                })
                .collect();
            let storage = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: None,
                layout: &pipeline.storage,
                entries: &entries,
            });
            let uniforms = pipeline.uniforms.as_ref().map(|layout| {
                let buffer = self.device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: None,
                    contents: bytemuck::cast_slice(uniforms),
                    usage: wgpu::BufferUsages::UNIFORM,
                });
                self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: None,
                    layout,
                    entries: &[AuditBindGroupEntry {
                        binding: 0,
                        resource: buffer.as_entire_binding(),
                    }],
                })
            });
            let mut encoder = self.device.audit_create_command_encoder(&Default::default());
            {
                let mut pass = encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&pipeline.pipeline);
                pass.set_bind_group(0, &storage, &[]);
                if let Some(uniforms) = &uniforms {
                    pass.set_bind_group(1, uniforms, &[]);
                }
                pass.dispatch_workgroups(groups[0], groups[1], groups[2]);
            }
            let mut submission = self.submit_tracked(encoder.finish());
            let (sender, receiver) = mpsc::channel();
            self.queue.on_submitted_work_done(move || {
                let _ = sender.send(Ok(()));
            });
            self.await_maps(&receiver, 1);
            submission.complete();
        })
    }
}
