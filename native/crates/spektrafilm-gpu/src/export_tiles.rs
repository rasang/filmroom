//! Scoped per-pass reuse for export and tiled preview. No queue, map, or
//! driver allocation is performed under a TLS borrow.
use super::{CensusDeviceExt, CensusQueueExt};
use std::{cell::RefCell, collections::HashMap, marker::PhantomData, rc::Rc};
use wgpu::{Buffer, BufferDescriptor, BufferUsages, Device, util::BufferInitDescriptor};

pub(super) struct Pass {
    device: Device,
    identity: std::sync::Arc<()>,
    params: [HashMap<Vec<u8>, Buffer>; 2],
    uniforms: HashMap<(&'static str, u8), VaryingUniform>,
    uniform_runs: HashMap<&'static str, u8>,
    active_uniforms: bool,
    index_new_storage: bool,
    bindings: BindGroupCache,
    // Immutable device tables may be shared, but each role retains at most
    // one generation in this pass. File uploads can use their spare CPU plane.
    tables: HashMap<&'static str, Buffer>,
    fields: [Option<ResidentField>; 2],
    uncached_fields: [bool; 2],
    uploads: std::collections::VecDeque<Buffer>,
    bytes: usize,
    // Slots A, B, and up to three temporary buffers are already charged
    // for one expanded tile. Preview recycles optical scratch after its fence.
    // Slot 5 holds the 4-byte completion map, charged to the uniform
    // allowance. It can only be retired unmapped after the final fence.
    surfaces: [Option<Buffer>; 9],
    plane_bytes: u64,
    // Extra room is charged only to the mapped output in this phase.
    output_bytes: u64,
    constants_only: bool,
    resident_axis: bool,
}

thread_local! {
    static ACTIVE: RefCell<Option<Pass>> = const { RefCell::new(None) };
    static BETWEEN_PHASES: RefCell<Option<Transfer>> = const { RefCell::new(None) };
}

// A transfer exists only around one caller-owned region/export loop.
// Nested work cannot acquire the active pass. Drop restores the caller's
// context on early return, cancellation and unwind.
struct Transfer {
    device: Device,
    original: bool,
    borrowed: bool,
    previous: Option<Pass>,
    identity: Rc<()>,
}
struct TransferGuard(Option<Transfer>);
impl Drop for TransferGuard {
    fn drop(&mut self) {
        let retired = BETWEEN_PHASES.with(|slot| slot.replace(self.0.take()));
        drop(retired);
    }
}

fn enter_transfer(device: &Device, original: bool, previous: Option<Pass>) -> TransferGuard {
    let transfer = Transfer { device: device.clone(), original, borrowed: false, previous, identity: Rc::new(()) };
    TransferGuard(BETWEEN_PHASES.with(|slot| slot.replace(Some(transfer))))
}

pub(super) fn export_phases(device: &Device) -> impl Drop + use<> {
    enter_transfer(device, false, None)
}

pub(super) fn between_phases<T>(
    device: &Device, original: bool, previous: Option<Pass>, run: impl FnOnce() -> T,
) -> (T, Option<Pass>) {
    let _restore = enter_transfer(device, original, previous);
    let result = run();
    let next = BETWEEN_PHASES.with(|slot| slot.borrow_mut().as_mut()?.previous.take());
    (result, next)
}

pub(super) struct Scope(Option<Pass>, Option<Rc<()>>, PhantomData<Rc<()>>);
impl Drop for Scope {
    fn drop(&mut self) {
        let retired = ACTIVE.with(|slot| slot.replace(self.0.take()));
        if let Some(id) = self.1.take() {
            let reusable = retired.filter(|p| p.transferable()).map(|mut pass| {
                // Small image fields belong only to this phase's working
                // set. No pixels or referring groups survive a handoff.
                if pass.fields.iter().any(Option::is_some) {
                    pass.fields = Default::default();
                    drop(pass.reset_bindings());
                }
                pass.uncached_fields = [false; 2];
                pass
            });
            let _ = BETWEEN_PHASES.with(|slot| {
                let mut slot = slot.borrow_mut();
                let transfer = slot.as_mut().filter(|v| Rc::ptr_eq(&id, &v.identity))?;
                transfer.borrowed = false;
                transfer.previous = reusable;
                Some(())
            });
        }
    }
}

pub(super) fn begin(device: &Device, plane_bytes: u64) -> Scope {
    begin_inner(device, plane_bytes, false, false, false)
}

pub(super) fn begin_export(device: &Device, plane_bytes: u64) -> Scope {
    begin_inner(device, plane_bytes, false, false, true)
}

pub(super) fn constants(device: &Device) -> Scope {
    begin_inner(device, 0, true, true, false)
}

pub(super) fn physical(device: &Device) -> Scope {
    begin_inner(device, 0, false, true, true)
}

fn begin_inner(device: &Device, plane_bytes: u64, constants_only: bool, resident_axis: bool, transfer: bool) -> Scope {
    let handoff = if transfer {
        BETWEEN_PHASES.with(|slot| {
            let mut slot = slot.borrow_mut();
            let owner = slot.as_mut().filter(|v| &v.device == device && !v.borrowed)?;
            // An export's optical pass has its own memory plan. Do not
            // keep both that plan and a tile pass resident simultaneously.
            let participate = owner.original || !resident_axis;
            owner.borrowed = participate;
            Some((participate.then(|| owner.identity.clone()), owner.previous.take()))
        })
    } else { None };
    let (id, previous) = handoff.unwrap_or_default();
    let pass = previous.and_then(|old| {
        id.as_ref()?;
        old.retarget(device, plane_bytes, resident_axis)
    }).unwrap_or_else(|| Pass {
        device: device.clone(),
        identity: Default::default(),
        params: Default::default(),
        uniforms: Default::default(),
        uniform_runs: Default::default(),
        active_uniforms: false,
        index_new_storage: false,
        bindings: Default::default(),
        tables: Default::default(),
        fields: Default::default(),
        uncached_fields: [false; 2],
        uploads: Default::default(),
        bytes: 0,
        surfaces: Default::default(),
        plane_bytes,
        output_bytes: 0,
        constants_only,
        resident_axis,
    });
    Scope(ACTIVE.with(|slot| slot.replace(Some(pass))), id, PhantomData)
}

// Only the completed storage may travel between serial original-region calls.
// The guard and any enclosing TLS owner stay on the invoking thread. Never
// move a mapped input, in-flight work, or a larger allocation into a new plan.
impl Pass {
    fn transferable(&self) -> bool {
        !self.constants_only && !self.active_uniforms && self.uploads.is_empty()
            && !self.uniforms.values().any(|u| u.busy) && !self.has_unretired_handles()
    }

