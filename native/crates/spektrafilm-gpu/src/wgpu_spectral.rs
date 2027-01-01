//! Device-local immutable inputs and GPU-baked optical density tables.
//! One slot per role. No image data, per-tile uniforms or borrowed pointers
//! survive the render. Compare bytes unless an immutable version proves equality.
use super::{
    AuditBindGroupDescriptor, AuditBindGroupEntry, AuditBuffer, AuditCommandEncoder,
    AuditDeviceExt, CensusDeviceExt, POINT_WORKGROUP_SIZE, TileConstant, WgpuBackend,
};
use crate::SpectralGrid;
use bytemuck::{bytes_of, cast_slice};
use wgpu::BufferBindingType::{Storage, Uniform};

#[cfg(not(feature = "resource-audit"))]
#[derive(Clone)]
struct Entry {
    bytes: std::sync::Arc<Vec<u8>>,
    buffer: AuditBuffer,
    generation: Option<std::sync::Weak<()>>,
}

pub(super) struct DeviceTables {
    // In validation builds no owner may outlive its audited chain.
    #[cfg(not(feature = "resource-audit"))]
    device: wgpu::Device,
    #[cfg(not(feature = "resource-audit"))]
    entries: std::sync::Mutex<std::collections::HashMap<&'static str, Entry>>,
}

impl DeviceTables {
    pub(super) fn new(_device: &wgpu::Device) -> Self {
        Self {
            #[cfg(not(feature = "resource-audit"))]
            device: _device.clone(),
            #[cfg(not(feature = "resource-audit"))]
            entries: Default::default(),
        }
    }

    #[cfg(all(test, not(feature = "resource-audit")))]
    pub(super) fn test_buffer(&self, slot: &str) -> Option<AuditBuffer> {
        self.entries.lock().unwrap().get(slot).map(|entry| entry.buffer.clone())
    }

    #[cfg(not(feature = "resource-audit"))]
    fn snapshot(&self, slot: &'static str) -> Option<Entry> {
        // Snapshot all parts of a generation atomically. Do byte comparisons,
        // descriptor work and driver calls outside this lock.
        self.entries.lock().unwrap().get(slot).cloned()
    }

    #[cfg(not(feature = "resource-audit"))]
    fn found(&self, slot: &'static str, entry: Entry) -> AuditBuffer {
        super::export_tiles::track_table(&self.device, slot, &entry.buffer);
        entry.buffer
    }

    #[cfg(not(feature = "resource-audit"))]
    fn find(&self, slot: &'static str, key: &[u8]) -> Option<AuditBuffer> {
        let entry = self.snapshot(slot)?;
        (entry.bytes.as_slice() == key).then(|| self.found(slot, entry))
    }

    #[cfg(not(feature = "resource-audit"))]
    fn find_parts(&self, slot: &'static str, parts: &[&[u8]]) -> Option<AuditBuffer> {
        let entry = self.snapshot(slot)?;
        let mut rest = entry.bytes.as_slice();
        for part in parts { rest = rest.strip_prefix(*part)?; }
        rest.is_empty().then(|| self.found(slot, entry))
    }

    #[cfg(not(feature = "resource-audit"))]
    fn remember(&self, slot: &'static str, key: Vec<u8>, buffer: &AuditBuffer) {
        let next = Entry { bytes: std::sync::Arc::new(key), buffer: buffer.clone(), generation: None };
        let retired = self.entries.lock().unwrap().insert(slot, next);
        drop(retired);
        super::export_tiles::track_table(&self.device, slot, buffer);
    }

