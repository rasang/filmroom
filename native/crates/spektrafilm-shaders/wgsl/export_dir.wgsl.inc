// Paired with density_curve_interp.wgsl. Only points in the retained
// rectangle are needed for grain, the density tap and the subsequent scan.
// Preserve the original pitch until after the density tap.
struct DirRegion {
    start: u32,
    width: u32,
    count: u32,
    weight: f32,
    packed: u32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
}

@group(0) @binding(5) var<storage, read> core_blur: array<f32>;
@group(0) @binding(6) var<storage, read> tail_blur: array<f32>;
@group(0) @binding(7) var<uniform> region: DirRegion;

fn develop_channel(index: u32, channel: u32) -> f32 {
    let core = (1.0 - region.weight) * core_blur[index];
    let correction = core + region.weight * tail_blur[index];
    return interp_channel(log_raw[index] - correction, params.gamma_inv[channel], channel);
}

fn region_pixel(i: u32, j: u32) {
    if j >= min(arrayLength(&log_raw), min(arrayLength(&core_blur), arrayLength(&tail_blur))) / 3u || select(j, i, region.packed != 0u) >= arrayLength(&output) / 3u { return; }
    let base = j * 3u;
    let dst = select(base, 3u * i, region.packed != 0u);
    output[dst] = develop_channel(base, 0u);
    output[dst + 1u] = develop_channel(base + 1u, 1u);
    output[dst + 2u] = develop_channel(base + 2u, 2u);
}

@compute @workgroup_size(256)
fn finish_dir(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= region.count || region.width == 0u { return; }
    let j = region.start + (i / region.width) * params.width + (i % region.width);
    region_pixel(i, j);
}

@compute @workgroup_size(16, 16)
fn region_grid(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.y * region.width + gid.x;
    if gid.x >= region.width || i >= region.count { return; }
    region_pixel(i, region.start + gid.y * params.width + gid.x);
}
