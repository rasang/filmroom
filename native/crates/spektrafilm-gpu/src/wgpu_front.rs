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

#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct FrontHeadroomParams {
    width: u32,
    height: u32,
    lut_size: u32,
    mono: u32,
    columns: [[f32; 4]; 3],
    boost_ev: f32,
    boost_range: f32,
    protect_ev: f32,
    headroom_ev: f32,
    headroom_from_ev: f32,
    headroom_to_ev: f32,
    original_max: f32,
    _pad: f32,
}

// Each RGB lookup is a single aligned load. Mono tables remain compact:
// four scalar lookups share a vec4, including a padded final word.
pub(super) fn pack_tc_rgb(data: &[f64]) -> Vec<[f32; 4]> {
    data.chunks_exact(3).map(|v| [v[0] as f32, v[1] as f32, v[2] as f32, 0.]).collect()
}

fn resolve_tc_lut(
    gpu: &WgpuBackend,
    tc_lut: &spektrafilm_math::spectral::TcLut,
    _tables: Option<&crate::PreparedGpuTables>,
) -> (bool, AuditBuffer) {
    let key: &[u8] = bytemuck::cast_slice(&tc_lut.data);
    let roles = &["tc_lut_mono", "tc_lut"];
    let lookup = || gpu.tables.find_any(roles, key);
    #[cfg(not(feature = "resource-audit"))]
    let hit = _tables.filter(|t| t.tc_lut().is_some_and(|tc| std::ptr::eq(tc, tc_lut)))
        .map_or_else(lookup, |t| gpu.tables.versioned(roles, key, t));
    #[cfg(feature = "resource-audit")]
    let hit = lookup();
    if let Some((slot, buffer)) = hit {
        return (slot == "tc_lut_mono", buffer);
    }
    let is_mono = tc_lut.data.len() >= 3
        && tc_lut.data.len() % 3 == 0
        && tc_lut
            .data
            .chunks_exact(3)
            .all(|c| c[0] == c[1] && c[1] == c[2]);
    let buffer = if is_mono {
        gpu.tables.upload("tc_lut_mono", key, || {
            let mut values: Vec<f32> = tc_lut
                .data
                .chunks_exact(3)
                .map(|c| c[0] as f32)
                .collect();
            values.resize(values.len().next_multiple_of(4), 0.);
            gpu.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("tc_lut_mono"),
                    contents: bytemuck::cast_slice(&values),
                    usage: wgpu::BufferUsages::STORAGE,
                })
        })
    } else {
        gpu.tables.upload("tc_lut", key, || {
            let values = pack_tc_rgb(&tc_lut.data);
            gpu.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("tc_lut"),
                    contents: bytemuck::cast_slice(&values),
                    usage: wgpu::BufferUsages::STORAGE,
                })
        })
    };
    (is_mono, buffer)
}

pub(super) struct FrontKernel {
    pub(super) shader: CachedPipelineRef,
    params: FrontParams,
    headroom: Option<FrontHeadroomParams>,
    lut: Option<AuditBuffer>,
}

impl FrontKernel {
    pub(super) fn new(gpu: &WgpuBackend, front: &crate::FrontPass<'_>, tables: Option<&crate::PreparedGpuTables>) -> Self {
        let read = Storage { read_only: true };
        let write = Storage { read_only: false };
        let (shader, matrix, lut_size, mono, lut) = match front {
            crate::FrontPass::Hanatos2025 {
                tc_lut,
                rgb_to_adapted_xyz,
            } => {
                let (is_mono, buffer) = resolve_tc_lut(gpu, tc_lut, tables);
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
            headroom: None,
            lut,
        }
    }

    pub(super) fn new_with_headroom(
        gpu: &WgpuBackend,
        front: &crate::FrontPass<'_>,
        hp: &crate::HighlightBoostGpuParams,
        tables: Option<&crate::PreparedGpuTables>,
    ) -> Option<Self> {
        if cfg!(feature = "resource-audit") || hp.headroom_ev == 0.0 {
            return None;
        }
        let original_max = hp.max_raw_override.filter(|v| v.is_finite() && *v >= 0.0)?;
        let crate::FrontPass::Hanatos2025 {
            tc_lut,
            rgb_to_adapted_xyz,
        } = front
        else {
            return None;
        };
        let read = Storage { read_only: true };
        let write = Storage { read_only: false };
        let (is_mono, buffer) = resolve_tc_lut(gpu, tc_lut, tables);
        let shader = gpu.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/hanatos_headroom_fused.wgsl"),
            &[Uniform, read, read, write],
        );
        let columns = std::array::from_fn(|c| {
            [
                rgb_to_adapted_xyz[0][c] as f32,
                rgb_to_adapted_xyz[1][c] as f32,
                rgb_to_adapted_xyz[2][c] as f32,
                0.,
            ]
        });
        let lut_size = tc_lut.size as u32;
        let mono = u32::from(is_mono);
        Some(Self {
            shader,
            params: FrontParams {
                width: 0,
                height: 0,
                lut_size,
                _pad: mono,
                columns,
            },
            headroom: Some(FrontHeadroomParams {
                width: 0,
                height: 0,
                lut_size,
                mono,
                columns,
                boost_ev: hp.boost_ev,
                boost_range: hp.boost_range,
                protect_ev: hp.protect_ev,
                headroom_ev: hp.headroom_ev,
                headroom_from_ev: hp.headroom_from_ev,
                headroom_to_ev: hp.headroom_to_ev,
                original_max,
                _pad: 0.0,
            }),
            lut: Some(buffer),
        })
    }

