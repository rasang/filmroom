// Scatter has already consumed its halo. Return only complete, globally
// aligned cells, using the same row-major f32 order as the physical renderer.
// Assign every halo sample to one boundary cell for validation.
struct Params {
    in_w: u32, in_h: u32, out_w: u32, out_h: u32,
    left: u32, top: u32, width: u32, height: u32,
}

@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read_write> dst: array<f32>;

fn pixel_nonfinite(x: u32, y: u32) -> bool {
    let i = (y * p.in_w + x) * 3u;
    let exponent = vec3<u32>(0x7f800000u);
    let rgb = vec3<f32>(src[i], src[i + 1u], src[i + 2u]);
    return any((bitcast<vec3<u32>>(rgb) & exponent) == exponent);
}

@compute @workgroup_size(16, 16)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    if gid.x >= p.out_w || gid.y >= p.out_h { return; }
    let cx = p.left + 4u * gid.x;
    let cy = p.top + 4u * gid.y;
    let right = min(cx + 4u, p.left + p.width);
    let bottom = min(cy + 4u, p.top + p.height);
    let tid = gid.y * p.out_w + gid.x;
    let n_threads = p.out_w * p.out_h;
    let o = tid * 3u;
    let exponent = vec3<u32>(0x7f800000u);
    var sum = vec3<f32>(0.0);
    var invalid = false;
    for (var y = cy; y < bottom; y++) {
        for (var x = cx; x < right; x++) {
            let i = (y * p.in_w + x) * 3u;
            let rgb = vec3<f32>(src[i], src[i + 1u], src[i + 2u]);
            invalid = invalid || any((bitcast<vec3<u32>>(rgb) & exponent) == exponent);
            sum += rgb;
        }
    }
    // Validate every halo pixel in uniform, coalesced strided strips across all
    // output threads (avoids 361x corner-thread divergence while checking 100% of halo).
    let top_n = p.top * p.in_w;
    for (var k = tid; k < top_n; k += n_threads) {
        if pixel_nonfinite(k % p.in_w, k / p.in_w) { invalid = true; }
    }
    let bot_y = p.top + p.height;
    let bot_n = (p.in_h - bot_y) * p.in_w;
    for (var k = tid; k < bot_n; k += n_threads) {
        if pixel_nonfinite(k % p.in_w, bot_y + k / p.in_w) { invalid = true; }
    }
    let left_n = p.height * p.left;
    for (var k = tid; k < left_n; k += n_threads) {
        if pixel_nonfinite(k % p.left, p.top + k / p.left) { invalid = true; }
    }
    let right_x = p.left + p.width;
    let right_w = p.in_w - right_x;
    let right_n = p.height * right_w;
    for (var k = tid; k < right_n; k += n_threads) {
        if pixel_nonfinite(right_x + k % right_w, p.top + k / right_w) { invalid = true; }
    }
    let count = (right - cx) * (bottom - cy);
    // WGSL division can vary by several ulps. Match the Rust renderer's
    // rounded f32 reciprocal for each possible partial 4x4 cell.
    var inv = 0.0625;
    switch count {
        case 1u: { inv = 1.0; }
        case 2u: { inv = 0.5; }
        case 3u: { inv = bitcast<f32>(0x3eaaaaabu); }
        case 4u: { inv = 0.25; }
        case 6u: { inv = bitcast<f32>(0x3e2aaaabu); }
        case 8u: { inv = 0.125; }
        case 9u: { inv = bitcast<f32>(0x3de38e39u); }
        case 12u: { inv = bitcast<f32>(0x3daaaaabu); }
        default: {}
    }
    let value = sum * inv;
    dst[o] = select(value.x, bitcast<f32>(0x7f7fffffu), invalid);
    dst[o + 1u] = value.y;
    dst[o + 2u] = value.z;
}
