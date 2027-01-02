// Fused Hanatos2025 RGB → raw exposure + workgroup maximum reduction.
// Eliminates the full-strip intermediate `raw` DRAM write+read during the
// CineStill highlight-headroom prepass while preserving bit-exact f32 math
// and the exact unsigned-u32 max / NaN-Inf poison contract of preview_front_max.wgsl.

struct Params {
    width: u32,
    height: u32,
    lut_size: u32,
    mono: u32,
    rgb_to_xyz_adapted: mat3x3<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> rgb_in: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> tc_lut: array<vec4<f32>>; // RGB0, or four consecutive mono values
@group(0) @binding(3) var<storage, read_write> dst: array<f32>;     // [ceil(H*W / 2048)]

var<workgroup> scratch: array<u32, 256>;

fn mitchell_inner(u: f32) -> f32 {
    return ((7.0 / 6.0) * u - 2.0) * (u * u) + (8.0 / 9.0);
}

fn mitchell_outer(u: f32) -> f32 {
    return (((-7.0 / 18.0) * u + 2.0) * u - (10.0 / 3.0)) * u + (16.0 / 9.0);
}

fn sample_row_rgb(y: u32, x0: u32, x1: u32, x2: u32, x3: u32, wx: vec4<f32>) -> vec3<f32> {
    let r = y * params.lut_size;
    let i0 = r + x0;
    let i1 = r + x1;
    let i2 = r + x2;
    let i3 = r + x3;
    return wx.x * tc_lut[i0].xyz
         + wx.y * tc_lut[i1].xyz
         + wx.z * tc_lut[i2].xyz
         + wx.w * tc_lut[i3].xyz;
}

fn mono_at(i: u32) -> f32 {
    return tc_lut[i >> 2u][i & 3u];
}

fn sample_row_mono(y: u32, x0: u32, x1: u32, x2: u32, x3: u32, wx: vec4<f32>) -> f32 {
    let r = y * params.lut_size;
    return wx.x * mono_at(r + x0)
         + wx.y * mono_at(r + x1)
         + wx.z * mono_at(r + x2)
         + wx.w * mono_at(r + x3);
}

fn sample_lut_bicubic(lut_x: f32, lut_y: f32) -> vec3<f32> {
    let n = params.lut_size;
    // One vec4 per color node, or four mono nodes per vec4. Bound
    // n before n*n, including the three words used to round up.
    if n == 0u || n > 65535u { return vec3<f32>(0.0); }
    let words = select(n * n, (n * n + 3u) / 4u, params.mono != 0u);
    if words > arrayLength(&tc_lut) { return vec3<f32>(0.0); }
    let size_i = i32(n);
    if size_i < 2 {
        if params.mono != 0u {
            let v = tc_lut[0].x;
            return vec3<f32>(v, v, v);
        }
        return tc_lut[0].xyz;
    }
    let max_xy = f32(size_i - 1);
    let xf = select(0.0, min(lut_x, max_xy), lut_x > 0.0);
    let yf = select(0.0, min(lut_y, max_xy), lut_y > 0.0);
    let xi = clamp(i32(floor(xf)), 0, size_i - 2);
    let yi = clamp(i32(floor(yf)), 0, size_i - 2);
    let fx = xf - f32(xi);
    let fy = yf - f32(yi);

    let wx = vec4<f32>(
        mitchell_outer(fx + 1.0),
        mitchell_inner(fx),
        mitchell_inner(1.0 - fx),
        mitchell_outer(2.0 - fx),
    );
    let wy = vec4<f32>(
        mitchell_outer(fy + 1.0),
        mitchell_inner(fy),
        mitchell_inner(1.0 - fy),
        mitchell_outer(2.0 - fy),
    );

    let x0 = u32(abs(xi - 1i));
    let x1 = u32(xi);
    let x2 = u32(xi + 1i);
    let x3 = u32(select(xi + 2i, size_i - 2i, xi + 2i >= size_i));
    let y0 = u32(abs(yi - 1i));
    let y1 = u32(yi);
    let y2 = u32(yi + 1i);
    let y3 = u32(select(yi + 2i, size_i - 2i, yi + 2i >= size_i));

    if params.mono != 0u {
        let v = wy.x * sample_row_mono(y0, x0, x1, x2, x3, wx)
              + wy.y * sample_row_mono(y1, x0, x1, x2, x3, wx)
              + wy.z * sample_row_mono(y2, x0, x1, x2, x3, wx)
              + wy.w * sample_row_mono(y3, x0, x1, x2, x3, wx);
        return vec3<f32>(v, v, v);
    }
    return wy.x * sample_row_rgb(y0, x0, x1, x2, x3, wx)
         + wy.y * sample_row_rgb(y1, x0, x1, x2, x3, wx)
         + wy.z * sample_row_rgb(y2, x0, x1, x2, x3, wx)
         + wy.w * sample_row_rgb(y3, x0, x1, x2, x3, wx);
}

fn fold_sample(acc: u32, x: f32) -> u32 {
    let bits = bitcast<u32>(x);
    let nonnegative = select(bits, 0u, bits >= 0x80000000u);
    let invalid = (bits & 0x7f800000u) == 0x7f800000u;
    return max(acc, select(nonnegative, 0x7f800000u, invalid));
}

@compute @workgroup_size(256)
fn main(@builtin(workgroup_id) block: vec3<u32>, @builtin(local_invocation_index) lane: u32) {
    let total_pixels = params.width * params.height;
    let block_start = block.x * 2048u;
    let block_end = min(block_start + 2048u, total_pixels);
    let scale = f32(params.lut_size - 1u);
    var value = 0u;

    for (var pixel_idx = block_start + lane; pixel_idx < block_end; pixel_idx += 256u) {
        if pixel_idx >= arrayLength(&rgb_in) / 3u { break; }
        let base = pixel_idx * 3u;
        let rgb = vec3<f32>(rgb_in[base], rgb_in[base + 1u], rgb_in[base + 2u]);
        let xyz = params.rgb_to_xyz_adapted * rgb;
        let b = xyz.x + xyz.y + xyz.z;
        let b_bits = bitcast<u32>(b);
        if (b_bits & 0x7f800000u) == 0x7f800000u && b_bits != 0xff800000u {
            value = 0x7f800000u;
        } else if b > 1e-10 {
            let xc = xyz.x / b;
            let yc = xyz.y / b;
            let omx = max(1.0 - xc, 1e-10);
            let tx = clamp((1.0 - xc) * (1.0 - xc), 0.0, 1.0);
            let ty = clamp(yc / omx, 0.0, 1.0);
            let lookup = sample_lut_bicubic(ty * scale, tx * scale);
            value = fold_sample(value, lookup.x * b);
            value = fold_sample(value, lookup.y * b);
            value = fold_sample(value, lookup.z * b);
        }
    }

    scratch[lane] = value;
    workgroupBarrier();
    for (var half_count = 128u; half_count > 0u; half_count = half_count / 2u) {
        if lane < half_count {
            scratch[lane] = max(scratch[lane], scratch[lane + half_count]);
        }
        workgroupBarrier();
    }
    if block.x >= arrayLength(&dst) { return; }
    if lane == 0u {
        dst[block.x] = select(bitcast<f32>(scratch[0]), -1.0, scratch[0] == 0x7f800000u);
    }
}