    pub(super) fn new_hanatos_for_pipeline(
        gpu: &WgpuBackend,
        front: &crate::FrontPass<'_>,
        shader: CachedPipelineRef,
        tables: Option<&crate::PreparedGpuTables>,
    ) -> Option<Self> {
        let crate::FrontPass::Hanatos2025 {
            tc_lut,
            rgb_to_adapted_xyz,
        } = front
        else {
            return None;
        };
        let (is_mono, buffer) = resolve_tc_lut(gpu, tc_lut, tables);
        let columns = std::array::from_fn(|c| {
            [
                rgb_to_adapted_xyz[0][c] as f32,
                rgb_to_adapted_xyz[1][c] as f32,
                rgb_to_adapted_xyz[2][c] as f32,
                0.,
            ]
        });
        Some(Self {
            shader,
            params: FrontParams {
                width: 0,
                height: 0,
                lut_size: tc_lut.size as u32,
                _pad: u32::from(is_mono),
                columns,
            },
            headroom: None,
            lut: Some(buffer),
        })
    }

    pub(super) fn bind(
        &self,
        gpu: &WgpuBackend,
        extent: [u32; 2],
        input: &AuditBuffer,
        raw: &AuditBuffer,
    ) -> AuditBindGroup {
        self.bind_with_extras(gpu, extent, input, raw, None, None)
    }

