//! Cumulative per-encoder counters. Snapshots are differenced at export boundaries.
//! Uploads occur on other workers, so their measurements travel with ExportInput.
use std::cell::Cell;

#[derive(Clone, Copy, Default, Debug)]
pub struct TileMetrics {
    pub camera_joined: u64,
    pub camera_budget: u64,
    pub camera_other: u64,
    pub deferred: u64,
    pub readback_wait_ms: f64,
    pub readback_copy_ms: f64,
}

thread_local! {
    static CURRENT: Cell<TileMetrics> = const { Cell::new(TileMetrics {
        camera_joined: 0, camera_budget: 0, camera_other: 0, deferred: 0,
        readback_wait_ms: 0., readback_copy_ms: 0.,
    }) };
}

pub fn snapshot() -> TileMetrics {
    CURRENT.with(Cell::get)
}

pub(super) fn camera_decision(joined: bool, over_budget: bool) {
    CURRENT.with(|cell| {
        let mut t = cell.get();
        if joined { t.camera_joined += 1; }
        else if over_budget { t.camera_budget += 1; }
        else { t.camera_other += 1; }
        cell.set(t);
    });
}

pub(super) fn readback(wait_ms: f64, copy_ms: f64, deferred: bool) {
    CURRENT.with(|cell| {
        let mut t = cell.get();
        t.readback_wait_ms += wait_ms;
        t.readback_copy_ms += copy_ms;
        t.deferred += u64::from(deferred);
        cell.set(t);
    });
}
