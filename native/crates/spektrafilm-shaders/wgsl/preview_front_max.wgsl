// Reduce 2048 contiguous exposure samples to one scalar. Unsigned integer
// order is exact for nonnegative f32. Keep NaN/Inf as a poison value until
// emitting a negative finite sentinel, including the clipped final block.
struct Params {
    width: u32, height: u32, _a: u32, _b: u32,
    _c: u32, _d: u32, _e: u32, _f: u32,
}
@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read_write> dst: array<f32>;
var<workgroup> scratch: array<u32, 256>;

@compute @workgroup_size(256)
fn main(@builtin(workgroup_id) block: vec3<u32>, @builtin(local_invocation_index) lane: u32) {
    let len = p.width * p.height * 3u;
    let start = block.x * 2048u + lane;
    var value = 0u;
    for (var i = start; i < min(start + 2048u, len); i += 256u) {
        let bits = bitcast<u32>(src[i]);
        let nonnegative = select(bits, 0u, bits >= 0x80000000u);
        let invalid = (bits & 0x7f800000u) == 0x7f800000u;
        value = max(value, select(nonnegative, 0x7f800000u, invalid));
    }
    scratch[lane] = value;
    workgroupBarrier();
    for (var half_count = 128u; half_count > 0u; half_count = half_count / 2u) {
        if lane < half_count { scratch[lane] = max(scratch[lane], scratch[lane + half_count]); }
        workgroupBarrier();
    }
    if lane == 0u {
        dst[block.x] = select(bitcast<f32>(scratch[0]), -1.0, scratch[0] == 0x7f800000u);
    }
}