    // Keep only completed A/B and the first two spatial planes, all
    // compatible with the receiving budget. The physical prefix applies
    // its own precise capacity test before every dispatch.
    pub(super) fn retarget(mut self, device: &Device, limit: u64, physical: bool) -> Option<Self> {
        if !self.transferable() || self.device != *device || (!physical && limit == 0) { return None; }
        self.identity = Default::default();
        self.plane_bytes = limit;
        self.output_bytes = 0;
        self.resident_axis = physical;
        let mut budget = if physical { 28 << 20 } else { u64::MAX };
        for (i, slot) in self.surfaces.iter_mut().enumerate() {
            let Some(buffer) = slot else { continue; };
            if i >= 6 || i == Slot::Temp2 as usize || (!physical && buffer.size() > limit)
                || buffer.size() > budget {
                *slot = None;
            } else { budget -= buffer.size(); }
        }
        self.tables.clear();
        drop(self.reset_bindings());
        Some(self)
    }

    fn fits(&self, device: &Device, limit: u64) -> bool {
        !self.constants_only && !self.resident_axis && self.device == *device && self.plane_bytes <= limit && limit > 0
            && self.surfaces.iter().flatten().all(|b| b.size() <= limit)
            && !self.active_uniforms && !self.uniforms.values().any(|u| u.busy)
            && !self.has_unretired_handles()
    }

    // A cancelled chain can leave a borrowed surface out of its slot.
    // Do not park that buffer through a cached descriptor after cancellation.
    fn has_unretired_handles(&self) -> bool {
        self.bindings.ids.len() > self.surfaces.iter().flatten().count()
            + self.params[0].len() + self.params[1].len() + self.uniforms.len() + self.tables.len() + self.uploads.len()
            + self.fields.iter().flatten().count()
    }

    // A cancelled acquire can strand cached handles outside every slot.
    // Re-index *all* surviving owners after resetting descriptors. Otherwise
    // the next cancellation could be hidden by an unindexed constant.
    fn reset_bindings(&mut self) -> BindGroupCache {
        let old = std::mem::take(&mut self.bindings);
        for buffer in self.params.iter().flat_map(|m| m.values())
            .chain(self.uniforms.values().map(|u| &u.buffer))
            .chain(self.surfaces.iter().flatten())
            .chain(self.tables.values()).chain(self.uploads.iter())
            .chain(self.fields.iter().flatten().map(|v| &v.buffer))
        {
            self.bindings.track(buffer);
        }
        old
    }

    pub(super) fn bytes(&self) -> u64 {
        self.bytes as u64 + self.surfaces.iter().flatten().map(Buffer::size).sum::<u64>()
    }
}

impl Scope {
    pub(super) fn resume(&mut self, device: &Device, limit: u64, mut previous: Pass) {
        if previous.fits(device, limit) {
            previous.plane_bytes = limit;
            let empty = ACTIVE.with(|slot| slot.replace(Some(previous)));
            drop(empty);
        }
    }

    pub(super) fn park(&mut self, device: &Device, limit: u64) -> Option<Pass> {
        ACTIVE.with(|slot| slot.take()).filter(|pass| pass.fits(device, limit))
    }
}

fn with_pass<T>(device: &Device, f: impl FnOnce(&mut Pass) -> T) -> Option<T> {
    ACTIVE.with(|slot| {
        let mut slot = slot.try_borrow_mut().ok()?;
        let pass = slot.as_mut().filter(|p| &p.device == device)?;
        Some(f(pass))
    })
}

pub(super) fn identity(device: &Device) -> Option<std::sync::Arc<()>> {
    with_pass(device, |pass| pass.identity.clone())
}

pub(super) fn is_sized(device: &Device) -> bool {
    with_pass(device, |pass| pass.plane_bytes != 0).unwrap_or(false)
}

pub(super) fn preview_constants_active(device: &Device) -> bool {
    with_pass(device, |pass| pass.resident_axis).unwrap_or(false)
}

// A Buffer is an owned wgpu identity, never an address. An ID cannot be
// reused while a descriptor keyed by that ID exists. Whole-buffer bindings
// are the hot case and require no heap allocation for their key.
#[derive(Default)]
struct BindGroupCache {
    ids: HashMap<Buffer, u64>,
    next_id: u64,
    groups: HashMap<BindingKey, wgpu::BindGroup>,
}

// The fused vertical grain + print + scan + gamut kernel has the largest
// descriptor: eight storage buffers and four uniforms. Include all twelve
// identities even when only the last binding (e.g. gamut table) changes.
const MAX_KEY_BUFFERS: usize = 12;

#[derive(Hash, PartialEq, Eq)]
struct BindingKey {
    layout: wgpu::BindGroupLayout,
    buffers: [u64; MAX_KEY_BUFFERS],
    views: Vec<(u8, u64, Option<wgpu::BufferSize>)>,
}

impl BindGroupCache {
    fn track(&mut self, buffer: &Buffer) {
        if self.ids.contains_key(buffer) { return; }
        let Some(id) = self.next_id.checked_add(1) else { return; };
        self.next_id = id;
        self.ids.insert(buffer.clone(), id);
    }

