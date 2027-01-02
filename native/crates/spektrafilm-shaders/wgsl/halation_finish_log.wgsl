// Fused non-physical halation final add + optional renormalize + log10 in place.
// Replaces add_scaled_per_channel + halation_renormalize + log10_inplace with
// one DRAM pass while preserving exact per-channel IEEE 754 operations.

struct Params {
    n_pixels: u32,
    renormalize: u32,
    _pad0: u32,
    _pad1: u32,
    scale: vec4<f32>,
    inv_factor: vec4<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> acc_in: array<f32>;
@group(0) @binding(2) var<storage, read_write> raw_io: array<f32>;

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= params.n_pixels { return; }
    if idx >= min(arrayLength(&raw_io), arrayLength(&acc_in)) / 3u { return; }
    let base = idx * 3u;
    let s = params.scale.xyz;
    var r = raw_io[base] + s.x * acc_in[base];
    var g = raw_io[base + 1u] + s.y * acc_in[base + 1u];
    var b = raw_io[base + 2u] + s.z * acc_in[base + 2u];
    if params.renormalize != 0u {
        r = r * params.inv_factor.x;
        g = g * params.inv_factor.y;
        b = b * params.inv_factor.z;
    }
    let log10_inv = 1.0 / log(10.0);
    raw_io[base] = log(max(r, 1e-10)) * log10_inv;
    raw_io[base + 1u] = log(max(g, 1e-10)) * log10_inv;
    raw_io[base + 2u] = log(max(b, 1e-10)) * log10_inv;
}
