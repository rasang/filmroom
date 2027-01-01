//! Scoped per-pass reuse for export and tiled preview. No queue, map, or
//! driver allocation is performed under a TLS borrow.
use super::CensusDeviceExt;
use std::{cell::RefCell, collections::HashMap, marker::PhantomData, rc::Rc};
use wgpu::{Buffer, BufferDescriptor, BufferUsages, Device, util::BufferInitDescriptor};

pub(super) struct Pass {
    device: Device,
    params: [HashMap<Vec<u8>, Buffer>; 2],
    uniforms: HashMap<(&'static str, u8), VaryingUniform>,
    uniform_runs: HashMap<&'static str, u8>,
    active_uniforms: bool,
    bindings: BindGroupCache,
    bytes: usize,
    // Slots A, B, and up to three temporary buffers are already charged
    // for one expanded tile. Preview recycles optical scratch after its fence.
    // Slot 5 holds the 4-byte completion map, charged to the uniform
    // allowance. It can only be retired unmapped after the final fence.
    surfaces: [Option<Buffer>; 9],
    plane_bytes: u64,
    constants_only: bool,
    resident_axis: bool,
}

thread_local! {
    static ACTIVE: RefCell<Option<Pass>> = const { RefCell::new(None) };
}

pub(super) struct Scope(Option<Pass>, PhantomData<Rc<()>>);
impl Drop for Scope {
    fn drop(&mut self) {
        let retired = ACTIVE.with(|slot| slot.replace(self.0.take()));
        drop(retired);
    }
}

pub(super) fn begin(device: &Device, plane_bytes: u64) -> Scope {
    begin_inner(device, plane_bytes, false, false)
}

pub(super) fn constants(device: &Device) -> Scope {
    begin_inner(device, 0, true, true)
}

pub(super) fn physical(device: &Device) -> Scope {
    begin_inner(device, 0, false, true)
}

fn begin_inner(device: &Device, plane_bytes: u64, constants_only: bool, resident_axis: bool) -> Scope {
    let pass = Pass {
        device: device.clone(),
        params: Default::default(),
        uniforms: Default::default(),
        uniform_runs: Default::default(),
        active_uniforms: false,
        bindings: Default::default(),
        bytes: 0,
        surfaces: Default::default(),
        plane_bytes,
        constants_only,
        resident_axis,
    };
    Scope(ACTIVE.with(|slot| slot.replace(Some(pass))), PhantomData)
}

// Only the completed storage may travel between serial original-region calls.
// The guard and any enclosing TLS owner stay on the invoking thread. Never
// move a mapped input, in-flight work, or a larger allocation into a new plan.
impl Pass {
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
            + self.params[0].len() + self.params[1].len() + self.uniforms.len()
    }