    fn key(&self, desc: &wgpu::BindGroupDescriptor<'_>) -> Option<BindingKey> {
        let mut buffers = [0; MAX_KEY_BUFFERS];
        let mut views = Vec::new();
        if desc.entries.is_empty() || desc.entries.len() > buffers.len() { return None; }
        for (i, entry) in desc.entries.iter().enumerate() {
            let wgpu::BindingResource::Buffer(b) = &entry.resource else { return None; };
            if entry.binding != i as u32 { return None; }
            buffers[i] = *self.ids.get(b.buffer)?;
            if b.offset != 0 || b.size.is_some() { views.push((i as u8, b.offset, b.size)); }
        }
        Some(BindingKey { layout: desc.layout.clone(), buffers, views })
    }
}

pub(super) fn forget(device: &Device, buffer: &Buffer) {
    // Release driver handles outside the TLS borrow.
    let stale = with_pass(device, |pass| {
        let cache = &mut pass.bindings;
        let id = cache.ids.remove(buffer)?;
        let mut stale = Vec::new();
        cache.groups.retain(|k, group| {
            if !k.buffers.contains(&id) { return true; }
            stale.push(group.clone());
            false
        });
        Some(stale)
    });
    drop(stale);
}

struct ResidentField {
    crop: [u32; 4],
    bytes: Vec<u8>,
    buffer: Buffer,
}

/// A retained full-frame scattering field already reserves host, device
/// and staging bytes. Use the staging allowance for an immutable snapshot
/// on direct-map devices. Only compare the exact footprint sampled by this
/// tile. An edit outside it will be detected before its first affected tile.
/// No pointer identity, device-global cache, or disk window is involved.
pub(super) fn resident_field(
    device: &Device, enlarger: bool, field: &crate::DiffusionScatteredGpu<'_>,
    [x, y, w, h]: [u32; 4],
) -> Option<Buffer> {
    if !BETWEEN_PHASES.with(|slot| slot.borrow().as_ref()
        .is_some_and(|v| v.device == *device && !v.original && v.borrowed))
        || !device.features().contains(wgpu::Features::MAPPABLE_PRIMARY_BUFFERS) { return None; }
    let role = usize::from(enlarger);
    let bytes: &[u8] = bytemuck::cast_slice(field.field);
    let len = u64::try_from(bytes.len()).ok()?;
    let full = field.crop == [0, 0, field.small_w, field.small_h];
    let admitted = full && len != 0 && len <= 16 << 20
        && len <= u64::from(device.limits().max_storage_buffer_binding_size)
        && len <= device.limits().max_buffer_size;
    let old = with_pass(device, |pass| {
        if pass.resident_axis || pass.constants_only || pass.uncached_fields[role] { return None; }
        Some(pass.fields[role].take())
    })??;
    if let Some(value) = old {
        let same = admitted && value.crop == field.crop && value.bytes.len() == bytes.len()
            && (y..y+h).all(|row| {
                let start = (row as usize * field.small_w as usize + x as usize) * 12;
                let end = start + w as usize * 12;
                bytes[start..end] == value.bytes[start..end]
            });
        if same {
            let buffer = value.buffer.clone();
            with_pass(device, |pass| pass.fields[role] = Some(value));
            return Some(buffer);
        }
        forget(device, &value.buffer);
        with_pass(device, |pass| pass.uncached_fields[role] = true);
        return None;
    }
    if !admitted { return None; }
    let mut snapshot = Vec::new();
    snapshot.try_reserve_exact(bytes.len()).ok()?;
    if snapshot.capacity() > bytes.len() { return None; }
    snapshot.extend_from_slice(bytes);
    let buffer = device.census_create_buffer(&BufferDescriptor {
        label: Some("resident_scattered_field"), size: len,
        usage: BufferUsages::STORAGE | BufferUsages::MAP_WRITE, mapped_at_creation: true,
    });
    buffer.slice(..).get_mapped_range_mut().copy_from_slice(bytes);
    buffer.unmap();
    with_pass(device, |pass| {
        pass.bindings.track(&buffer);
        pass.fields[role] = Some(ResidentField { crop: field.crop, bytes: snapshot, buffer: buffer.clone() });
    });
    Some(buffer)
}

pub(super) fn track_table(device: &Device, role: &'static str, buffer: &Buffer) {
    let old = with_pass(device, |pass| {
        if pass.constants_only || pass.tables.get(role) == Some(buffer) { return None; }
        pass.bindings.track(buffer);
        pass.tables.insert(role, buffer.clone())
    }).flatten();
    if let Some(old) = old { forget(device, &old); }
}

pub(super) fn track_upload(device: &Device, buffer: &Buffer, file_primary: bool) {
    let old = with_pass(device, |pass| {
        if pass.constants_only || pass.resident_axis { return None; }
        if let Some(i) = pass.uploads.iter().position(|b| b == buffer) {
            let _ = pass.uploads.remove(i);
        }
        pass.bindings.track(buffer);
        pass.uploads.push_back(buffer.clone());
        (pass.uploads.len() > 2 + usize::from(file_primary)).then(|| pass.uploads.pop_front()).flatten()
    }).flatten();
    if let Some(old) = old { forget(device, &old); }
}

pub(super) fn release_uploads(device: &Device) {
    let uploads = with_pass(device, |pass| std::mem::take(&mut pass.uploads));
    for old in uploads.into_iter().flatten() { forget(device, &old); }
}

// All attempts, unkeyable descriptors, and hits. Include cold misses and
// unsupported views in the denominator when reporting a hit rate.
thread_local! {
    static COUNTS: std::cell::Cell<[u64; 3]> = const { std::cell::Cell::new([0; 3]) };
}

pub(super) fn binding_counts() -> [u64; 3] { COUNTS.with(std::cell::Cell::get) }

pub(super) fn bind_group(device: &Device, desc: &wgpu::BindGroupDescriptor<'_>) -> wgpu::BindGroup {
    let cached = with_pass(device, |pass| {
        let cache = &pass.bindings;
        let key = cache.key(desc)?;
        Some((cache.groups.get(&key).cloned(), key))
    });
    if let Some(keyed) = &cached {
        COUNTS.with(|cell| {
            let mut v = cell.get();
            v[0] += 1;
            if let Some((hit, _)) = keyed { v[2] += u64::from(hit.is_some()); }
            else { v[1] += 1; }
            cell.set(v);
        });
    }
    let Some((hit, key)) = cached.flatten() else { return device.create_bind_group(desc); };
    if let Some(group) = hit { return group; }
    let group = device.create_bind_group(desc);
    with_pass(device, |pass| {
        if pass.bindings.groups.len() < 256 {
            pass.bindings.groups.insert(key, group.clone());
        }
    });
    group
}

struct VaryingUniform {
    buffer: Buffer,
    uploaded: Vec<u8>,
    busy: bool,
}

/// An unlocked checkpoint can reenter the backend. Only the outermost
/// encoder in a pass may release uniforms for reuse. A cancelled encoder
/// leaves busy entries unavailable until a subsequent completed map.
pub(super) struct UniformRun<'a>(Option<&'a Device>);

