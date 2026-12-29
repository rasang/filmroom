//! Scoped per-pass reuse for export and tiled preview. No queue, map, or
//! driver allocation is performed under a TLS borrow.
use super::CensusDeviceExt;
use std::{cell::RefCell, collections::HashMap, marker::PhantomData, rc::Rc};
use wgpu::{Buffer, BufferDescriptor, BufferUsages, Device, util::BufferInitDescriptor};

struct Pass {
    device: Device,
    params: [HashMap<Vec<u8>, Buffer>; 2],
    bytes: usize,
    // Slots A, B, and up to three temporary buffers are already charged
    // for one expanded tile. Preview recycles optical scratch after its fence.
    surfaces: [Option<Buffer>; 5],
    plane_bytes: u64,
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
    let pass = Pass {
        device: device.clone(),
        params: Default::default(),
        bytes: 0,
        surfaces: Default::default(),
        plane_bytes,
    };
    Scope(ACTIVE.with(|slot| slot.replace(Some(pass))), PhantomData)
}

fn with_pass<T>(device: &Device, f: impl FnOnce(&mut Pass) -> T) -> Option<T> {
    ACTIVE.with(|slot| {
        let mut slot = slot.try_borrow_mut().ok()?;
        let pass = slot.as_mut().filter(|p| &p.device == device)?;
        Some(f(pass))
    })
}

// Callers label only immutable kernels and uniforms. Compare every byte,
// with distinct maps for usage flags. No image data belongs in these maps.
pub(super) fn constant(device: &Device, desc: &BufferInitDescriptor<'_>) -> Option<Buffer> {
    let key = desc.contents;
    if key.is_empty() || key.len() > 4096 {
        return None;
    }
    let kind = if desc.usage == BufferUsages::UNIFORM {
        0
    } else if desc.usage == BufferUsages::STORAGE && desc.label.is_some_and(|label|
        label.contains("blur_kernel") || matches!(label, "grain_layers_axis" | "grain_layers_layers" | "grain_layers_sl_params")) {
        1
    } else {
        return None;
    };
    let (hit, room) = with_pass(device, |pass| {
        (pass.params[kind].get(key).cloned(),
         pass.bytes + key.len() <= 192 * 1024 &&
         pass.params[0].len() + pass.params[1].len() < 256)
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
pub(super) enum Slot { Input, Output, Temp0, Temp1, Temp2 }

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
    next.size = next.size.max(plane);
    device.census_create_buffer(&next)
}

pub(super) fn retire(device: &Device, slot: Slot, buffer: &Buffer) {
    let old = with_pass(device, |pass| pass.surfaces[slot as usize].replace(buffer.clone()));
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