    pub(super) fn bind_with_extras(
        &self,
        gpu: &WgpuBackend,
        [width, height]: [u32; 2],
        input: &AuditBuffer,
        raw: &AuditBuffer,
        area: Option<&AuditBuffer>,
        field: Option<&AuditBuffer>,
    ) -> AuditBindGroup {
        let uniform = if let Some(hp) = self.headroom {
            gpu.device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("front_headroom_params"),
                contents: bytemuck::bytes_of(&FrontHeadroomParams {
                    width,
                    height,
                    ..hp
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            })
        } else {
            gpu.device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("front_params"),
                contents: bytemuck::bytes_of(&FrontParams {
                    width,
                    height,
                    ..self.params
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            })
        };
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
        if let (Some(lut), Some(params), Some(scattered)) = (&self.lut, area, field) {
            group("bg_hanatos_field", &[
                binding(0, &uniform), binding(1, input), binding(2, lut), binding(3, raw),
                binding(4, params), binding(5, scattered),
            ])
        } else if let (Some(lut), Some(area)) = (&self.lut, area) {
            group("bg_hanatos_area", &[
                binding(0, &uniform), binding(1, input), binding(2, lut), binding(3, raw),
                binding(4, area),
            ])
        } else if let Some(lut) = &self.lut {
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
        MaxAndExact,
        Maxima,
        Maximum,
        Boosted(crate::HighlightBoostGpuParams),
    }

    // The existing highlight + camera prepass sums *post*-boost f32 values
    // in an f64 accumulator in row-major order. Scan each mapped input row
    // sequentially ONCE into a per-band L1-sized row accumulator (rw * 3 f64s)
    // so WC/unified memory sees purely linear reads while preserving the exact
    // row-major f64 sum order bit-for-bit. Also optionally folds strip maximum.
    fn exact_boxes_inner(src: &[f32], [w, h]: [u32; 2], d: u32) -> Option<(ImageBuf, f32)> {
        let (rw, rh) = (w.div_ceil(d), h.div_ceil(d));
        let mut data = Vec::new();
        let stride = rw as usize * 3;
        let len = stride * rh as usize;
        data.try_reserve_exact(len).ok()?;
        if data.capacity() > len { return None; }
        data.resize(len, 0.);

        let bands = crate::PreviewBands::for_pixels(src.len() / 3);
        let n_stripes = bands.stripes().min(rh as usize).max(1);
        let base_rows = rh as usize / n_stripes;
        let rem = rh as usize % n_stripes;
        let mut valid = vec![true; n_stripes];
        let mut maxes = vec![0.0f32; n_stripes];

        let mut work = Vec::with_capacity(n_stripes);
        let mut rest_out = data.as_mut_slice();
        let mut rest_valid = valid.as_mut_slice();
        let mut rest_max = maxes.as_mut_slice();
        let mut sy = 0usize;
        for i in 0..n_stripes {
            let take_rows = base_rows + usize::from(i < rem);
            let (out_chunk, next_out) = rest_out.split_at_mut(take_rows * stride);
            let (v_slot, next_v) = rest_valid.split_at_mut(1);
            let (m_slot, next_m) = rest_max.split_at_mut(1);
            work.push((sy, out_chunk, &mut v_slot[0], &mut m_slot[0]));
            sy += take_rows;
            rest_out = next_out;
            rest_valid = next_v;
            rest_max = next_m;
        }

        bands.run_many(work, |(sy, out, valid, max_out)| {
            let w = w as usize;
            let h = h as usize;
            let d = d as usize;
            // Accumulate complete columns of cells. At most 12 KiB of
            // mapped RGB and 12 KiB of f64 sums per worker (d >= 2).
            // A contiguous read on UMA avoids repeatedly touching the
            // driver's memory while adding and taking the maximum.
            let cells = (1024 / d).max(1).min(rw as usize);
            let mut sums = vec![0.0f64; cells * 3];
            let stage = src.len() >= 256 * 1024 * 3;
            let mut staged = if stage { vec![0.0f32; (cells*d).min(w)*3] } else { Vec::new() };
            let mut local_max = 0.0f32;
            let mut ok = true;
            for (j, line) in out.chunks_exact_mut(stride).enumerate() {
                let y0 = (sy + j) * d;
                let y1 = (y0 + d).min(h);
                for (block, dst) in line.chunks_mut(cells * 3).enumerate() {
                    let x0 = block * cells * d;
                    let x1 = (x0 + cells * d).min(w);
                    let sums = &mut sums[..dst.len()];
                    sums.fill(0.0);
                    for y in y0..y1 {
                        let row = &src[(y * w + x0) * 3..(y * w + x1) * 3];
                        let row = if stage {
                            staged[..row.len()].copy_from_slice(row);
                            &staged[..row.len()]
                        } else { row };
                        for (acc, group) in sums.chunks_exact_mut(3).zip(row.chunks(d*3)) {
                            let (mut r, mut g, mut b) = (acc[0], acc[1], acc[2]);
                            for pixel in group.chunks_exact(3) {
                                r += f64::from(pixel[0]);
                                g += f64::from(pixel[1]);
                                b += f64::from(pixel[2]);
                                if pixel[0] > local_max { local_max = pixel[0]; }
                                if pixel[1] > local_max { local_max = pixel[1]; }
                                if pixel[2] > local_max { local_max = pixel[2]; }
                            }
                            acc.copy_from_slice(&[r, g, b]);
                        }
                    }
                    for (i, (pixel, acc)) in dst.chunks_exact_mut(3).zip(sums.chunks_exact(3)).enumerate() {
                        let count = ((x1 - x0 - i*d).min(d) * (y1-y0)) as f64;
                        for c in 0..3 {
                            ok &= acc[c].is_finite();
                            pixel[c] = spektrafilm_math::precision::from_f64(acc[c] / count);
                        }
                    }
                }
            }
            *valid = ok;
            *max_out = local_max;
        });
        if !valid.into_iter().all(|v| v) {
            return None;
        }
        let strip_max = maxes.into_iter().fold(0.0f32, f32::max);
        Some((ImageBuf::from_data(rw, rh, data), strip_max))
    }

    #[cfg(test)]
    fn exact_boxes(src: &[f32], extent: [u32; 2], d: u32) -> Option<ImageBuf> {
        exact_boxes_inner(src, extent, d).map(|(img, _)| img)
    }

    // Validate exactly the group counts used by each area kernel, before
    // taking one-shot uploads or writing anything to the queue.
    fn area_groups(size: [u32; 2], fused_mean: bool, limit: u32) -> Option<[u32; 2]> {
        let edge = if fused_mean { 8 } else { 16 };
        let groups = size.map(|n| n.div_ceil(edge));
        groups.iter().all(|&g| (1..=limit).contains(&g)).then_some(groups)
    }

    #[test]
    fn area_groups_bound_both_axes_at_the_actual_kernel_width() {
        for size in [[524_288, 1], [1, 524_288]] {
            assert_eq!(area_groups(size, true, 65_535), None);
            assert_eq!(area_groups(size, false, 65_535), Some(size.map(|n| n.div_ceil(16))));
            assert_eq!(area_groups(size, true, 65_536), Some(size.map(|n| n.div_ceil(8))));
        }
        assert_eq!(area_groups([524_280, 9], true, 65_535), Some([65_535, 2]));
        assert_eq!(area_groups([0, 1], false, 65_535), None);
    }

    #[test]
    fn preview_exact_boxes_match_row_major_f64_and_reject_nonfinite_tail() {
        let (w,h)=(1297u32,213u32);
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

    #[test]
    fn delayed_exact_boxes_use_the_preceding_map_and_drop_cleanly() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        if !gpu.mappable_primary_buffers() { return; }
        let front = crate::FrontPass::Mallett2019 {
            matrix: [[0.9,0.05,0.08],[0.7,0.77,0.3],[0.02,0.2,1.1]],
        };
        let mut ordinary = prepare(&gpu, &front, 5, Method::Exact).unwrap();
        let mut delayed = prepare(&gpu, &front, 5, Method::Exact).unwrap();
        assert!(delayed.supports_delayed_exact());
        let mut expected: Option<ImageBuf> = None;
        let check = |a: ImageBuf, b: ImageBuf| {
            assert_eq!((a.width,a.height), (b.width,b.height));
            assert_eq!(a.data.len(), b.data.len());
            assert!(a.data.iter().zip(b.data).all(|(x,y)| x.to_bits() == y.to_bits()));
        };
        for [w, h] in [[601,435], [601,435], [601,435], [65,31], [7,3]] {
            let data: Vec<_> = (0..w*h*3).map(|i| (i%71) as f32/41.-0.003).collect();
            let reference = ordinary.run(&data, [w,h], &mut || true).unwrap();
            let input = gpu.preupload_export_rows(&data, w as usize*3, w as usize, h as usize, 0).unwrap();
            let received = delayed.queue_exact(&[], Some(&input), [w,h], &mut || true).unwrap();
            match (received, expected.take()) {
                (None, None) => (),
                (Some(a), Some(b)) => check(a, b),
                _ => panic!("out-of-order strip"),
            }
            expected = Some(reference);
        }
        check(delayed.finish_exact().unwrap(), expected.unwrap());
        assert!(delayed.finish_exact().is_none());
        assert!(delayed.queue_exact(&[1.; 3], None, [1, 1], &mut || true).unwrap().is_none());
        assert!(delayed.queue_exact(&[1.; 3], None, [1, 1], &mut || false).is_none());
        drop(delayed);
        assert!(ordinary.run(&[1.; 3], [1, 1], &mut || true).is_some());
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());
    }

