//! Device-local immutable inputs and GPU-baked optical density tables.
//! One slot per role. No image data, per-tile uniforms or borrowed pointers
//! survive the render. Cache hits require byte equality (including table bounds).
use super::{
    AuditBindGroupDescriptor, AuditBindGroupEntry, AuditBuffer, AuditCommandEncoder,
    AuditDeviceExt, CensusDeviceExt, POINT_WORKGROUP_SIZE, WgpuBackend,
};
use crate::SpectralGrid;
use bytemuck::{bytes_of, cast_slice};
use wgpu::BufferBindingType::{Storage, Uniform};

#[derive(Default)]
pub(super) struct DeviceTables {
    // Audit owners are scoped to one chain. In that validation build, exercise
    // the cold path on each call and never retain an owner across scopes.
    #[cfg(not(feature = "resource-audit"))]
    entries: std::sync::Mutex<std::collections::HashMap<&'static str, (Vec<u8>, AuditBuffer)>>,
}

impl DeviceTables {
    #[cfg(all(test, not(feature = "resource-audit")))]
    pub(super) fn test_buffer(&self, slot: &str) -> Option<AuditBuffer> {
        self.entries
            .lock()
            .unwrap()
            .get(slot)
            .map(|(_, buffer)| buffer.clone())
    }

    #[cfg(not(feature = "resource-audit"))]
    fn find(&self, slot: &'static str, key: &[u8]) -> Option<AuditBuffer> {
        let entries = self.entries.lock().unwrap();
        let (saved, buffer) = entries.get(slot)?;
        (saved == key).then(|| buffer.clone())
    }

    #[cfg(not(feature = "resource-audit"))]
    fn remember(&self, slot: &'static str, key: Vec<u8>, buffer: &AuditBuffer) {
        self.entries
            .lock()
            .unwrap()
            .insert(slot, (key, buffer.clone()));
    }

    #[cfg(feature = "resource-audit")]
    fn find(&self, _: &'static str, _: &[u8]) -> Option<AuditBuffer> {
        None
    }
    #[cfg(feature = "resource-audit")]
    fn remember(&self, _: &'static str, _: Vec<u8>, _: &AuditBuffer) {}

    /// The conversion closure is deliberately lazy for the large f64 Hanatos table.
    pub(super) fn upload(
        &self,
        slot: &'static str,
        key: &[u8],
        create: impl FnOnce() -> AuditBuffer,
    ) -> AuditBuffer {
        let limit = if slot == "tc_lut" {
            1024 * 1024
        } else {
            32 * 1024
        };
        if key.len() > limit {
            return create();
        }
        if let Some(buffer) = self.find(slot, key) {
            return buffer;
        }
        let buffer = create();
        self.remember(slot, key.to_vec(), &buffer);
        buffer
    }

    pub(super) fn complete(&self, pending: Vec<PendingGrid>) {
        for PendingGrid { slot, key, buffer } in pending {
            self.remember(slot, key, &buffer);
        }
    }
}

// A miss must not publish a table from an unsubmitted/cancelled encoder.
// Hits may be used while a different render replaces the same device slot.
pub(super) struct PendingGrid {
    slot: &'static str,
    key: Vec<u8>,
    buffer: AuditBuffer,
}

#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct Params {
    count: u32,
    n: u32,
    wavelengths: u32,
    scan: u32,
    low: [f32; 3],
    norm: f32,
    high: [f32; 3],
    bake: u32,
    preflash: [f32; 4],
    matrix: [[f32; 4]; 3],
    bw: [f32; 4],
}

pub(super) enum Projection<'a> {
    Print {
        sensitivity: &'a [f32],
        preflash: [f32; 3],
    },
    Scan {
        matrix: [[f32; 4]; 3],
        bw: [f32; 4],
    },
}

pub(super) struct SpectralPass<'a> {
    pub grid: SpectralGrid,
    pub dyes: &'a [f32],
    pub base: &'a [f32],
    pub light: &'a [f32],
    pub norm: f32,
    pub projection: Projection<'a>,
}

