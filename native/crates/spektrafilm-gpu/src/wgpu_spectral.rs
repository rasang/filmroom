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

    #[cfg(all(test, not(feature = "resource-audit")))]
    pub(super) fn test_owned(&self, slot: &str, t: &crate::PreparedGpuTables) -> bool {
        self.entries.lock().unwrap().get(slot).and_then(|entry| entry.generation.as_ref())
            .is_some_and(|v| v.ptr_eq(&std::sync::Arc::downgrade(&t.generation)))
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

    fn generation(
        owner: Option<&crate::PreparedGpuTables>, slot: &'static str, key: &[u8],
    ) -> Option<std::sync::Weak<()>> {
        #[cfg(not(feature = "resource-audit"))]
        { owner.filter(|o| o.owns_profile_key(slot, key)).map(|o| std::sync::Arc::downgrade(&o.generation)) }
        #[cfg(feature = "resource-audit")]
        { let _ = (owner, slot, key); None }
    }

    // Only the band or curve payload is immutable. Always compare the
    // dynamic LUT header (normalization, bounds, size, preflash, etc.).
    #[cfg(not(feature = "resource-audit"))]
    fn find_profile(
        &self, slot: &'static str, header: &[u8], key: &[u8], generation: &Option<std::sync::Weak<()>>,
    ) -> Option<AuditBuffer> {
        let entry = self.snapshot(slot)?;
        let tail = entry.bytes.strip_prefix(header)?;
        if tail.len() != key.len() { return None; }
        if !generation.as_ref().zip(entry.generation.as_ref()).is_some_and(|(a, b)| a.ptr_eq(b)) {
            if tail != key { return None; }
            if generation.is_some() {
                let mut map = self.entries.lock().unwrap();
                if let Some(current) = map.get_mut(slot).filter(|v| v.buffer == entry.buffer) {
                    current.generation = generation.clone();
                }
            }
        }
        Some(self.found(slot, entry))
    }

    #[cfg(not(feature = "resource-audit"))]
    fn remember(&self, slot: &'static str, key: Vec<u8>, buffer: &AuditBuffer, generation: Option<std::sync::Weak<()>>) {
        let next = Entry { bytes: std::sync::Arc::new(key), buffer: buffer.clone(), generation };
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
    pub(super) fn find_any(
        &self,
        _: &[&'static str],
        _: &[u8],
    ) -> Option<(&'static str, AuditBuffer)> {
        None
    }
    #[cfg(feature = "resource-audit")]
    fn find_profile(&self, _: &'static str, _: &[u8], _: &[u8], _: &Option<std::sync::Weak<()>>) -> Option<AuditBuffer> {
        None
    }
    #[cfg(feature = "resource-audit")]
    fn remember(&self, _: &'static str, _: Vec<u8>, _: &AuditBuffer, _: Option<std::sync::Weak<()>>) {}

    /// The conversion closure is deliberately lazy for the large f64 Hanatos table.
    pub(super) fn upload(
        &self,
        slot: &'static str,
        key: &[u8],
        create: impl FnOnce() -> AuditBuffer,
    ) -> AuditBuffer {
        self.upload_profile(None, slot, key, create)
    }

    pub(super) fn upload_profile(
        &self, owner: Option<&crate::PreparedGpuTables>, slot: &'static str,
        key: &[u8], create: impl FnOnce() -> AuditBuffer,
    ) -> AuditBuffer {
        self.upload_with_header(owner, slot, &[], key, create)
    }

    fn upload_with_header(
        &self, owner: Option<&crate::PreparedGpuTables>, slot: &'static str,
        header: &[u8], key: &[u8], create: impl FnOnce() -> AuditBuffer,
    ) -> AuditBuffer {
        let limit = match slot {
            "tc_lut" | "tc_lut_mono" => 1024 * 1024,
            "gamut_cmax" => 512 * 1024,
            "scan_mono1d" => 64 * 1024,
            "film_curves" | "print_curves" | "dir_density_curves_0" | "grain_layers_layers" => 64 * 1024,
            _ => 32 * 1024,
        };
        if header.len().saturating_add(key.len()) > limit {
            return create();
        }
        let generation = Self::generation(owner, slot, key);
        if let Some(buffer) = self.find_profile(slot, header, key, &generation) {
            return buffer;
        }
        let buffer = create();
        self.remember(slot, [header, key].concat(), &buffer, generation);
        buffer
    }

    pub(super) fn complete(&self, pending: Vec<PendingGrid>) {
        for PendingGrid { slot, key, buffer, generation } in pending {
            self.remember(slot, key, &buffer, generation);
        }
    }
}

// A miss must not publish a table from an unsubmitted/cancelled encoder.
// Hits may be used while a different render replaces the same device slot.
pub(super) struct PendingGrid {
    generation: Option<std::sync::Weak<()>>,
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

// A cache hit requires strong, immutable ownership of every source vector. In
// particular the same table generation can be passed alongside a modified
// FilmChainParams clone. Identity checks here must still reject that clone.
#[derive(Default)]
pub(crate) struct ConvertedProfile {
    film_uniform: std::sync::OnceLock<bool>,
    print_uniform: std::sync::OnceLock<bool>,
    grain_mono: std::sync::OnceLock<bool>,
    print: std::sync::OnceLock<Spectrum>,
    scan: std::sync::OnceLock<Spectrum>,
}

const WL: usize = spektrafilm_math::spectral::CMF_X.len();
pub(super) struct Spectrum {
    pub(super) dyes: super::SmallF32Buf<{ WL * 3 }>,
    pub(super) base: super::SmallF32Buf<WL>,
    pub(super) light: super::SmallF32Buf<WL>,
    pub(super) sensitivity: super::SmallF32Buf<{ WL * 3 }>,
    bands: [[f32; 8]; WL],
    valid: bool,
    print: bool,
    #[cfg(not(feature = "resource-audit"))]
    pub(super) mono_channel_mode: u32,
}

impl Spectrum {
    pub(super) fn new(
        cd: &[[f64; 3]], bd: &[f64], light: &[f64], sensitivity: Option<&[[f64; 3]]>,
    ) -> Self {
        use spektrafilm_math::spectral::{CMF_X, CMF_Y, CMF_Z};
        use super::SmallF32Buf;
        let (dyes, base) = super::sanitize_spectral_inputs_stack(cd, bd, cd.len());
        let light = SmallF32Buf::<WL>::from_values(light.len(), light.iter().map(|&v| v as f32));
        let print = sensitivity.is_some();
        let sens = sensitivity.unwrap_or_default();
        let sensitivity = SmallF32Buf::<{ WL * 3 }>::from_values(sens.len() * 3,
            sens.iter().flatten().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }));
        let mut bands = [[0.0; 8]; WL];
        let mut valid = (2..=WL).contains(&cd.len()) && light.as_slice().len() >= cd.len()
            && (!print || sens.len() >= cd.len());
        if valid {
            for (i, band) in bands[..cd.len()].iter_mut().enumerate() {
                let j = i * 3;
                let d = &dyes.as_slice()[j..j + 3];
                let xyz = [CMF_X[i], CMF_Y[i], CMF_Z[i]];
                let r = if print { &sensitivity.as_slice()[j..j + 3] } else { &xyz };
                *band = [d[0], d[1], d[2], base.as_slice()[i], r[0], r[1], r[2], light.as_slice()[i]];
                valid &= band.iter().all(|x| x.is_finite());
            }
        }
        Self {
            dyes, base, light, sensitivity, bands, valid, print,
            #[cfg(not(feature = "resource-audit"))]
            mono_channel_mode: if cd.iter().all(|r| r[0] == r[1] && r[1] == r[2]) { 1 }
                else if cd.iter().all(|r| r[1] == 0.0 && r[2] == 0.0) { 2 } else { 0 },
        }
    }

    fn bands(&self, print: bool) -> Option<&[[f32; 8]]> {
        (self.valid && print == self.print).then(|| &self.bands[..self.base.as_slice().len()])
    }
}

impl crate::PreparedGpuTables {
    pub(super) fn spectrum(&self, p: &crate::FilmChainParams<'_>, print: bool) -> Option<&Spectrum> {
        let data = self.profile.as_ref()?;
        let film = || std::ptr::eq(data.film_channel_density.as_slice(), p.film_channel_density)
            && std::ptr::eq(data.film_base_density.as_slice(), p.film_base_density);
        if print {
            (film() && std::ptr::eq(data.print_illuminant.as_slice(), p.print_illuminant)
                && std::ptr::eq(data.print_sens.as_slice(), p.print_sensitivity))
                .then(|| self.converted.print.get_or_init(|| Spectrum::new(
                    p.film_channel_density, p.film_base_density, p.print_illuminant, Some(p.print_sensitivity))))
        } else {
            if p.scan_film != data.scan_film || !std::ptr::eq(data.viewing_illu.as_slice(), p.viewing_illuminant) {
                return None;
            }
            let (cd, bd) = if p.scan_film {
                if !film() { return None; }
                (p.film_channel_density, p.film_base_density)
            } else {
                if !std::ptr::eq(data.print_channel_density.as_slice(), p.print_channel_density)
                    || !std::ptr::eq(data.print_base_density.as_slice(), p.print_base_density) { return None; }
                (p.print_channel_density, p.print_base_density)
            };
            Some(self.converted.scan.get_or_init(|| Spectrum::new(cd, bd, p.viewing_illuminant, None)))
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    fn owns_profile_key(&self, slot: &str, key: &[u8]) -> bool {
        let Some(p) = self.profile.as_deref() else { return false; };
        let owned = match slot {
            "film_log_exp" | "dir_density_log_exp" => cast_slice(&p.film_log_exp),
            "film_curves" => cast_slice(&p.film_curves_norm),
            "print_log_exp" => cast_slice(&p.print_log_exp),
            "print_curves" => cast_slice(&p.print_curves),
            "dir_density_curves_0" => cast_slice(p.dir_curves.as_deref().unwrap_or_default()),
            "grain_layers_axis" | "grain_layers_layers" => {
                let Some(g) = p.grain.as_ref() else { return false; };
                if slot == "grain_layers_axis" { cast_slice(&g.axis) } else { cast_slice(&g.layers) }
            }
            "print_bands" | "scan_bands" | "print_pchip" | "scan_pchip" | "scan_mono1d" => {
                let spectrum = if slot.starts_with("print_") { &self.converted.print } else { &self.converted.scan };
                let Some(bands) = spectrum.get().and_then(|s| s.bands(s.print)) else { return false; };
                cast_slice(bands)
            }
            "film_cd" | "film_bd" | "print_illu" | "print_sens" => {
                let Some(s) = self.converted.print.get() else { return false; };
                cast_slice(match slot {
                    "film_cd" => s.dyes.as_slice(),
                    "film_bd" => s.base.as_slice(),
                    "print_illu" => s.light.as_slice(),
                    _ => s.sensitivity.as_slice(),
                })
            }
            "scan_cd" | "scan_bd" | "view_illu" => {
                let Some(s) = self.converted.scan.get() else { return false; };
                cast_slice(match slot {
                    "scan_cd" => s.dyes.as_slice(),
                    "scan_bd" => s.base.as_slice(),
                    _ => s.light.as_slice(),
                })
            }
            _ => return false,
        };
        !key.is_empty() && std::ptr::eq(owned, key)
    }

    pub(super) fn uniform(owner: Option<&Self>, xs: &[f64]) -> bool {
        if let Some(t) = owner {
            if let Some(p) = &t.profile {
                if std::ptr::eq(p.film_log_exp.as_slice(), xs) {
                    return *t.converted.film_uniform.get_or_init(|| super::is_uniform(xs));
                }
                if std::ptr::eq(p.print_log_exp.as_slice(), xs) {
                    return *t.converted.print_uniform.get_or_init(|| super::is_uniform(xs));
                }
            }
        }
        super::is_uniform(xs)
    }

    pub(super) fn grain_mono(owner: Option<&Self>, sl: &crate::GrainSublayersGpu) -> bool {
        let check = || sl.axis.chunks_exact(4).chain(sl.layers.chunks_exact(4))
            .all(|v| v[0] == v[1] && v[1] == v[2]);
        if let Some(t) = owner {
            if let Some(g) = t.profile.as_ref().and_then(|p| p.grain.as_ref()) {
                if std::sync::Arc::ptr_eq(&g.axis, &sl.axis) && std::sync::Arc::ptr_eq(&g.layers, &sl.layers) {
                    return *t.converted.grain_mono.get_or_init(check);
                }
            }
        }
        check()
    }
}

pub(super) enum Projection {
    Print {
        preflash: [f32; 3],
    },
    Scan {
        matrix: [[f32; 4]; 3],
        bw: [f32; 4],
    },
}

pub(super) struct SpectralPass<'a> {
    pub grid: SpectralGrid,
    pub source: &'a Spectrum,
    pub owner: Option<&'a crate::PreparedGpuTables>,
    pub norm: f32,
    pub projection: Projection,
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

/// In the combined variant print bands are a fixed-size 2.6 KiB uniform.
/// This frees one storage slot for C_max on devices with the WebGPU minimum
/// of eight storage bindings. The grain taps occupy a separate 96 B uniform.
#[derive(Clone, Copy, Default)]
pub(super) struct OpticalTail<'a> {
    pub grain: Option<&'a VerticalGrain>,
    pub gamut: Option<&'a super::GamutState>,
}

#[repr(C)]
#[derive(Clone, Copy, bytemuck::Pod, bytemuck::Zeroable)]
pub(super) struct VerticalGrain {
    pub size: [u32; 2],
    pub radius: u32,
    pub pad: u32,
    pub rect: [u32; 4],
    pub weights: [f32; 16],
}

const LOOKUP: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_lut.wgsl");
const MONO_SCAN: &str = include_str!("../../spektrafilm-shaders/wgsl/scan_mono1d.wgsl");
const PRINT_SCAN: &str = include_str!("../../spektrafilm-shaders/wgsl/fused_print_scan.wgsl");

// The lookup, interpolation and color math stay single-sourced in the WGSL
// files. Specialize only the input, output and binding declarations once.
fn optical_source(label: &str, grain: bool, gamut: bool) -> &'static str {
    static SOURCES: [std::sync::OnceLock<String>; 12] = [const { std::sync::OnceLock::new() }; 12];
    let family = match label {
        "print_pchip" | "scan_pchip" => 0,
        "scan_mono1d" => 1,
        "fused_print_scan" => 2,
        _ => unreachable!("optical tail requires a lookup pass"),
    };
    let index = family * 4 + grain as usize * 2 + gamut as usize;
    SOURCES[index].get_or_init(|| {
        let mut src = [LOOKUP, MONO_SCAN, PRINT_SCAN][family].to_string();
        let mut slot = if family == 2 { 9 } else { 5 };
        if grain {
            let helper = include_str!("../../spektrafilm-shaders/wgsl/grain_vertical.wgsl.inc")
                .replace("GRAIN_SLOT", &slot.to_string());
            slot += 1;
            src = src
                .replace("@compute @workgroup_size(256)", "@compute @workgroup_size(16, 8)")
                .replace("    let i = gid.x;", r#"    let filtered = vertical_density(gid);
    if gid.x >= grain_v.rect.z || gid.y >= grain_v.rect.w { return; }
    let i = gid.y * grain_v.rect.z + gid.x;"#)
                .replace("vec3<f32>(source[j], source[j+1u], source[j+2u])", "filtered")
                .replace("vec3<f32>(source[j], source[j + 1u], source[j + 2u])", "filtered");
            assert!(src.contains(" = filtered;") && src.contains(" = vertical_density(gid);"));
            src.push_str(&helper);
        }
        if gamut {
            let (body, _) = include_str!("../../spektrafilm-shaders/wgsl/gamut_compress.wgsl")
                .split_once("@group(0) @binding(2)").expect("gamut image binding");
            let body = body.replace("Params", "GamutParams")
                .replace("@binding(0)", &format!("@binding({slot})"))
                .replace("@binding(1)", &format!("@binding({})", slot + 1));
            if family == 2 {
                src = src.replace("var<storage, read> print_bands: array<Band>;",
                    &format!("var<uniform> print_bands: array<Band, {WL}>;"))
                    .replace("arrayLength(&print_bands)", &format!("{WL}u"));
            }
            let rgb = if family == 0 { "v" } else { "rgb" };
            let pos = src.find("    result[j] =").expect("optical result");
            src.insert_str(pos, &format!("    {rgb} = gamut_map({rgb});\n"));
            src.push_str(&body);
        }
        src
    })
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
        tail: OpticalTail<'_>,
    ) {
        // Counts and ROI vary even when every spectral table is identical.
        // Reuse a per-encoder parameter identity so the table group stays hot.
        let args = self.device.tile_uniform(&self.queue, label, uniform);
        let mut layout = vec![Uniform];
        layout.extend(inputs.iter().map(|_| Storage { read_only: true }));
        layout.push(Storage { read_only: false });
        let mut groups = [len.div_ceil(POINT_WORKGROUP_SIZE), 1];
        let grain = tail.grain.map(|kernel| {
            let mut k = *kernel;
            if label == "print_pchip" {
                // A separate print-density pass consumes every pixel.
                k.rect = [0, 0, k.size[0], k.size[1]];
            }
            groups = [k.rect[2].div_ceil(16), k.rect[3].div_ceil(8)];
            layout.push(Uniform);
            self.device.tile_uniform(&self.queue, "grain_vertical", bytes_of(&k))
        });
        if tail.gamut.is_some() {
            if label == "fused_print_scan" { layout[2] = Uniform; }
            layout.extend([Uniform, Storage { read_only: true }]);
        }
        let shader = if grain.is_some() || tail.gamut.is_some() {
            optical_source(label, grain.is_some(), tail.gamut.is_some())
        } else { shader };
        let pipe = self.cached_pipeline(shader, &layout);
        let entries: Vec<_> = std::iter::once(&args)
            .chain(inputs.iter().copied())
            .chain(std::iter::once(dest))
            .chain(grain.as_ref())
            .chain(tail.gamut.map(|g| &g.params))
            .chain(tail.gamut.map(|g| &g._cmax_buf))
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
        pass.dispatch_workgroups(groups[0], groups[1], 1);
    }

    fn prepare_spectral_lut(
        &self,
        encoder: &mut AuditCommandEncoder,
        pending: &mut Vec<PendingGrid>,
        pass: &SpectralPass<'_>,
    ) -> Option<PreparedSpectralLut> {
        if !self.can_prepare_spectral_lut(pass) { return None; }
        let SpectralPass { grid, source, owner, norm, projection } = pass;
        let n = grid.size;
        let bands = source.bands(matches!(projection, Projection::Print { .. }))?;
        let wavelengths = bands.len();
        let nodes = n.pow(3);
        let bytes = u64::from(nodes) * 48;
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
            Projection::Print { preflash } => {
                params.preflash[..3].copy_from_slice(preflash);
                ("print_pchip", "print_bands")
            }
            Projection::Scan { .. } => {
                params.scan = 1;
                ("scan_pchip", "scan_bands")
            }
        };
        let band_data: &[u8] = cast_slice(bands);
        let packed = self.tables.upload_profile(*owner, light_slot, band_data, || {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(light_slot),
                    // The fixed-size print uniform must include the zero-padded
                    // tail even for a non-standard spectrum with < WL bands.
                    contents: if params.scan == 0 { cast_slice(&source.bands) } else { band_data },
                    usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::UNIFORM,
                })
        });
        const LUT: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_lut.wgsl");
        const SLOPES: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_slopes.wgsl");
        let generation = DeviceTables::generation(*owner, slot, band_data);
        let table = if let Some(existing) = self.tables.find_profile(slot, bytes_of(&params), band_data, &generation) {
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
                OpticalTail::default(),
            );
            self.dispatch_spectral(
                encoder,
                "spectral_slopes",
                SLOPES,
                cast_slice(&[n, nodes, 0, 0]),
                &[&samples],
                &buffer,
                nodes,
                OpticalTail::default(),
            );
            #[cfg(not(feature = "resource-audit"))]
            super::export_tiles::track_table(&self.device, slot, &buffer);
            #[cfg(not(feature = "resource-audit"))]
            pending.push(PendingGrid {
                slot,
                generation,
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
        tail: OpticalTail<'_>,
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
            tail,
        );
        true
    }

    fn can_prepare_spectral_lut(&self, pass: &SpectralPass<'_>) -> bool {
        let n = pass.grid.size;
        if !(3..=33).contains(&n)
            || pass.source.bands(matches!(pass.projection, Projection::Print { .. })).is_none()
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
        match pass.projection {
            Projection::Print { preflash } => preflash.iter().all(|x| x.is_finite()),
            Projection::Scan { .. } => true,
        }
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
        tail: OpticalTail<'_>,
    ) -> bool {
        if print_curve.k < 2
            || post_scan > 2
            || self.device.limits().max_storage_buffers_per_shader_stage < 8
            || (tail.gamut.is_some() && self.device.limits().max_uniform_buffer_binding_size < (WL * 32) as u32)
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
            tail,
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
        tail: OpticalTail<'_>,
    ) -> bool {
        const N: usize = 1024;
        let SpectralPass { grid, source, owner, norm, projection } = pass;
        let Projection::Scan { matrix, bw } = projection else { return false; };
        let Some(bands) = source.bands(false) else { return false; };
        let wavelengths = bands.len();
        if !(3..=33).contains(&grid.size)
            || post_scan > 2
            || channel_mode > 2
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
        let band_data: &[u8] = cast_slice(bands);
        let packed = self.tables.upload_profile(owner, "scan_bands", band_data, || {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("scan_bands"),
                    contents: band_data,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        });
        let header = [low, high, norm];
        let knots_buf = self.tables.upload_with_header(owner, "scan_mono1d", cast_slice(&header), band_data, || {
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
            tail,
        );
        true
    }
}


#[cfg(test)]
mod tail_tests {
    use wgpu::naga;
    use super::*;

    #[test]
    fn all_optical_tails_parse_validate_and_fit_eight_storage_bindings() {
        for family in ["fused_print_scan", "scan_pchip", "scan_mono1d"] {
            for (grain, gamut) in [(true, false), (false, true), (true, true)] {
                let source = optical_source(family, grain, gamut);
                let module = naga::front::wgsl::parse_str(source)
                    .unwrap_or_else(|err| panic!("{family}: {}", err.emit_to_string(source)));
                naga::valid::Validator::new(naga::valid::ValidationFlags::all(), naga::valid::Capabilities::all())
                    .validate(&module).unwrap();
                let storage = module.global_variables.iter().filter(|(_, v)|
                    matches!(v.space, naga::AddressSpace::Storage { .. })).count();
                let limits = super::super::buffer_compute_limits(&wgpu::Limits::default(), true).unwrap();
                let uniforms = module.global_variables.iter().filter(|(_,v)|
                    matches!(v.space,naga::AddressSpace::Uniform)).count();
                assert!(storage <= 8 && storage <= limits.max_storage_buffers_per_shader_stage as usize);
                assert!(uniforms <= limits.max_uniform_buffers_per_shader_stage as usize);
                assert!(module.global_variables.iter().all(|(_,v)|v.binding.as_ref().is_none_or(|b|
                    b.group < limits.max_bind_groups && b.binding < limits.max_bindings_per_bind_group)));
                assert_eq!(module.entry_points[0].workgroup_size, if grain { [16, 8, 1] } else { [256, 1, 1] });
            }
        }
    }
}