    // Only accept a generation for an exact, immutable subobject of its
    // owner. The Weak generation keeps its allocation identity alive but
    // does not keep either CPU table alive after the recipe retires.
    #[cfg(not(feature = "resource-audit"))]
    pub(super) fn versioned(
        &self, slots: &[&'static str], key: &[u8], owner: &crate::PreparedGpuTables,
    ) -> Option<(&'static str, AuditBuffer)> {
        let generation = std::sync::Arc::downgrade(&owner.generation);
        // Check all candidate generations before comparing any payload.
        // In particular a stale mono table must not turn a valid color
        // generation hit into a large memcmp on every tile.
        let known = {
            let map = self.entries.lock().unwrap();
            slots.iter().find_map(|&slot| {
                let entry = map.get(slot)?;
                entry.generation.as_ref().is_some_and(|v| v.ptr_eq(&generation))
                    .then(|| (slot, entry.clone()))
            })
        };
        if let Some((slot, entry)) = known { return Some((slot, self.found(slot, entry))); }
        for &slot in slots {
            let Some(mut entry) = self.snapshot(slot) else { continue; };
            if entry.bytes.as_slice() == key {
                entry.generation = Some(generation);
                let mut map = self.entries.lock().unwrap();
                if let Some(current) = map.get_mut(slot).filter(|v| v.buffer == entry.buffer) {
                    current.generation = entry.generation.clone();
                }
                drop(map);
                return Some((slot, self.found(slot, entry)));
            }
        }
        None
    }

    #[cfg(not(feature = "resource-audit"))]
    pub(super) fn find_any(
        &self,
        slots: &[&'static str],
        key: &[u8],
    ) -> Option<(&'static str, AuditBuffer)> {
        for &slot in slots {
            if let Some(buffer) = self.find(slot, key) { return Some((slot, buffer)); }
        }
        None
    }

    #[cfg(feature = "resource-audit")]
    fn find(&self, _: &'static str, _: &[u8]) -> Option<AuditBuffer> {
        None
    }
    #[cfg(feature = "resource-audit")]
    pub(super) fn find_any(
        &self,
        _: &[&'static str],
        _: &[u8],
    ) -> Option<(&'static str, AuditBuffer)> {
        None
    }
    #[cfg(feature = "resource-audit")]
    fn find_parts(&self, _: &'static str, _: &[&[u8]]) -> Option<AuditBuffer> {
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
        let limit = match slot {
            "tc_lut" | "tc_lut_mono" => 1024 * 1024,
            "gamut_cmax" => 512 * 1024,
            "scan_mono1d" => 64 * 1024,
            "film_curves" | "print_curves" | "dir_density_curves_0" | "grain_layers_layers" => 64 * 1024,
            _ => 32 * 1024,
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

    pub(super) fn upload_parts(
        &self,
        slot: &'static str,
        parts: &[&[u8]],
        create: impl FnOnce() -> AuditBuffer,
    ) -> AuditBuffer {
        let total: usize = parts.iter().map(|p| p.len()).sum();
        let limit = match slot {
            "scan_mono1d" => 64 * 1024,
            _ => 32 * 1024,
        };
        if total > limit {
            return create();
        }
        if let Some(buffer) = self.find_parts(slot, parts) {
            return buffer;
        }
        let buffer = create();
        let mut key = Vec::with_capacity(total);
        for part in parts {
            key.extend_from_slice(part);
        }
        self.remember(slot, key, &buffer);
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

#[cfg(not(feature = "resource-audit"))]
pub(super) struct PrintCurveBinding<'a> {
    pub log_exp: &'a AuditBuffer,
    pub curves: &'a AuditBuffer,
    pub k: u32,
    pub uniform_grid: u32,
    pub gamma_inv: [f32; 3],
}

struct PreparedSpectralLut {
    params: Params,
    packed: AuditBuffer,
    table: AuditBuffer,
    slot: &'static str,
}

#[cfg(not(feature = "resource-audit"))]
fn pchip_endpoint_1d(a: f64, b: f64) -> f64 {
    let slope = 0.5 * (3.0 * a - b);
    let limited = if a * b < 0.0 && slope.abs() > (3.0 * a).abs() {
        3.0 * a
    } else {
        slope
    };
    if slope * a > 0.0 { limited } else { 0.0 }
}

impl WgpuBackend {
    fn dispatch_spectral(
        &self,
        encoder: &mut AuditCommandEncoder,
        label: &'static str,
        shader: &'static str,
        uniform: &[u8],
        inputs: &[&AuditBuffer],
        dest: &AuditBuffer,
        len: u32,
    ) {
        let args = self
            .device
            .tile_constant(&wgpu::util::BufferInitDescriptor {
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
    }

    fn prepare_spectral_lut(
        &self,
        encoder: &mut AuditCommandEncoder,
        pending: &mut Vec<PendingGrid>,
        pass: &SpectralPass<'_>,
    ) -> Option<PreparedSpectralLut> {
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
            || !(norm.is_finite() && *norm > 0.0)
            || (0..3).any(|c| {
                !grid.low[c].is_finite() || !grid.high[c].is_finite() || grid.high[c] <= grid.low[c]
            })
        {
            return None;
        }
        let nodes = n.pow(3);
        let bytes = u64::from(nodes) * 48; // value + three slopes per channel
        if bytes > self.max_storage_buffer_binding_size()
            || bytes > self.device.limits().max_buffer_size
            || nodes.div_ceil(POINT_WORKGROUP_SIZE)
                > self.device.limits().max_compute_workgroups_per_dimension
        {
            return None;
        }
        let mut params = Params {
            count: nodes,
            n,
            wavelengths: wavelengths as u32,
            scan: 0,
            low: grid.low,
            norm: *norm,
            high: grid.high,
            bake: 1,
            preflash: [0.; 4],
            matrix: [[0.; 4]; 3],
            bw: [0.; 4],
        };
        let (slot, light_slot) = match projection {
            Projection::Print {
                sensitivity,
                preflash,
            } => {
                if sensitivity.len() < dyes.len() {
                    return None;
                }
                params.preflash[..3].copy_from_slice(preflash);
                ("print_pchip", "print_bands")
            }
            Projection::Scan { .. } => {
                params.scan = 1;
                ("scan_pchip", "scan_bands")
            }
        };
        let mut bands_arr = [[0.0f32; 8]; spektrafilm_math::spectral::CMF_X.len()];
        let bands = &mut bands_arr[..wavelengths];
        for (i, slot_band) in bands.iter_mut().enumerate() {
            let j = i * 3;
            let response = match projection {
                Projection::Print { sensitivity: s, .. } => [s[j], s[j + 1], s[j + 2]],
                Projection::Scan { .. } => [CMF_X[i], CMF_Y[i], CMF_Z[i]],
            };
            *slot_band = [
                dyes[j],
                dyes[j + 1],
                dyes[j + 2],
                base[i],
                response[0],
                response[1],
                response[2],
                light[i],
            ];
        }
        if bands
            .iter()
            .flatten()
            .chain(&params.preflash)
            .any(|x| !x.is_finite())
        {
            return None;
        }
        let band_data: &[u8] = cast_slice(bands);
        let packed = self.tables.upload(light_slot, band_data, || {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(light_slot),
                    contents: band_data,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        });
        const LUT: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_lut.wgsl");
        const SLOPES: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_slopes.wgsl");
        let table = if let Some(existing) = self.tables.find_parts(slot, &[bytes_of(&params), band_data]) {
            existing
        } else {
            let storage = |label, size| {
                self.device.census_create_buffer(&wgpu::BufferDescriptor {
                    label: Some(label),
                    size,
                    usage: wgpu::BufferUsages::STORAGE,
                    mapped_at_creation: false,
                })
            };
            let samples = storage("spectral_log_samples", u64::from(nodes) * 12);
            let buffer = storage(slot, bytes);
            self.dispatch_spectral(
                encoder,
                "spectral_bake",
                LUT,
                bytes_of(&params),
                &[&packed, &packed, &packed],
                &samples,
                nodes,
            );
            self.dispatch_spectral(
                encoder,
                "spectral_slopes",
                SLOPES,
                cast_slice(&[n, nodes, 0, 0]),
                &[&samples],
                &buffer,
                nodes,
            );
            #[cfg(not(feature = "resource-audit"))]
            super::export_tiles::track_table(&self.device, slot, &buffer);
            #[cfg(not(feature = "resource-audit"))]
            pending.push(PendingGrid {
                slot,
                key: [bytes_of(&params), band_data].concat(),
                buffer: buffer.clone(),
            });
            #[cfg(feature = "resource-audit")]
            let _ = (pending, slot);
            buffer
        };
        params.bake = 0;
        if let Projection::Scan { matrix, bw } = *projection {
            params.matrix = matrix;
            params.bw = bw;
        }
        Some(PreparedSpectralLut {
            params,
            packed,
            table,
            slot,
        })
    }

    /// Bake only for stages which actually run. Separate compute passes order
    /// grid generation, monotone slopes and lookup without a host round trip.
    /// Invalid/unsupported grid inputs leave the original spectral pass intact.
    pub(super) fn encode_spectral_lut(
        &self,
        encoder: &mut AuditCommandEncoder,
        pending: &mut Vec<PendingGrid>,
        pass: SpectralPass<'_>,
        post_scan: u32,
        input: &AuditBuffer,
        output: &AuditBuffer,
        count: u32,
    ) -> bool {
        let Some(mut prepared) = self.prepare_spectral_lut(encoder, pending, &pass) else {
            return false;
        };
        prepared.params.count = count;
        if prepared.params.scan != 0 && post_scan <= 2 {
            prepared.params.scan = 1 + post_scan;
        }
        const LUT: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_lut.wgsl");
        self.dispatch_spectral(
            encoder,
            prepared.slot,
            LUT,
            bytes_of(&prepared.params),
            &[input, &prepared.packed, &prepared.table],
            output,
            count,
        );
        true
    }

    #[cfg(not(feature = "resource-audit"))]
    fn can_prepare_spectral_lut(&self, pass: &SpectralPass<'_>) -> bool {
        use spektrafilm_math::spectral::CMF_X;
        let n = pass.grid.size;
        let wavelengths = pass.base.len();
        if !(3..=33).contains(&n)
            || !(2..=CMF_X.len()).contains(&wavelengths)
            || pass.dyes.len() != 3 * wavelengths
            || pass.light.len() < wavelengths
            || !(pass.norm.is_finite() && pass.norm > 0.0)
            || (0..3).any(|c| {
                !pass.grid.low[c].is_finite()
                    || !pass.grid.high[c].is_finite()
                    || pass.grid.high[c] <= pass.grid.low[c]
            })
        {
            return false;
        }
        let nodes = n.pow(3);
        let bytes = u64::from(nodes) * 48;
        if bytes > self.max_storage_buffer_binding_size()
            || bytes > self.device.limits().max_buffer_size
            || nodes.div_ceil(POINT_WORKGROUP_SIZE)
                > self.device.limits().max_compute_workgroups_per_dimension
        {
            return false;
        }
        if let Projection::Print {
            sensitivity,
            preflash,
        } = pass.projection
        {
            if sensitivity.len() < pass.dyes.len()
                || sensitivity.iter().chain(&preflash).any(|x| !x.is_finite())
            {
                return false;
            }
        }
        pass.dyes
            .iter()
            .chain(pass.base)
            .chain(&pass.light[..wavelengths])
            .all(|x| x.is_finite())
    }

    /// Single-pass fused print_pchip -> print_density_curve -> scan_pchip (+ optional post-scan).
    #[cfg(not(feature = "resource-audit"))]
    #[allow(clippy::too_many_arguments)]
    pub(super) fn encode_fused_print_scan(
        &self,
        encoder: &mut AuditCommandEncoder,
        pending: &mut Vec<PendingGrid>,
        print_pass: SpectralPass<'_>,
        print_curve: PrintCurveBinding<'_>,
        scan_pass: SpectralPass<'_>,
        post_scan: u32,
        input: &AuditBuffer,
        output: &AuditBuffer,
        count: u32,
    ) -> bool {
        if print_curve.k < 2
            || post_scan > 2
            || self.device.limits().max_storage_buffers_per_shader_stage < 8
            || !self.can_prepare_spectral_lut(&print_pass)
            || !self.can_prepare_spectral_lut(&scan_pass)
        {
            return false;
        }
        let Some(print_lut) = self.prepare_spectral_lut(encoder, pending, &print_pass) else {
            return false;
        };
        let Some(scan_lut) = self.prepare_spectral_lut(encoder, pending, &scan_pass) else {
            return false;
        };
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct FusedParams {
            count: u32,
            p_n: u32,
            p_wl: u32,
            s_n: u32,
            s_wl: u32,
            k: u32,
            uniform_grid: u32,
            post_scan: u32,
            p_low: [f32; 3],
            p_norm: f32,
            p_high: [f32; 3],
            s_norm: f32,
            preflash: [f32; 4],
            gamma_inv: [f32; 4],
            s_low: [f32; 4],
            s_high: [f32; 4],
            xyz_to_rgb: [[f32; 4]; 3],
            bw: [f32; 4],
        }
        let params = FusedParams {
            count,
            p_n: print_lut.params.n,
            p_wl: print_lut.params.wavelengths,
            s_n: scan_lut.params.n,
            s_wl: scan_lut.params.wavelengths,
            k: print_curve.k,
            uniform_grid: print_curve.uniform_grid,
            post_scan,
            p_low: print_lut.params.low,
            p_norm: print_lut.params.norm,
            p_high: print_lut.params.high,
            s_norm: scan_lut.params.norm,
            preflash: print_lut.params.preflash,
            gamma_inv: [
                print_curve.gamma_inv[0],
                print_curve.gamma_inv[1],
                print_curve.gamma_inv[2],
                0.0,
            ],
            s_low: [
                scan_lut.params.low[0],
                scan_lut.params.low[1],
                scan_lut.params.low[2],
                0.0,
            ],
            s_high: [
                scan_lut.params.high[0],
                scan_lut.params.high[1],
                scan_lut.params.high[2],
                0.0,
            ],
            xyz_to_rgb: scan_lut.params.matrix,
            bw: scan_lut.params.bw,
        };
        const FUSED: &str =
            include_str!("../../spektrafilm-shaders/wgsl/fused_print_scan.wgsl");
        self.dispatch_spectral(
            encoder,
            "fused_print_scan",
            FUSED,
            bytes_of(&params),
            &[
                input,
                &print_lut.packed,
                &print_lut.table,
                print_curve.log_exp,
                print_curve.curves,
                &scan_lut.packed,
                &scan_lut.table,
            ],
            output,
            count,
        );
        true
    }

    /// 1024-knot 1D monotone PCHIP diagonal scan LUT for B&W direct-scan stocks.
    /// Falls back per-pixel to exact spectral summation if a pixel is non-neutral
    /// or outside [low, high].
    #[cfg(not(feature = "resource-audit"))]
    #[allow(clippy::too_many_arguments)]
    pub(super) fn encode_mono_scan_lut1d(
        &self,
        encoder: &mut AuditCommandEncoder,
        pass: SpectralPass<'_>,
        post_scan: u32,
        channel_mode: u32,
        input: &AuditBuffer,
        output: &AuditBuffer,
        count: u32,
    ) -> bool {
        use spektrafilm_math::spectral::{CMF_X, CMF_Y, CMF_Z};
        const N: usize = 1024;
        let SpectralPass {
            grid,
            dyes,
            base,
            light,
            norm,
            projection,
        } = pass;
        let Projection::Scan { matrix, bw } = projection else {
            return false;
        };
        let wavelengths = base.len();
        if !(3..=33).contains(&grid.size)
            || post_scan > 2
            || channel_mode > 2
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
        let low = grid.low[0].min(grid.low[1]).min(grid.low[2]);
        let high = grid.high[0].max(grid.high[1]).max(grid.high[2]);
        if !(high > low) {
            return false;
        }
        let mut bands_arr = [[0.0f32; 8]; spektrafilm_math::spectral::CMF_X.len()];
        let bands = &mut bands_arr[..wavelengths];
        for (i, slot_band) in bands.iter_mut().enumerate() {
            let j = i * 3;
            *slot_band = [
                dyes[j],
                dyes[j + 1],
                dyes[j + 2],
                base[i],
                CMF_X[i],
                CMF_Y[i],
                CMF_Z[i],
                light[i],
            ];
        }
        if bands.iter().flatten().any(|x| !x.is_finite()) {
            return false;
        }
        let band_data: &[u8] = cast_slice(bands);
        let packed = self.tables.upload("scan_bands", band_data, || {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("scan_bands"),
                    contents: band_data,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        });
        let low_b = low.to_le_bytes();
        let high_b = high.to_le_bytes();
        let norm_b = norm.to_le_bytes();
        let knots_buf = self.tables.upload_parts("scan_mono1d", &[&low_b, &high_b, &norm_b, band_data], || {
            let mut samples = [[0.0f64; 3]; N];
            let step = (high as f64 - low as f64) / (N - 1) as f64;
            for (idx, out) in samples.iter_mut().enumerate() {
                let d_scalar = low as f64 + idx as f64 * step;
                let mut sum = [0.0f64; 3];
                for b in bands.iter() {
                    let d = d_scalar * (b[0] as f64 + b[1] as f64 + b[2] as f64) + b[3] as f64;
                    let lt = 10.0f64.powf(-d) * b[7] as f64;
                    sum[0] += lt * b[4] as f64;
                    sum[1] += lt * b[5] as f64;
                    sum[2] += lt * b[6] as f64;
                }
                for c in 0..3 {
                    let v = (sum[c] / norm as f64).max(0.0) + 1e-10;
                    out[c] = v.log10();
                }
            }
            let mut knots = Vec::with_capacity(N * 8);
            for i in 0..N {
                let v = samples[i];
                let mut m = [0.0f64; 3];
                for c in 0..3 {
                    m[c] = if i == 0 {
                        pchip_endpoint_1d(samples[1][c] - v[c], samples[2][c] - samples[1][c])
                    } else if i == N - 1 {
                        pchip_endpoint_1d(
                            v[c] - samples[N - 2][c],
                            samples[N - 2][c] - samples[N - 3][c],
                        )
                    } else {
                        let a = v[c] - samples[i - 1][c];
                        let b = samples[i + 1][c] - v[c];
                        if a * b > 0.0 {
                            2.0 * a * b / (a + b)
                        } else {
                            0.0
                        }
                    };
                }
                knots.extend_from_slice(&[
                    v[0] as f32,
                    v[1] as f32,
                    v[2] as f32,
                    0.0,
                    m[0] as f32,
                    m[1] as f32,
                    m[2] as f32,
                    0.0,
                ]);
            }
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("scan_mono1d"),
                    contents: cast_slice(&knots),
                    usage: wgpu::BufferUsages::STORAGE,
                })
        });
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct MonoScanParams {
            count: u32,
            n: u32,
            wavelengths: u32,
            post_scan: u32,
            low: f32,
            high: f32,
            norm: f32,
            channel_mode: u32,
            xyz_to_rgb: [[f32; 4]; 3],
            bw: [f32; 4],
        }
        let params = MonoScanParams {
            count,
            n: N as u32,
            wavelengths: wavelengths as u32,
            post_scan,
            low,
            high,
            norm,
            channel_mode,
            xyz_to_rgb: matrix,
            bw,
        };
        const MONO: &str = include_str!("../../spektrafilm-shaders/wgsl/scan_mono1d.wgsl");
        self.dispatch_spectral(
            encoder,
            "scan_mono1d",
            MONO,
            bytes_of(&params),
            &[input, &packed, &knots_buf],
            output,
            count,
        );
        true
    }
}
