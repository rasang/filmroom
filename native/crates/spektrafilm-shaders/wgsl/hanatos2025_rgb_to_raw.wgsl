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
@group(0) @binding(2) var<storage, read> tc_lut: array<f32>;        // [size*size*3] or [size*size] when mono != 0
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
    let i0 = (r + x0) * 3u;
    let i1 = (r + x1) * 3u;
    let i2 = (r + x2) * 3u;
    let i3 = (r + x3) * 3u;
    return wx.x * vec3<f32>(tc_lut[i0], tc_lut[i0 + 1u], tc_lut[i0 + 2u])
         + wx.y * vec3<f32>(tc_lut[i1], tc_lut[i1 + 1u], tc_lut[i1 + 2u])
         + wx.z * vec3<f32>(tc_lut[i2], tc_lut[i2 + 1u], tc_lut[i2 + 2u])
         + wx.w * vec3<f32>(tc_lut[i3], tc_lut[i3 + 1u], tc_lut[i3 + 2u]);
}

fn sample_row_mono(y: u32, x0: u32, x1: u32, x2: u32, x3: u32, wx: vec4<f32>) -> f32 {
    let r = y * params.lut_size;
    return wx.x * tc_lut[r + x0]
         + wx.y * tc_lut[r + x1]
         + wx.z * tc_lut[r + x2]
         + wx.w * tc_lut[r + x3];
}

fn sample_lut_bicubic(lut_x: f32, lut_y: f32) -> vec3<f32> {
    let size_i = i32(params.lut_size);
    if size_i < 2 {
        if params.mono != 0u {
            let v = tc_lut[0];
            return vec3<f32>(v, v, v);
        }
        return vec3<f32>(tc_lut[0], tc_lut[1], tc_lut[2]);
    }
    let max_xy = f32(size_i - 1);
    let xf = clamp(lut_x, 0.0, max_xy);
    let yf = clamp(lut_y, 0.0, max_xy);
    var xi = i32(floor(xf));
    var yi = i32(floor(yf));
    if xi >= size_i - 1 { xi = size_i - 2; }
    if yi >= size_i - 1 { yi = size_i - 2; }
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

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let pixel_idx = gid.x;
    let total_pixels = params.width * params.height;
    if pixel_idx >= total_pixels {
        return;
    }

    let base = pixel_idx * 3u;
    let rgb = vec3<f32>(rgb_in[base], rgb_in[base + 1u], rgb_in[base + 2u]);

    // RGB → CAT-adapted XYZ via the combined matrix (CAT02 + colorspace).
    let xyz = params.rgb_to_xyz_adapted * rgb;
    let b = xyz.x + xyz.y + xyz.z;

    if b <= 1e-10 {
        raw_out[base] = 0.0;
        raw_out[base + 1u] = 0.0;
        raw_out[base + 2u] = 0.0;
        return;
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

    raw_out[base] = lookup.x * b;
    raw_out[base + 1u] = lookup.y * b;
    raw_out[base + 2u] = lookup.z * b;
}
