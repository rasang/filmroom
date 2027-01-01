//! Scoped per-pass reuse for export and tiled preview. No queue, map, or
//! driver allocation is performed under a TLS borrow.
use super::CensusDeviceExt;
use std::{cell::RefCell, collections::HashMap, marker::PhantomData, rc::Rc};
use wgpu::{Buffer, BufferDescriptor, BufferUsages, Device, util::BufferInitDescriptor};

pub(super) struct Pass {
    device: Device,
    params: [HashMap<Vec<u8>, Buffer>; 2],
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
        !self.constants_only && !self.resident_axis && self.device == *device && self.plane_bytes == 0 && limit > 0
            && self.surfaces.iter().flatten().all(|b| b.size() <= limit)
    }

    pub(super) fn bytes(&self) -> u64 {
        self.bytes as u64 + self.surfaces.iter().flatten().map(Buffer::size).sum::<u64>()
    }
}

impl Scope {
    pub(super) fn resume(&mut self, device: &Device, limit: u64, previous: Pass) {
        if previous.fits(device, limit) {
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

pub(super) fn preview_constants_active(device: &Device) -> bool {
    with_pass(device, |pass| pass.resident_axis).unwrap_or(false)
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
         pass.params[0].len() + pass.params[1].len() < 512)
    })?;
    if hit.is_some() || !room {
        return hit;
    }
    let b = device.census_create_buffer_init(desc);
    with_pass(device, |pass| {
        pass.bytes += key.len();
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
        pass.surfaces[slot as usize].replace(buffer.clone())
    });
    drop(old);
}

/// A small edge tile may use the unbatched path, with separate live effect
/// owners. Retire the prior batched tile's temporary planes before it starts.
pub(super) fn discard_temps(device: &Device) {
    let retired = with_pass(device, |pass| {
        [Slot::Temp0, Slot::Temp1, Slot::Temp2].map(|slot| pass.surfaces[slot as usize].take())
    });
    drop(retired);
}

/// Release all parked scratch planes in the current scope while preserving
/// immutable cached constants (kernels and uniforms).
pub(super) fn discard_surfaces(device: &Device) {
    let retired = with_pass(device, |pass| std::mem::take(&mut pass.surfaces));
    drop(retired);
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::WgpuBackend;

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