impl WgpuBackend {
    /// Bake only for stages which actually run. Separate compute passes order
    /// grid generation, monotone slopes and lookup without a host round trip.
    /// Invalid/unsupported grid inputs leave the original spectral pass intact.
    pub(super) fn encode_spectral_lut(
        &self,
        encoder: &mut AuditCommandEncoder,
        pending: &mut Vec<PendingGrid>,
        pass: SpectralPass<'_>,
        input: &AuditBuffer,
        output: &AuditBuffer,
        count: u32,
    ) -> bool {
        use spektrafilm_math::spectral::{CMF_X, CMF_Y, CMF_Z};
        let SpectralPass {
            grid,
            dyes,
            base,
            light,
            norm,
            projection,
        } = pass;
        let n = grid.size;
        let wavelengths = base.len();
        if !(3..=33).contains(&n)
            || !(2..=CMF_X.len()).contains(&wavelengths)
            || dyes.len() != 3 * wavelengths
            || light.len() < wavelengths
            || !(norm.is_finite() && norm > 0.0)
            || (0..3).any(|c| {
                !grid.low[c].is_finite() || !grid.high[c].is_finite() || grid.high[c] <= grid.low[c]
            })
        {
            return false;
        }
        let nodes = n.pow(3);
        let bytes = u64::from(nodes) * 48; // value + three slopes per channel
        if bytes > self.max_storage_buffer_binding_size()
            || bytes > self.device.limits().max_buffer_size
            || nodes.div_ceil(POINT_WORKGROUP_SIZE)
                > self.device.limits().max_compute_workgroups_per_dimension
        {
            return false;
        }
        let mut params = Params {
            count: nodes,
            n,
            wavelengths: wavelengths as u32,
            scan: 0,
            low: grid.low,
            norm,
            high: grid.high,
            bake: 1,
            preflash: [0.; 4],
            matrix: [[0.; 4]; 3],
            bw: [0.; 4],
        };
        let (slot, light_slot) = match &projection {
            Projection::Print {
                sensitivity,
                preflash,
            } => {
                if sensitivity.len() < dyes.len() {
                    return false;
                }
                params.preflash[..3].copy_from_slice(preflash);
                ("print_pchip", "print_bands")
            }
            Projection::Scan { .. } => {
                params.scan = 1;
                ("scan_pchip", "scan_bands")
            }
        };
        let mut bands = Vec::with_capacity(wavelengths);
        for i in 0..wavelengths {
            let j = i * 3;
            let response = match &projection {
                Projection::Print { sensitivity: s, .. } => [s[j], s[j + 1], s[j + 2]],
                Projection::Scan { .. } => [CMF_X[i], CMF_Y[i], CMF_Z[i]],
            };
            bands.push([
                dyes[j],
                dyes[j + 1],
                dyes[j + 2],
                base[i],
                response[0],
                response[1],
                response[2],
                light[i],
            ]);
        }
        if bands
            .iter()
            .flatten()
            .chain(&params.preflash)
            .any(|x| !x.is_finite())
        {
            return false;
        }
        let band_data: &[u8] = cast_slice(&bands);
        // Matrix and B&W correction run after the lookup. A change to those
        // uniforms (or the tile size) must not invalidate the log-XYZ grid.
        let key = [bytes_of(&params), band_data].concat();
        let packed = self.tables.upload(light_slot, band_data, || {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(light_slot),
                    contents: band_data,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        });
        let storage = |label, size| {
            self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size,
                usage: wgpu::BufferUsages::STORAGE,
                mapped_at_creation: false,
            })
        };
        let dispatch = |encoder: &mut AuditCommandEncoder,
                        label: &'static str,
                        shader: &'static str,
                        uniform: &[u8],
                        inputs: &[&AuditBuffer],
                        dest: &AuditBuffer,
                        len: u32| {
            let args = self
                .device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(label),
                    contents: uniform,
                    usage: wgpu::BufferUsages::UNIFORM,
                });
            let mut layout = vec![Uniform];
            layout.extend(inputs.iter().map(|_| Storage { read_only: true }));
            layout.push(Storage { read_only: false });
            let pipe = self.cached_pipeline(shader, &layout);
            let entries: Vec<_> = std::iter::once(&args)
                .chain(inputs.iter().copied())
                .chain(std::iter::once(dest))
                .enumerate()
                .map(|(i, b)| AuditBindGroupEntry {
                    binding: i as u32,
                    resource: b.as_entire_binding(),
                })
                .collect();
            let bg = self
                .device
                .audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some(label),
                    layout: &pipe.layout,
                    entries: &entries,
                });
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some(label),
                timestamp_writes: None,
            });
            pass.set_pipeline(&pipe.pipeline);
            pass.set_bind_group(0, &bg, &[]);
            pass.dispatch_workgroups(len.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
        };
        const LUT: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_lut.wgsl");
        const SLOPES: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_slopes.wgsl");
        let hit = self.tables.find(slot, &key);
        let table = if let Some(ref existing) = hit {
            existing
        } else {
            let samples = storage("spectral_log_samples", u64::from(nodes) * 12);
            let buffer = storage(slot, bytes);
            // Reuse the expensive wavelength integral across film exposure,
            // print exposure and preflash changes. One device-local slot,
            // at most 33³ × 3 × 4 = 431244 bytes. Never cache input pixels.
            // The audit backend exercises this cold path without retaining it.
            if params.scan == 0 {
                let mut raw = params;
                raw.bake = 2;
                raw.norm = 1.;
                raw.preflash = [0.; 4];
                let raw_key = [bytes_of(&raw), band_data].concat();
                let raw_slot = "print_integral";
                let cached = self.tables.find(raw_slot, &raw_key);
                let integral = if let Some(ref hit) = cached {
                    hit
                } else {
                    let linear = storage(raw_slot, u64::from(nodes) * 12);
                    dispatch(
                        encoder, raw_slot, LUT, bytes_of(&raw),
                        &[&packed, &packed, &packed], &linear, nodes,
                    );
                    pending.push(PendingGrid {
                        slot: raw_slot, key: raw_key, buffer: linear,
                    });
                    &pending.last().unwrap().buffer
                };
                let mut expose = params;
                expose.bake = 3;
                dispatch(
                    encoder, "spectral_expose", LUT, bytes_of(&expose),
                    &[integral, &packed, &packed], &samples, nodes,
                );
            } else {
                dispatch(
                    encoder, "spectral_bake", LUT, bytes_of(&params),
                    &[&packed, &packed, &packed], &samples, nodes,
                );
            }
            dispatch(
                encoder,
                "spectral_slopes",
                SLOPES,
                cast_slice(&[n, nodes, 0, 0]),
                &[&samples],
                &buffer,
                nodes,
            );
            pending.push(PendingGrid { slot, key, buffer });
            &pending.last().unwrap().buffer
        };
        params.bake = 0;
        params.count = count;
        if let Projection::Scan { matrix, bw } = projection {
            params.matrix = matrix;
            params.bw = bw;
        }
        dispatch(
            encoder,
            slot,
            LUT,
            bytes_of(&params),
            &[input, &packed, table],
            output,
            count,
        );
        true
    }
}