pub(super) fn begin_uniforms(device: &Device) -> UniformRun<'_> {
    let owner = with_pass(device, |pass| {
        // A nested encoder does not own cancellation cleanup. Stop adding
        // fresh strong handles until the next top-level run, even if a
        // callback reenters repeatedly before this submission completes.
        let owner = !pass.constants_only && !std::mem::replace(&mut pass.active_uniforms, true);
        pass.index_new_storage = owner;
        owner
    }).unwrap_or(false);
    UniformRun(owner.then_some(device))
}

impl UniformRun<'_> {
    pub(super) fn complete(mut self) {
        if let Some(device) = self.0.take() {
            with_pass(device, |pass| {
                pass.active_uniforms = false;
                for entry in pass.uniforms.values_mut() { entry.busy = false; }
                pass.uniform_runs.clear();
            });
        }
    }
}

impl Drop for UniformRun<'_> {
    fn drop(&mut self) {
        if let Some(device) = self.0 {
            // The encoder was interrupted. Descriptors hold strong handles
            // to planes that may never retire. Rebuild the index from real
            // owners only. Leave busy uniforms alone until a completed run.
            let stale = with_pass(device, |pass| {
                pass.active_uniforms = false;
                pass.reset_bindings()
            });
            drop(stale);
        }
    }
}

/// A parameter buffer is single-use until the encoder has submitted all
/// consumers. Further queue writes belong to the next submission. Repeated
/// jobs receive distinct slots in dispatch order.
/// Keep unusual long chains on the existing immutable fallback.
pub(super) fn varying_uniform(device: &Device, queue: &wgpu::Queue, role: &'static str, data: &[u8]) -> Option<Buffer> {
    if data.is_empty() || data.len() > 1024 || data.len() % 4 != 0 { return None; }
    let (key, old) = with_pass(device, |pass| {
        if !pass.active_uniforms { return None; }
        // A cold pass crosses many combinations of clipped tile sizes,
        // mapped inputs and readbacks. Keep the buffer identity stable
        // across sizes, but never alias two jobs in the same submission.
        let index = if matches!(role, "preview_axis_params" | "optical_resampling_params"
            | "diff_mix_params" | "halation_blur_params" | "halation_acc_params" | "dir_blur_params") {
            let cursor = pass.uniform_runs.entry(role).or_default();
            if *cursor >= 64 { return None; }
            *cursor += 1;
            *cursor - 1
        } else { 0 };
        let key = (role, index);
        if let Some(entry) = pass.uniforms.get_mut(&key) {
            if entry.busy || entry.buffer.size() != data.len() as u64 { return None; }
            let changed = entry.uploaded != data;
            if changed { entry.uploaded.copy_from_slice(data); }
            entry.busy = true;
            return Some((key, Some((entry.buffer.clone(), changed))));
        }
        (pass.bytes + data.len() <= 512 * 1024 - 4
            && pass.uniforms.len() + pass.params[0].len() + pass.params[1].len() < 512)
            .then_some((key, None))
    })??;
    if let Some((buffer, changed)) = old {
        if changed { queue.census_write_buffer(&buffer, 0, data); }
        return Some(buffer);
    }
    let buffer = device.census_create_buffer_init(&BufferInitDescriptor {
        label: Some(role), contents: data, usage: BufferUsages::UNIFORM | BufferUsages::COPY_DST,
    });
    with_pass(device, |pass| {
        pass.bytes += data.len();
        pass.bindings.track(&buffer);
        pass.uniforms.insert(key, VaryingUniform {
            buffer: buffer.clone(), uploaded: data.to_vec(), busy: true,
        });
    });
    Some(buffer)
}