    // A cancelled acquire can strand cached handles outside every slot.
    // Re-index *all* surviving owners after resetting descriptors. Otherwise
    // the next cancellation could be hidden by an unindexed constant.
    fn reset_bindings(&mut self) -> BindGroupCache {
        let old = std::mem::take(&mut self.bindings);
        for buffer in self.params.iter().flat_map(|m| m.values())
            .chain(self.uniforms.values().map(|u| &u.buffer))
            .chain(self.surfaces.iter().flatten())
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

pub(super) fn is_sized(device: &Device) -> bool {
    with_pass(device, |pass| pass.plane_bytes != 0).unwrap_or(false)
}

pub(super) fn preview_constants_active(device: &Device) -> bool {
    with_pass(device, |pass| pass.resident_axis).unwrap_or(false)
}

// wgpu handles implement Eq and Hash by resource identity. Intern only
// buffers which the pass already owns. A one-shot upload, per-call scratch,
// or device-global LUT must never become pinned by the descriptor cache.
// Non-whole bindings and non-sequential indices use the normal device path.
#[derive(Default)]
struct BindGroupCache {
    ids: HashMap<Buffer, u32>,
    next_id: u32,
    groups: HashMap<BindingKey, wgpu::BindGroup>,
}

#[derive(Hash, PartialEq, Eq)]
struct BindingKey {
    layout: wgpu::BindGroupLayout,
    buffers: [u32; 8],
}

impl BindGroupCache {
    fn track(&mut self, buffer: &Buffer) {
        if self.ids.contains_key(buffer) { return; }
        let Some(id) = self.next_id.checked_add(1) else { return; };
        self.next_id = id;
        self.ids.insert(buffer.clone(), id);
    }

    fn key(&self, desc: &wgpu::BindGroupDescriptor<'_>) -> Option<BindingKey> {
        let mut buffers = [0; 8];
        if desc.entries.is_empty() || desc.entries.len() > buffers.len() { return None; }
        for (i, entry) in desc.entries.iter().enumerate() {
            let wgpu::BindingResource::Buffer(b) = &entry.resource else { return None; };
            if entry.binding != i as u32 || b.offset != 0 || b.size.is_some() { return None; }
            buffers[i] = *self.ids.get(b.buffer)?;
        }
        Some(BindingKey { layout: desc.layout.clone(), buffers })
    }
}

fn forget(device: &Device, buffer: &Buffer) {
    // Release the driver handles after the TLS borrow ends. Slot replacement
    // is uncommon; evict only descriptors which reference the old allocation.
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

pub(super) fn bind_group(device: &Device, desc: &wgpu::BindGroupDescriptor<'_>) -> wgpu::BindGroup {
    let cached = with_pass(device, |pass| {
        let cache = &pass.bindings;
        let key = cache.key(desc)?;
        Some((cache.groups.get(&key).cloned(), key))
    }).flatten();
    let Some((hit, key)) = cached else { return device.create_bind_group(desc); };
    if let Some(group) = hit { return group; }
    let group = device.create_bind_group(desc);
    with_pass(device, |pass| {
        if pass.bindings.groups.len() < 128 {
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
        !pass.constants_only && !std::mem::replace(&mut pass.active_uniforms, true)
    }).unwrap_or(false);
    UniformRun(owner.then_some(device))
}

impl UniformRun<'_> {
    pub(super) fn complete(self) {
        if let Some(device) = self.0 {
            with_pass(device, |pass| {
                for entry in pass.uniforms.values_mut() { entry.busy = false; }
                pass.uniform_runs.clear();
            });
        }
    }
}

impl Drop for UniformRun<'_> {
    fn drop(&mut self) {
        if let Some(device) = self.0 {
            with_pass(device, |pass| pass.active_uniforms = false);
        }
    }
}

/// A parameter buffer is single-use until the final map proves completion.
/// Axis and resampling jobs each receive a distinct slot in dispatch order.
/// Keep unusual long chains on the existing immutable fallback.
pub(super) fn varying_uniform(device: &Device, queue: &wgpu::Queue, role: &'static str, data: &[u8]) -> Option<Buffer> {
    if data.is_empty() || data.len() > 1024 || data.len() % 4 != 0 { return None; }
    let (key, old) = with_pass(device, |pass| {
        if !pass.active_uniforms { return None; }
        let index = if matches!(role, "preview_axis_params" | "optical_resampling_params") {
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
        if changed { queue.write_buffer(&buffer, 0, data); }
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
        (pass.surfaces[slot as usize].take(), pass.plane_bytes)
    });
    let Some((old, plane)) = reservation else {
        return device.census_create_buffer(desc);
    };
    if let Some(buffer) = old {
        if buffer.usage() == desc.usage && buffer.size() >= desc.size {
            return buffer;
        }
        forget(device, &buffer);
        drop(buffer);
    }
    let mut next = desc.clone();
    if !matches!(slot, Slot::Completion | Slot::Aux0 | Slot::Aux1 | Slot::Aux2) {
        next.size = next.size.max(plane);
    }
    device.census_create_buffer(&next)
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
    fn scoped_groups_require_live_handles_and_reject_partial_views() {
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
        let make = |buf: &Buffer, size| bind_group(device, &wgpu::BindGroupDescriptor {
            label: None, layout: &layout,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::Buffer(
                wgpu::BufferBinding {buffer: buf, offset: 0, size}) }],
        });
        let group = make(&first, None);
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
