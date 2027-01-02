// Fused FilmLog export core finish: optional non-physical halation final add +
// optional renormalize + log10 + rectangular core pack into compact output.
// Reads only core pixels [x, y, out_w, out_h], skipping halo pixels completely.

struct Params {
    start: u32,
    src_w: u32,
    out_w: u32,
    count: u32,
    has_acc: u32,
    renormalize: u32,
    _pad0: u32,
    _pad1: u32,
    scale: vec4<f32>,
    inv_factor: vec4<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> raw_in: array<f32>;
@group(0) @binding(2) var<storage, read> acc_in: array<f32>;
@group(0) @binding(3) var<storage, read_write> dst: array<f32>;

fn region_pixel(i: u32, j: u32) {
    if j >= min(arrayLength(&raw_in), arrayLength(&acc_in)) / 3u || i >= arrayLength(&dst) / 3u { return; }
    let src_base = j * 3u;
    var r = raw_in[src_base];
    var g = raw_in[src_base + 1u];
    var b = raw_in[src_base + 2u];
    if params.has_acc != 0u {
        let s = params.scale.xyz;
        r = r + s.x * acc_in[src_base];
        g = g + s.y * acc_in[src_base + 1u];
        b = b + s.z * acc_in[src_base + 2u];
        if params.renormalize != 0u {
            r = r * params.inv_factor.x;
            g = g * params.inv_factor.y;
            b = b * params.inv_factor.z;
        }
    }
    let log10_inv = 1.0 / log(10.0);
    let dst_base = i * 3u;
    dst[dst_base] = log(max(r, 1e-10)) * log10_inv;
    dst[dst_base + 1u] = log(max(g, 1e-10)) * log10_inv;
    dst[dst_base + 2u] = log(max(b, 1e-10)) * log10_inv;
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
