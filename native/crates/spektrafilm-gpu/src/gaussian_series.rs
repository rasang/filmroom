//! Whole-frame diffusion Gaussians. The source and horizontal intermediate
//! are shared. Two independently mappable vertical outputs replace the old
//! vertical output and staging buffer, inside the same four-plane budget.
use super::{
    AuditBuffer, CensusDeviceExt, ImageBuf, ResidentBatchAttempt, ResidentStage, WgpuBackend,
    failure_trace,
};
use wgpu::BufferUsages as U;

impl WgpuBackend {
    pub(super) fn write_gaussian_input(input: &AuditBuffer, img: &ImageBuf) {
        {
            let mut view = input.slice(..).get_mapped_range_mut();
            let pixels = bytemuck::cast_slice_mut::<u8, f32>(&mut view[..img.data.len() * 4]);
            #[cfg(feature = "precision-f64")]
            {
                let bands = crate::PreviewBands::for_pixels(img.pixel_count());
                let n = pixels.len().div_ceil(bands.stripes());
                let jobs = pixels.chunks_mut(n).zip(img.data.chunks(n)).collect();
                bands.run_many(jobs, |(dst, src)| {
                    for (d, &s) in dst.iter_mut().zip(src) {
                        *d = s as f32;
                    }
                });
            }
            #[cfg(not(feature = "precision-f64"))]
            pixels.copy_from_slice(&img.data);
        }
        input.unmap();
    }

    pub(super) fn map_gaussian_series(
        &self,
        img: &ImageBuf,
        sigmas: &[f32],
        checkpoint: &mut dyn FnMut() -> bool,
        consume: &mut dyn FnMut(&[f32]),
    ) -> bool {
        if sigmas.is_empty() || !sigmas.iter().all(|s| s.is_finite() && *s > 0.) || !checkpoint() {
            return false;
        }
        let bytes = img.data.len() as u64 * 4;
        let size = bytes.next_multiple_of(wgpu::MAP_ALIGNMENT);
        let create = |label, extra: U| {
            self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size,
                usage: U::STORAGE | extra,
                mapped_at_creation: extra.contains(U::MAP_WRITE),
            })
        };
        let input = create("blur_in", U::MAP_WRITE);
        Self::write_gaussian_input(&input, img);
        let mid = create("blur_mid", U::empty());
        let outputs = [create("blur_out", U::MAP_READ), create("blur_out", U::MAP_READ)];

        let submit = |index: usize| {
            let _guard = self.acquire_dispatch();
            let dst = &outputs[index % 2];
            let command = self.gaussian_command(
                [img.width, img.height],
                [0, 0, img.width, img.height],
                sigmas[index],
                [&input, &mid, dst],
                None,
            );
            failure_trace::reset();
            let observed = ResidentBatchAttempt {
                stage: ResidentStage::CameraOptics,
                start: std::time::Instant::now(),
                completed: false,
            };
            let submission = self.submit_tracked(command);
            let (tx, rx) = std::sync::mpsc::channel();
            dst.slice(..).map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(r);
            });
            (submission, observed, rx)
        };
        let mut pending = Some(submit(0));
        for index in 0..sigmas.len() {
            let (mut work, mut batch, rx) = pending.take().unwrap();
            self.await_maps(&rx, 1);
            work.complete();
            batch.completed = true;
            Self::record_batch(batch.stage, batch.start.elapsed().as_secs_f64() * 1000.);
            let result = &outputs[index % 2];
            // Only one pending submission. If progress cancels the operation,
            // the next iteration retires it before any return to the caller.
            if !checkpoint() {
                result.unmap();
                return false;
            }
            if index + 1 < sigmas.len() {
                pending = Some(submit(index + 1));
            }
            {
                let view = result.slice(..).get_mapped_range();
                consume(bytemuck::cast_slice(&view[..bytes as usize]));
            }
            result.unmap();
        }
        checkpoint()
    }
}