    const FRONT_MAX_FUSED_PIXELS: u32 = 2048;

    /// A completed private direct map. Dropping a cancelled pass discards
    /// this strip without publishing a partial host reduction.
    struct MappedStrip {
        buffer: AuditBuffer,
        extent: [u32; 2],
        bytes: u64,
    }

    impl Drop for MappedStrip {
        fn drop(&mut self) { self.buffer.unmap(); }
    }

    pub(super) struct Pass<'a> {
        gpu: &'a WgpuBackend,
        exposure: crate::FrontPass<'a>,
        kernel: Option<FrontKernel>,
        reduction_kernel: Option<FrontKernel>,
        downsample: Option<CachedPipelineRef>,
        fused_reduce: Option<CachedPipelineRef>,
        method: Method,
        factor: u32,
        boxes_needed: bool,
        last_max: Option<f32>,
        // Completed scratch planes. A shape change cannot accumulate
        // old and new surfaces. Never share a mapping between dispatches.
        input_scratch: Option<AuditBuffer>,
        scratch: Option<AuditBuffer>,
        previous: Option<MappedStrip>,
    }

    impl Drop for Pass<'_> {
        fn drop(&mut self) {
            self.gpu.clear_preupload_pool();
        }
    }

    pub(in super::super) fn prepare<'a>(
        gpu: &'a WgpuBackend,
        front: &crate::FrontPass<'a>,
        factor: u32,
        method: Method,
    ) -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        let cpu_fold = matches!(method, Method::Boosted(_) | Method::Exact | Method::MaxAndExact);
        if !gpu.is_healthy() || factor < 2 || factor > if cpu_fold { 1024 } else { 32 } {
            return None;
        }
        let _guard = gpu.acquire_dispatch();
        // Large boxes would serialize too many independent lookups in a
        // single lane. Retain the separate front and downsample there.
        let fuse_mean = matches!(method, Method::Mean) && factor <= 8
            && matches!(front, crate::FrontPass::Hanatos2025 { .. });
        let source = match method {
            Method::Mean if fuse_mean => None,
            Method::Exact => None,
            Method::Mean => Some(include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl")),
            Method::Maxima => Some(include_str!("../../spektrafilm-shaders/wgsl/front_maximum.wgsl")),
            Method::Maximum | Method::MaxAndExact => Some(include_str!("../../spektrafilm-shaders/wgsl/preview_front_max.wgsl")),
            Method::Boosted(hp) => {
                if !hp.max_raw_override.is_some_and(|v| v.is_finite() && v >= 0.) { return None; }
                None
            }
        };
        let downsample = source.map(|shader| gpu.cached_pipeline(shader,
            &[Uniform, Storage { read_only: true }, Storage { read_only: false }]));
        let fused_reduce = if fuse_mean {
            let read = Storage { read_only: true };
            Some(gpu.cached_entry("area_mean",
                include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
                &[Uniform, read, read, Storage { read_only: false }, Uniform]))
        } else { (matches!(method, Method::Maximum | Method::MaxAndExact)
            && matches!(front, crate::FrontPass::Hanatos2025 { .. }))
        .then(|| {
            let read = Storage { read_only: true };
            let write = Storage { read_only: false };
            gpu.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/front_max_fused.wgsl"),
                &[Uniform, read, read, write],
            )
        }) };
        Some(Box::new(Pass {
            gpu,
            exposure: front.clone(),
            kernel: None,
            reduction_kernel: None,
            downsample,
            fused_reduce,
            method,
            factor,
            boxes_needed: true,
            last_max: None,
            input_scratch: None,
            scratch: None,
            previous: None,
        }))
    }

    impl crate::FrontBoxPass for Pass<'_> {
        fn run(
            &mut self,
            data: &[f32],
            extent: [u32; 2],
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<ImageBuf> {
            self.reduce(data, None, extent, false, checkpoint)?
        }

        fn run_checked(
            &mut self,
            input: &crate::ExportInput,
            extent: [u32; 2],
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<ImageBuf> {
            self.reduce(input, Some(input), extent, false, checkpoint)?
        }

        fn supports_delayed_exact(&self) -> bool {
            matches!(self.method, Method::Exact | Method::Boosted(_))
                && self.gpu.mappable_primary_buffers()
        }

        fn queue_exact(&mut self, data: &[f32], input: Option<&crate::ExportInput>,
            extent: [u32; 2], checkpoint: &mut dyn FnMut() -> bool) -> Option<Option<ImageBuf>> {
            if !self.supports_delayed_exact() { return None; }
            self.reduce(input.map_or(data, |v| &**v), input, extent, true, checkpoint)
        }

        fn finish_exact(&mut self) -> Option<ImageBuf> {
            self.fold_previous()
        }

        fn last_strip_maximum(&self) -> Option<f32> {
            self.last_max
        }

        fn set_boxes_needed(&mut self, needed: bool) {
            self.boxes_needed = needed;
        }
    }

    impl Pass<'_> {
        fn fold_previous(&mut self) -> Option<ImageBuf> {
            let previous = self.previous.take()?;
            let start = Instant::now();
            let (image, maximum) = {
                let size = previous.bytes.next_multiple_of(wgpu::MAP_ALIGNMENT);
                let mapped = previous.buffer.slice(..size).get_mapped_range();
                let values: &[f32] = bytemuck::cast_slice(&mapped[..previous.bytes as usize]);
                exact_boxes_inner(values, previous.extent, self.factor)?
            };
            self.scratch = Some(previous.buffer.clone());
            drop(previous);
            THREAD_TRANSFER_MS.with(|v| {
                let [setup, upload, read] = v.get();
                v.set([setup, upload, read + start.elapsed().as_secs_f64() * 1000.]);
            });
            self.last_max = Some(maximum);
            Some(image)
        }

        fn reduce(
            &mut self,
            data: &[f32],
            checked: Option<&crate::ExportInput>,
            [w, h]: [u32; 2],
            delay: bool,
            checkpoint: &mut dyn FnMut() -> bool,
        ) -> Option<Option<ImageBuf>> {
            if !delay && self.previous.is_some() { return None; }
            let gpu = self.gpu;
            self.last_max = None;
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
            let use_mean = matches!(self.method, Method::Mean) && self.fused_reduce.is_some();
            let [gx, gy] = area_groups([rw, rh], use_mean, limit.max_compute_workgroups_per_dimension)?;
            if n == 0 || n > 1024 * 1024
                || mapped_bytes > gpu.max_storage_buffer_binding_size()
                || mapped_bytes > limit.max_buffer_size
                || checked.map_or(data.len(), crate::ExportInput::len) != n as usize * 3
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
                    *device == gpu.device && buffer.size() >= bytes
                        && buffer.usage().contains(if mapped { common } else { Usage::COPY_SRC })
                });
            if prepared.is_none() && data.len() != n as usize * 3 { return None; }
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
            let effective_cpu_fold = match self.method {
                Method::Boosted(_) | Method::Exact => true,
                Method::MaxAndExact => self.boxes_needed,
                _ => false,
            };
            let fused_blocks = n.div_ceil(FRONT_MAX_FUSED_PIXELS);
            let use_fused_max = !effective_cpu_fold
                && matches!(self.method, Method::Maximum | Method::MaxAndExact)
                && self.fused_reduce.is_some()
                && fused_blocks <= limit.max_compute_workgroups_per_dimension;
            let b_size = if use_mean {
                align_map(u64::from(rw * rh) * 12)
            } else if use_fused_max {
                align_map(u64::from(fused_blocks) * 4)
            } else if mapped {
                mapped_bytes
            } else {
                bytes
            };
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
            let mut encoder = gpu.device.audit_create_command_encoder(&Default::default());
            if let Some((_, staging)) = &prepared {
                encoder.copy_buffer_to_buffer(staging, 0, &a, 0, bytes);
            }
            let (front, reduced, output_in_b) = if use_fused_max || use_mean {
                let fused = self.fused_reduce.as_ref()?;
                let kernel = self.reduction_kernel.get_or_insert_with(|| {
                    FrontKernel::new_hanatos_for_pipeline(gpu, &self.exposure, fused.clone(), None)
                        .expect("fused reduction requires Hanatos2025 front")
                });
                let area = use_mean.then(|| gpu.device.tile_constant(&wgpu::util::BufferInitDescriptor {
                    label: Some("front_area"), usage: Usage::UNIFORM,
                    contents: bytemuck::cast_slice(&[rw, rh, d, 0]),
                }));
                let front = kernel.bind_with_extras(gpu, [w, h], &a, &b, area.as_ref(), None);
                let reduced = {
                    let mut pass = encoder.begin_compute_pass(&Default::default());
                    pass.set_pipeline(&fused.pipeline);
                    pass.set_bind_group(0, &front, &[]);
                    if use_mean {
                        pass.dispatch_workgroups(gx, gy, 1);
                        u64::from(rw * rh) * 12
                    } else {
                        pass.dispatch_workgroups(fused_blocks, 1, 1);
                        u64::from(fused_blocks) * 4
                    }
                };
                (front, reduced, true)
            } else {
                let kernel = self.kernel.get_or_insert_with(|| {
                    if let Method::Boosted(hp) = self.method {
                        if let Some(fused) = FrontKernel::new_with_headroom(gpu, &self.exposure, &hp, None) {
                            return fused;
                        }
                    }
                    FrontKernel::new(gpu, &self.exposure, None)
                });
                let front = kernel.bind(gpu, [w, h], &a, &b);
                {
                    let mut pass = encoder.begin_compute_pass(&Default::default());
                    pass.set_pipeline(&kernel.shader.pipeline);
                    pass.set_bind_group(0, &front, &[]);
                    pass.dispatch_workgroups(groups, 1, 1);
                }
                let reduced = if let Method::Boosted(hp) = self.method {
                    if kernel.headroom.is_none() {
                        let state = build_highlight_boost_state(&gpu.device, &hp, n, &b, gpu);
                        state.encode_passes(&mut encoder);
                    }
                    bytes
                } else if effective_cpu_fold {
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
                    if matches!(self.method, Method::Maximum | Method::MaxAndExact) {
                        let blocks = (n * 3).div_ceil(FRONT_MAXIMUM_SAMPLES);
                        pass.dispatch_workgroups(blocks, 1, 1);
                        u64::from(blocks) * 4
                    } else {
                        pass.dispatch_workgroups(gx, gy, 1);
                        u64::from(rw * rh) * 12
                    }
                };
                (front, reduced, effective_cpu_fold)
            };
            let reduced_map = align_map(reduced);
            let staging = (!mapped).then(|| {
                plane("front_readback", reduced_map, Usage::MAP_READ | Usage::COPY_DST, false)
            });
            let target = staging.as_ref().unwrap_or(&b);
            if output_in_b {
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
            drop(front);
            if prepared_primary {
                self.input_scratch = None;
                gpu.retire_preupload_buffer(a, &_guard);
            } else {
                self.input_scratch = Some(a);
            }
            if let Some((_, staging_in)) = prepared.take() {
                gpu.retire_preupload_buffer(staging_in, &_guard);
            }
            // The new kernel is running. Fold the completed map of N-1
            // before waiting for N, with no backend mutex held. The
            // current submission is always drained, even if the fold fails.
            drop(_guard);
            let previous = delay && self.previous.is_some();
            let folded = if previous { self.fold_previous() } else { None };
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
            if delay {
                debug_assert!(mapped && effective_cpu_fold && staging.is_none());
                self.previous = Some(MappedStrip { buffer: b, extent: [w, h], bytes });
                THREAD_TRANSFER_MS.with(|v| {
                    let [setup, upload, read] = v.get();
                    v.set([setup + setup_ms, upload + upload_ms, read]);
                });
                return (!previous || folded.is_some()).then_some(folded);
            }
            let copy = Instant::now();
            let mut folded_max = None;
            let result = {
                let guard = slice.get_mapped_range();
                let pixels: &[f32] = bytemuck::cast_slice(&guard[..reduced as usize]);
                if effective_cpu_fold {
                    // The only submission and map are confirmed. Only this
                    // pass owns these private bytes. No GPU pool or
                    // callback can see them until after unmap and join.
                    // Leave the device free during the longer CPU fold.
                    drop(submission);
                    exact_boxes_inner(pixels, [w, h], d).map(|(img, mx)| {
                        folded_max = Some(mx);
                        img
                    })
                } else if matches!(self.method, Method::Maximum | Method::MaxAndExact) {
                    pixels.iter().try_fold(0f32, |acc, &v| {
                        (v.is_finite() && v >= 0.).then_some(acc.max(v))
                    }).map(|maximum| {
                        folded_max = Some(maximum);
                        ImageBuf::from_data(1, 1, f32_to_scalars(vec![maximum; 3]))
                    })
                } else {
                    Some(ImageBuf::from_data(rw, rh, f32_to_scalars(pixels.to_vec())))
                }
            };
            self.last_max = folded_max;
            target.unmap();
            if effective_cpu_fold && !gpu.is_healthy() { return None; }
            self.scratch = Some(b);
            THREAD_TRANSFER_MS.with(|v| {
                let [setup, upload, read] = v.get();
                v.set([
                    setup + setup_ms,
                    upload + upload_ms,
                    read + copy.elapsed().as_secs_f64() * 1000.,
                ]);
            });
            result.map(Some)
        }
    }
}