// Callers label only immutable kernels, curves and uniforms. Compare every byte,
// with distinct maps for usage flags. No image data belongs in these maps.
pub(super) fn constant(device: &Device, desc: &BufferInitDescriptor<'_>) -> Option<Buffer> {
    let key = desc.contents;
    if key.is_empty() || key.len() > 16384 {
        return None;
    }
    let kind = if desc.usage == BufferUsages::UNIFORM {
        0
    } else if desc.usage == BufferUsages::STORAGE && desc.label.is_some_and(|label|
        label.contains("blur_kernel") || matches!(label, "highlight_global_max" | "gaussian_kernel" |
            "grain_layers_axis" | "grain_layers_layers" |
            "grain_layers_sl_params" | "dir_density_log_exp" | "dir_density_curves_0")) {
        1
    } else {
        return None;
    };
    let (hit, room) = with_pass(device, |pass| {
        (pass.params[kind].get(key).cloned(),
         pass.bytes + key.len() <= 512 * 1024 - 4 &&
         pass.uniforms.len() + pass.params[0].len() + pass.params[1].len() < 512)
    })?;
    if hit.is_some() || !room {
        return hit;
    }
    let b = device.census_create_buffer_init(desc);
    with_pass(device, |pass| {
        pass.bytes += key.len();
        pass.bindings.track(&b);
        pass.params[kind].insert(key.to_vec(), b.clone());
    });
    Some(b)
}

/// The tile grid may vary by one pixel, and samples occupy an optional
/// output tail. A slightly smaller tile can use the same physical slot.
/// Bindings use explicit dimensions. Only complete, unmapped buffers are
/// returned here. No previous contents are inputs for a subsequent tile.
#[derive(Clone, Copy)]
pub(super) enum Slot { Input, Output, Temp0, Temp1, Temp2, Completion, Aux0, Aux1, Aux2 }

pub(super) fn acquire(device: &Device, slot: Slot, desc: &BufferDescriptor<'_>) -> Buffer {
    let reservation = with_pass(device, |pass| {
        let size = if matches!(slot, Slot::Output) { pass.output_bytes.max(desc.size) } else { desc.size };
        (pass.surfaces[slot as usize].take(), pass.plane_bytes, size)
    });
    let Some((old, plane, size)) = reservation else {
        return device.census_create_buffer(desc);
    };
    if let Some(buffer) = old {
        if buffer.usage().contains(desc.usage) && buffer.size() >= size {
            return buffer;
        }
        forget(device, &buffer);
        drop(buffer);
    }
    let mut next = desc.clone();
    if !matches!(slot, Slot::Completion | Slot::Aux0 | Slot::Aux1 | Slot::Aux2) {
        next.size = size.max(plane);
    }
    let buffer = device.census_create_buffer(&next);
    // Allow the very first dispatch to populate the descriptor cache.
    // Tracking is not retirement: only a completed ticket can return a
    // surface to its slot. An interrupted run releases the descriptor.
    if matches!(slot, Slot::Input | Slot::Output | Slot::Temp0 | Slot::Temp1 | Slot::Temp2)
        && desc.usage.contains(BufferUsages::STORAGE)
    {
        with_pass(device, |pass| {
            if pass.active_uniforms && pass.index_new_storage && pass.plane_bytes != 0 && !pass.resident_axis {
                pass.bindings.track(&buffer);
            }
        });
    }
    buffer
}

pub(super) fn reserve_output(device: &Device, bytes: u64) {
    with_pass(device, |pass| pass.output_bytes = bytes);
}

pub(super) fn retire(device: &Device, slot: Slot, buffer: &Buffer) {
    let old = with_pass(device, |pass| {
        if pass.constants_only { return None; }
        pass.bindings.track(buffer);
        pass.surfaces[slot as usize].replace(buffer.clone())
    }).flatten();
    if let Some(old) = old.filter(|old| old != buffer) {
        forget(device, &old);
    }
}

/// A small edge tile may use the unbatched path, with separate live effect
/// owners. Retire the prior batched tile's temporary planes before it starts.
pub(super) fn discard_temps(device: &Device) {
    let retired = with_pass(device, |pass| {
        [Slot::Temp0, Slot::Temp1, Slot::Temp2].map(|slot| pass.surfaces[slot as usize].take())
    });
    for buffer in retired.into_iter().flatten().flatten() {
        forget(device, &buffer);
    }
}

/// Physical tiles have variable extents. Charge excess capacity of each
/// retained slot against *this* block's remaining admission, before acquiring
/// any of its buffers. Scatter and axis fallback keep only matching planes.
pub(super) fn trim_physical(device: &Device, needed: [u64; 9], mut spare: u64) {
    let retired = with_pass(device, |pass| {
        if !pass.resident_axis || pass.constants_only { return None; }
        let orphaned = pass.has_unretired_handles().then(|| pass.reset_bindings());
        let buffers: [Option<Buffer>; 9] = std::array::from_fn(|i| {
            let slot = &mut pass.surfaces[i];
            let excess = slot.as_ref()?.size().saturating_sub(needed[i]);
            if needed[i] == 0 || excess > spare {
                return slot.take();
            }
            spare -= excess;
            None
        });
        Some((buffers, orphaned))
    }).flatten();
    if let Some((buffers, _)) = retired {
        for buffer in buffers.into_iter().flatten() { forget(device, &buffer); }
    }
}

