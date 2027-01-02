// Fused ScatteredRaw export core finish: scatter_mix + rectangular core pack.
// Evaluates scatter mixing only over the core window [x, y, out_w, out_h] and
// writes compact output directly, avoiding both full-tile mix and PACK_DENSITY.

struct Params {
    start: u32,
    src_w: u32,
    out_w: u32,
    count: u32,
    scatter_amount: f32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
    tail_weight: vec4<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> core_buf: array<f32>;
@group(0) @binding(2) var<storage, read> tail_buf: array<f32>;
@group(0) @binding(3) var<storage, read> raw_in: array<f32>;
@group(0) @binding(4) var<storage, read_write> dst: array<f32>;

fn region_pixel(i: u32, j: u32) {
    if j >= min(arrayLength(&raw_in), min(arrayLength(&core_buf), arrayLength(&tail_buf))) / 3u || i >= arrayLength(&dst) / 3u { return; }
    let src_base = j * 3u;
    let dst_base = i * 3u;
    let sa = params.scatter_amount;
    let atw = params.tail_weight.xyz;
    for (var c = 0u; c < 3u; c++) {
        let r = raw_in[src_base + c];
        let scattered = (1.0 - atw[c]) * core_buf[src_base + c] + atw[c] * tail_buf[src_base + c];
        dst[dst_base + c] = (1.0 - sa) * r + sa * scattered;
    }
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= params.count || params.out_w == 0u { return; }
    let j = params.start + (i / params.out_w) * params.src_w + (i % params.out_w);
    region_pixel(i, j);
}

@compute @workgroup_size(16, 16)
fn region_grid(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.y * params.out_w + gid.x;
    if gid.x >= params.out_w || i >= params.count { return; }
    region_pixel(i, params.start + gid.y * params.src_w + gid.x);
}
