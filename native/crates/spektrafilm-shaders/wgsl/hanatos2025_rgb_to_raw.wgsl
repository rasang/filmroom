// Hanatos2025 RGB → film raw exposure (per-pixel parallelization).
//
// For each pixel:
//   1. RGB (linear, source colorspace) → XYZ via rgb_to_xyz matrix
//   2. CAT02 adapt XYZ from source white → ref illuminant white (CAT applied as combined matrix)
//   3. b = X + Y + Z (brightness)
//   4. xy = (X/b, Y/b) clipped to [0,1]
//   5. tc = ((1-x)², y/max(1-x, eps))    (Python _tri2quad)
//   6. Lookup tc_lut[lut_x, lut_y] via Mitchell-Netravali bicubic 2D with reflected boundary
//      where (lut_x, lut_y) = (tc.y * (size-1), tc.x * (size-1))    (Python's lut[x,y] axis swap)
//   7. raw_per_channel = lookup * b
//
// All matrix work is f32 on GPU. The combined `rgb_to_lut_xyz` already bakes in CAT02 +
// source colorspace → ref-illuminant XYZ, so the shader does one matrix multiply.

struct Params {
    width: u32,
    height: u32,
    lut_size: u32,
    mono: u32,
    // Combined matrix: source-RGB → CAT-adapted XYZ (in ref-illuminant white).
    rgb_to_xyz_adapted: mat3x3<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> rgb_in: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> tc_lut: array<vec4<f32>>; // RGB0, or four consecutive mono values
@group(0) @binding(3) var<storage, read_write> raw_out: array<f32>; // [H*W*3]

// Mitchell-Netravali B=C=1/3 branchless polynomials (partition of unity on [0,1]).
fn mitchell_inner(u: f32) -> f32 {
    // ((7/6)*u - 2)*u^2 + 8/9
    return ((7.0 / 6.0) * u - 2.0) * (u * u) + (8.0 / 9.0);
}

fn mitchell_outer(u: f32) -> f32 {
    // (((-7/18)*u + 2)*u - 10/3)*u + 16/9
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

fn hanatos(pixel_idx: u32) -> vec3<f32> {
    if pixel_idx >= arrayLength(&rgb_in) / 3u { return vec3<f32>(0.0); }
    let base = pixel_idx * 3u;
    let rgb = vec3<f32>(rgb_in[base], rgb_in[base + 1u], rgb_in[base + 2u]);

    // RGB → CAT-adapted XYZ via the combined matrix (CAT02 + colorspace).
    let xyz = params.rgb_to_xyz_adapted * rgb;
    let b = xyz.x + xyz.y + xyz.z;

    if b <= 1e-10 {
        return vec3<f32>(0.0);
    }

    // xy chromaticity + tc transform (Python _tri2quad). No xy clip
    // (upstream 0.3.4 removed it — the input gamut compression baked into
    // the tc_lut handles OOG chromaticities); the tc clamps below keep the
    // LUT lookup coordinates in-bounds.
    let xc = xyz.x / b;
    let yc = xyz.y / b;
    let omx = max(1.0 - xc, 1e-10);
    let tx = clamp((1.0 - xc) * (1.0 - xc), 0.0, 1.0);
    let ty = clamp(yc / omx, 0.0, 1.0);

    // Swap axes to match Python's lut[x, y] indexing (Python x → our y in storage order).
    let scale = f32(params.lut_size - 1u);
    let lut_x = ty * scale;
    let lut_y = tx * scale;

    let lookup = sample_lut_bicubic(lut_x, lut_y);

    return lookup * b;
}

fn store_raw(pixel: u32, value: vec3<f32>) {
    if pixel >= arrayLength(&raw_out) / 3u { return; }
    let base = pixel * 3u;
    raw_out[base] = value.x;
    raw_out[base + 1u] = value.y;
    raw_out[base + 2u] = value.z;
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    if gid.x >= params.width * params.height { return; }
    store_raw(gid.x, hanatos(gid.x));
}

// Compact f32 area means only. Exact f64 and boosted boxes still use the
// original row-major host fold. Uniform is [out_w, out_h, factor, reserved].
@group(0) @binding(4) var<uniform> area: vec4<u32>;

@compute @workgroup_size(8, 8)
fn area_mean(@builtin(global_invocation_id) gid: vec3<u32>) {
    if gid.x >= area.x || gid.y >= area.y { return; }
    let x0 = gid.x * area.z;
    let y0 = gid.y * area.z;
    let x1 = min(x0 + area.z, params.width);
    let y1 = min(y0 + area.z, params.height);
    var sum = vec3<f32>(0.0);
    var count = 0.0;
    for (var y = y0; y < y1; y++) {
        for (var x = x0; x < x1; x++) {
            sum += hanatos(y * params.width + x);
            count += 1.0;
        }
    }
    store_raw(gid.y * area.x + gid.x, sum * (1.0 / max(count, 1.0)));
}

// This entry uses the camera field in place of the unrelated area_mean
// uniform. Its interpolation order matches diffusion_mix_scattered.
struct FieldParams {
    band_w: u32, band_h: u32, small_w: u32, small_h: u32,
    crop_h: u32, band_y0: u32, p_s: f32, inv_d: f32,
    band_x0: u32, crop_x: u32, crop_y: u32, crop_w: u32,
    sample_rect: vec4<u32>, // inclusive footprint verified for this tile
}
@group(0) @binding(4) var<uniform> field: FieldParams;
@group(0) @binding(5) var<storage, read> scattered: array<f32>;

fn field_rgb(x: u32, y: u32) -> vec3<f32> {
    let pixel = (y - field.crop_y) * field.crop_w + (x - field.crop_x);
    if pixel >= arrayLength(&scattered) / 3u { return vec3<f32>(0.0); }
    let i = pixel * 3u;
    return vec3<f32>(scattered[i], scattered[i + 1u], scattered[i + 2u]);
}

@compute @workgroup_size(16, 16)
fn field_mix(@builtin(global_invocation_id) gid: vec3<u32>) {
    let x = gid.x;
    let y = gid.y;
    if x >= params.width || y >= params.height { return; }
    let idx = y * params.width + x;
    // An FMA may round the first sample just below the integer CPU crop
    // origin. Clamp coordinates before flooring AND before computing weights.
    if field.crop_w == 0u || field.crop_x >= field.small_w || field.crop_y >= field.small_h { return; }
    if field.crop_h == 0u || field.crop_h > arrayLength(&scattered) / 3u / field.crop_w { return; }
    let last_x = field.sample_rect.z;
    let last_y = field.sample_rect.w;
    if any(field.sample_rect.xy < vec2<u32>(field.crop_x, field.crop_y)) || any(field.sample_rect.xy > field.sample_rect.zw) { return; }
    if last_x >= field.small_w || last_y >= field.small_h ||
        last_x - field.crop_x >= field.crop_w || last_y - field.crop_y >= field.crop_h { return; }
    let fx = clamp((f32(field.band_x0 + x) + 0.5) * field.inv_d - 0.5, f32(field.sample_rect.x), f32(last_x));
    let fy = clamp((f32(field.band_y0 + y) + 0.5) * field.inv_d - 0.5, f32(field.sample_rect.y), f32(last_y));
    let x0 = u32(floor(fx));
    let y0 = u32(floor(fy));
    let x1 = min(x0 + 1u, last_x);
    let y1 = min(y0 + 1u, last_y);
    let wx = fx - floor(fx);
    let wy = fy - floor(fy);
    let top = field_rgb(x0, y0) * (1.0 - wx) + field_rgb(x1, y0) * wx;
    let bot = field_rgb(x0, y1) * (1.0 - wx) + field_rgb(x1, y1) * wx;
    let s = top * (1.0 - wy) + bot * wy;
    store_raw(idx, (1.0 - field.p_s) * hanatos(idx) + field.p_s * s);
}