/// Release all parked scratch planes in the current scope while preserving
/// immutable cached constants (kernels and uniforms).
pub(super) fn discard_surfaces(device: &Device) {
    let retired = with_pass(device, |pass| {
        let bindings = pass.has_unretired_handles().then(|| pass.reset_bindings());
        (std::mem::take(&mut pass.surfaces), bindings)
    }).map(|(buffers, _)| buffers);
    for buffer in retired.into_iter().flatten().flatten() {
        forget(device, &buffer);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::WgpuBackend;

    #[test]
    fn first_binding_survives_completion_but_cancelled_planes_do_not_accumulate() {
        let Some(gpu) = WgpuBackend::new() else { return; };
        let device = &gpu.device;
        let _pass = begin_export(device, 128);
        let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: None,
            entries: &[wgpu::BindGroupLayoutEntry {
                binding: 0, visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Storage { read_only: true },
                    has_dynamic_offset: false, min_binding_size: None,
                }, count: None,
            }],
        });
        let make = |size| acquire(device, Slot::Output, &BufferDescriptor {
            label: None, size, usage: BufferUsages::STORAGE, mapped_at_creation: false,
        });
        let bind = |buffer: &Buffer| bind_group(device, &wgpu::BindGroupDescriptor {
            label: None, layout: &layout,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: buffer.as_entire_binding() }],
        });
        let counts = || with_pass(device, |p| (p.bindings.ids.len(), p.bindings.groups.len())).unwrap();
        let first = begin_uniforms(device);
        let output = make(128);
        let group = bind(&output);
        assert_eq!(counts(), (1, 1));
        assert!(with_pass(device, |p| p.surfaces[Slot::Output as usize].is_none()).unwrap());
        for _ in 0..8 {
            let nested = begin_uniforms(device);
            let _descriptor = bind(&make(128));
            drop(nested);
            assert_eq!(counts(), (1, 1));
        }
        first.complete();
        retire(device, Slot::Output, &output);
        let second = begin_uniforms(device);
        let reused = make(128);
        assert_eq!(bind(&reused), group);
        retire(device, Slot::Output, &reused);
        let larger = make(160);
        assert_ne!(larger, output);
        assert_eq!(counts(), (1, 0));
        assert_ne!(bind(&larger), group);
        drop(second);
        assert_eq!(counts(), (0, 0));
        for _ in 0..8 {
            let aborted = begin_uniforms(device);
            let _descriptor = bind(&make(128));
            assert_eq!(counts(), (1, 1));
            drop(aborted);
            assert_eq!(counts(), (0, 0));
        }
    }

    #[test]
    fn only_output_uses_the_admitted_capture_tail_and_reuses_it_until_phase_exit() {
        let Some(gpu) = WgpuBackend::new() else { return; };
        let device = &gpu.device;
        let _owner = export_phases(device);
        let make = |slot, size| acquire(device, slot, &BufferDescriptor {
            label: Some("capture_tail"),
            size,
            usage: BufferUsages::STORAGE,
            mapped_at_creation: false,
        });
        {
            let _first = begin_export(device, 128);
            reserve_output(device, 160);
            let first = make(Slot::Output, 112);
            let other = make(Slot::Temp0, 112);
            assert_eq!((first.size(), other.size()), (160, 128));
            retire(device, Slot::Temp0, &other);
            retire(device, Slot::Output, &first);
            let second = make(Slot::Output, 152);
            assert_eq!(first, second);
            retire(device, Slot::Output, &second);
        }
        let _second = begin_export(device, 128);
        let next = make(Slot::Output, 120);
        assert_eq!(next.size(), 128);
        retire(device, Slot::Output, &next);
    }

    #[test]
    fn phase_transfer_keeps_only_compatible_retired_planes() {
        let Some(gpu) = WgpuBackend::new() else { return; };
        let device = &gpu.device;
        let _owner = export_phases(device);
        let make = |slot, size| acquire(device, slot, &BufferDescriptor {
            label: Some("phase_test"),
            size,
            usage: BufferUsages::STORAGE,
            mapped_at_creation: false,
        });
        let original = {
            let _first = begin_export(device, 128);
            let value = make(Slot::Temp0, 64);
            retire(device, Slot::Temp0, &value);
            value
        };
        {
            let _suffix = begin_export(device, 256);
            let second = make(Slot::Temp0, 128);
            assert_eq!(original, second);
            retire(device, Slot::Temp0, &second);
        }
        {
            let _small = begin_export(device, 64);
            let third = make(Slot::Temp0, 64);
            assert_ne!(original, third);
            assert_eq!(third.size(), 64);
        }
    }

    #[test]
    fn resident_field_requires_budgeted_scope_and_exact_sampled_bytes() {
        let Some(gpu) = WgpuBackend::new() else { return; };
        if !gpu.mappable_primary_buffers() { return; }
        let device = &gpu.device;
        let mut values = [0.0; 5*3*3];
        let lookup = |data: &[f32], crop, enlarger| resident_field(device, enlarger,
            &crate::DiffusionScatteredGpu { field: data, small_w:5, small_h:3, d:4, p_s:0.2,
                band_y0:0, band_x0:0, crop:[0,0,5,3] }, crop);
        let top = [0,0,2,2];
        assert!(lookup(&values, top, false).is_none());
        let _owner = export_phases(device);
        let _scope = begin_export(device, 1024);
        let first = lookup(&values, top, false).unwrap();
        assert_ne!(lookup(&values, top, true).unwrap(), first);
        values[44] = -0.;
        assert_eq!(lookup(&values, top, false).unwrap(), first);
        assert!(lookup(&values, [3,1,2,2], false).is_none());
        assert!(lookup(&values, top, false).is_none());
        assert!(lookup(&values, top, true).is_some());
    }

    #[test]
    fn independent_backend_devices_cannot_resume_each_others_surfaces() {
        let Some(first) = WgpuBackend::new() else { return; };
        let Some(second) = WgpuBackend::new() else { return; };
        let mut scope = begin(&first.device, 128);
        assert!(with_pass(&second.device, |_| ()).is_none());
        let parked = scope.park(&first.device, 128).unwrap();
        assert!(!parked.fits(&second.device, 128));
    }

    #[test]
    fn physical_overcapacity_is_charged_once_and_orphans_are_dropped() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = physical(device);
        let desc = BufferDescriptor {
            label: None, size: 128, usage: BufferUsages::STORAGE, mapped_at_creation: false,
        };
        for slot in [Slot::Input, Slot::Output, Slot::Temp0] {
            retire(device, slot, &acquire(device, slot, &desc));
        }
        trim_physical(device, [64, 64, 0, 0, 0, 0, 0, 0, 0], 64);
        assert_eq!(with_pass(device, |p| (p.bytes(), p.bindings.ids.len())), Some((128, 1)));
        drop(acquire(device, Slot::Input, &desc)); // cancelled before retirement
        discard_surfaces(device);
        assert_eq!(with_pass(device, |p| (p.bytes(), p.bindings.ids.len())), Some((0, 0)));
        let uniform = BufferInitDescriptor { label: Some("constant"), contents: &[0; 16], usage: BufferUsages::UNIFORM };
        let _constant = constant(device, &uniform).unwrap();
        for _ in 0..2 {
            retire(device, Slot::Input, &acquire(device, Slot::Input, &desc));
            drop(acquire(device, Slot::Input, &desc));
            assert_eq!(with_pass(device, |p| p.has_unretired_handles()), Some(true));
            discard_surfaces(device);
            assert_eq!(with_pass(device, |p| (p.bytes(), p.bindings.ids.len())), Some((16, 1)));
        }
    }

    #[test]
    fn scoped_groups_key_live_handles_by_exact_view() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = gpu.preview_tile_scope_sized(2, 0, None, 512);
        let desc = BufferDescriptor {
            label: None, size: 48, usage: BufferUsages::STORAGE, mapped_at_creation: false,
        };
        let first = acquire(device, Slot::Temp0, &desc);
        assert_eq!(first.size(), 512 * 12);
        retire(device, Slot::Temp0, &first);
        let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: None,
            entries: &[wgpu::BindGroupLayoutEntry {
                binding: 0, visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Storage {read_only: true},
                    has_dynamic_offset: false, min_binding_size: None,
                }, count: None,
            }],
        });
        let make_view = |buf: &Buffer, offset, size| bind_group(device, &wgpu::BindGroupDescriptor {
            label: None, layout: &layout,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::Buffer(
                wgpu::BufferBinding {buffer: buf, offset, size}) }],
        });
        let make = |buf: &Buffer, size| make_view(buf, 0, size);
        let group = make(&first, None);
        let partial = wgpu::BufferSize::new(48);
        assert_eq!(make(&first, partial), make(&first, partial));
        assert_ne!(make(&first, partial), make_view(&first, 256, partial));
        assert_eq!(make_view(&first, 256, partial), make_view(&first, 256, partial));
        assert_ne!(make(&first, partial), make(&first, wgpu::BufferSize::new(64)));
        assert_eq!(group, make(&first, None));
        assert_ne!(group, make(&first, wgpu::BufferSize::new(48)));
        let foreign = device.create_buffer(&desc);
        assert_ne!(make(&foreign, None), make(&foreign, None));
        assert_eq!(acquire(device, Slot::Temp0, &desc), first);
        retire(device, Slot::Temp0, &first);
        discard_temps(device);
        assert_ne!(make(&first, None), group);
        assert_eq!(with_pass(device, |p| (p.bindings.ids.len(), p.bindings.groups.len())), Some((0,0)));
    }

    #[test]
    fn fused_optical_layout_keys_all_twelve_bindings() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = begin(device, 128);
        let uniform = constant(device, &BufferInitDescriptor {
            label: None, contents: &[0; 16], usage: BufferUsages::UNIFORM,
        }).unwrap();
        let storage = |v| constant(device, &BufferInitDescriptor {
            label: Some("gaussian_kernel"), contents: &[v; 16], usage: BufferUsages::STORAGE,
        }).unwrap();
        let first = storage(1);
        let second = storage(2);
        let is_uniform = |i: u32| matches!(i, 0 | 2 | 9 | 10);
        let entries = (0..12).map(|binding| wgpu::BindGroupLayoutEntry {
            binding, visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Buffer {
                ty: if is_uniform(binding) { wgpu::BufferBindingType::Uniform }
                    else { wgpu::BufferBindingType::Storage { read_only: true } },
                has_dynamic_offset: false, min_binding_size: None,
            }, count: None,
        }).collect::<Vec<_>>();
        let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: None, entries: &entries,
        });
        let make = |last: &Buffer| {
            let entries = (0..12).map(|binding| {
                let buf = if binding == 11 { last } else if is_uniform(binding) { &uniform } else { &first };
                wgpu::BindGroupEntry { binding, resource: buf.as_entire_binding() }
            }).collect::<Vec<_>>();
            bind_group(device, &wgpu::BindGroupDescriptor { label: None, layout: &layout, entries: &entries })
        };
        let before = binding_counts();
        let a = make(&first);
        assert_eq!(a, make(&first));
        assert_ne!(a, make(&second));
        assert_eq!(a, make(&first));
        let after = binding_counts();
        assert_eq!(std::array::from_fn(|i| after[i] - before[i]), [4, 0, 2]);
        forget(device, &first);
        assert_eq!(with_pass(device, |p| p.bindings.groups.len()), Some(0));
    }

    #[test]
    fn mutable_uniform_is_not_reused_before_completion() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = begin(device, 0);
        let write = |v| varying_uniform(device, &gpu.queue, "varying", &[v; 16]);
        let run = begin_uniforms(device);
        let first = write(1).unwrap();
        let axis = |v| varying_uniform(device, &gpu.queue, "preview_axis_params", &[v; 48]).unwrap();
        let horizontal = axis(1);
        let vertical = axis(2);
        assert_ne!(horizontal, vertical);
        begin_uniforms(device).complete(); // nested callback cannot release outer uniforms
        assert!(write(2).is_none());
        run.complete();
        let _next = begin_uniforms(device);
        assert_eq!(write(3), Some(first));
        assert_eq!(axis(4), horizontal);
        assert_eq!(axis(5), vertical);
        assert_eq!(with_pass(device, |p| p.bytes()), Some(112));
    }

    #[test]
    fn different_tile_shapes_reuse_distinct_uniforms_after_submission() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = begin(device, 1024);
        for role in ["halation_blur_params", "halation_acc_params", "dir_blur_params"] {
            let encode = |n| varying_uniform(device, &gpu.queue, role, &[n; 16]);
            let run = begin_uniforms(device);
            let first = encode(1).unwrap();
            let second = encode(2).unwrap();
            assert_ne!(first, second);
            run.complete();
            let next = begin_uniforms(device);
            assert_eq!(encode(3).unwrap(), first);
            assert_eq!(encode(4).unwrap(), second);
            next.complete();
        }
        gpu.queue.submit([]);
        device.poll(wgpu::Maintain::Wait);
    }

    #[test]
    fn preview_completion_slot_and_planes_never_park_in_constants_only_scope() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let _scope = gpu.preview_constants_scope();
        let weights = BufferInitDescriptor {
            label: Some("preview_blur_kernel"), contents: &[0; 64], usage: BufferUsages::STORAGE,
        };
        assert_eq!(constant(device, &weights).unwrap(), constant(device, &weights).unwrap());
        for slot in [Slot::Input, Slot::Output, Slot::Temp0, Slot::Completion] {
            let desc = BufferDescriptor {
                label: None, size: 64, usage: BufferUsages::COPY_DST, mapped_at_creation: false,
            };
            let first = acquire(device, slot, &desc);
            retire(device, slot, &first);
            assert_ne!(first, acquire(device, slot, &desc));
            assert_eq!(with_pass(device, |p| p.bytes()), Some(64));
        }
        for label in ["highlight_global_max", "gaussian_kernel"] {
            let immutable = BufferInitDescriptor {
                label: Some(label), contents: &[0; 4], usage: BufferUsages::STORAGE,
            };
            let changed = BufferInitDescriptor { contents: &[1; 4], ..immutable };
            let original = constant(device, &immutable).unwrap();
            assert_eq!(original, constant(device, &immutable).unwrap());
            assert_ne!(original, constant(device, &changed).unwrap());
        }
        assert!(constant(device, &BufferInitDescriptor {
            label: Some("preview_axis_strip_input"), contents: &[0; 4], usage: BufferUsages::STORAGE,
        }).is_none());
    }

    #[test]
    fn preview_completion_slot_is_four_bytes_and_requires_explicit_retirement() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let device = &gpu.device;
        let desc = BufferDescriptor {
            label: Some("completion_slot"), size: 4,
            usage: BufferUsages::COPY_DST | BufferUsages::MAP_READ, mapped_at_creation: false,
        };
        let _scope = begin(device, 12*1024*1024);
        let first = acquire(device, Slot::Completion, &desc);
        assert_eq!(first.size(), 4);
        let second = acquire(device, Slot::Completion, &desc);
        assert_ne!(first, second);
        retire(device, Slot::Completion, &second);
        assert_eq!(with_pass(device, |p| p.bytes()), Some(4));
        assert_eq!(acquire(device, Slot::Completion, &desc), second);
        assert_eq!(with_pass(device, |p| p.bytes()), Some(0));
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn original_scratch_moves_only_retired_slots_and_restores_the_calling_worker() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let device = &gpu.device;
        let desc = BufferDescriptor {
            label: Some("original_scratch_test"), size: 2048,
            usage: BufferUsages::STORAGE, mapped_at_creation: false,
        };
        let outer = begin(device, 0);
        let outside = acquire(device, Slot::Temp0, &desc);
        retire(device, Slot::Temp0, &outside);
        let mut call = begin(device, 0);
        let first = acquire(device, Slot::Temp0, &desc);
        assert_ne!(first, outside);
        retire(device, Slot::Temp0, &first);
        let pool = call.park(device, 2048).unwrap();
        assert_eq!(pool.bytes(), 2048);
        drop(call);
        assert_eq!(acquire(device, Slot::Temp0, &desc), outside);
        drop(outer);
        let pool = std::thread::scope(|threads| threads.spawn(|| {
            let mut next = begin(device, 0);
            next.resume(device, 2048, pool);
            let small = acquire(device, Slot::Temp0, &BufferDescriptor {size: 512, ..desc});
            assert_eq!(small, first);
            retire(device, Slot::Temp0, &small);
            next.park(device, 2048).unwrap()
        }).join().unwrap());
        let mut last = begin(device, 0);
        last.resume(device, 512, pool);
        assert_ne!(acquire(device, Slot::Temp0, &desc), first);
        retire(device, Slot::Temp0, &first);
        assert!(last.park(device, 512).is_none());
        drop(last);
        let incomplete = gpu.original_tile_scope(1, 256, None);
        assert!(gpu.finish_original_tiles(incomplete, 256).is_none());
    }
}
