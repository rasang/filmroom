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
    _pad: u32,
    // Combined matrix: source-RGB → CAT-adapted XYZ (in ref-illuminant white).
    rgb_to_xyz_adapted: mat3x3<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> rgb_in: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> tc_lut: array<f32>;        // [size*size*3]
@group(0) @binding(3) var<storage, read_write> raw_out: array<f32>; // [H*W*3]

// Mitchell-Netravali B=C=1/3 weight (Python `fast_interp_lut._cubic_kernel`).
fn mitchell(t: f32) -> f32 {
    let at = abs(t);
    let b = 1.0 / 3.0;
    let c = 1.0 / 3.0;
    if at < 1.0 {
        let t2 = at * at;
        let t3 = t2 * at;
        return ((12.0 - 9.0 * b - 6.0 * c) * t3
            + (-18.0 + 12.0 * b + 6.0 * c) * t2
            + (6.0 - 2.0 * b)) / 6.0;
    } else if at < 2.0 {
        let t2 = at * at;
        let t3 = t2 * at;
        return ((-b - 6.0 * c) * t3
            + (6.0 * b + 30.0 * c) * t2
            + (-12.0 * b - 48.0 * c) * at
            + (8.0 * b + 24.0 * c)) / 6.0;
    } else {
        return 0.0;
    }
}

// Reflected index for bicubic boundary handling.
fn add_tap(x: u32, y: u32, w: f32, sum: ptr<function,vec3<f32>>, weight: ptr<function,f32>) {
    let index = (y * params.lut_size + x) * 3u;
    *weight += w;
    *sum += w * vec3<f32>(tc_lut[index], tc_lut[index + 1u], tc_lut[index + 2u]);
}

fn sample_lut_bicubic(lut_x: f32, lut_y: f32) -> vec3<f32> {
    let size_i = i32(params.lut_size);
    if size_i < 2 { return vec3<f32>(tc_lut[0], tc_lut[1], tc_lut[2]); }
    let max_xy = f32(size_i - 1);
    let xf = clamp(lut_x, 0.0, max_xy);
    let yf = clamp(lut_y, 0.0, max_xy);
    var xi = i32(floor(xf));
    var yi = i32(floor(yf));
    if xi >= size_i - 1 { xi = size_i - 2; }
    if yi >= size_i - 1 { yi = size_i - 2; }
    let fx = xf - f32(xi);
    let fy = yf - f32(yi);

    let wx0 = mitchell(fx + 1.0);
    let wx1 = mitchell(fx);
    let wx2 = mitchell(fx - 1.0);
    let wx3 = mitchell(fx - 2.0);
    let wy0 = mitchell(fy + 1.0);
    let wy1 = mitchell(fy);
    let wy2 = mitchell(fy - 1.0);
    let wy3 = mitchell(fy - 2.0);

    var sum = vec3<f32>(0.0, 0.0, 0.0);
    var weight_sum = 0.0;

    // The same four reflected columns and rows are used by every tap.
    // Keep the 16 additions in their original order, without variable
    // vector indexing and a signed remainder for each sample.
    let x0 = u32(abs(xi - 1i));
    let x1 = u32(xi);
    let x2 = u32(xi + 1i);
    let x3 = u32(select(xi + 2i, size_i - 2i, xi + 2i >= size_i));
    let y0 = u32(abs(yi - 1i));
    let y1 = u32(yi);
    let y2 = u32(yi + 1i);
    let y3 = u32(select(yi + 2i, size_i - 2i, yi + 2i >= size_i));
    add_tap(x0, y0, wx0 * wy0, &sum, &weight_sum);
    add_tap(x1, y0, wx1 * wy0, &sum, &weight_sum);
    add_tap(x2, y0, wx2 * wy0, &sum, &weight_sum);
    add_tap(x3, y0, wx3 * wy0, &sum, &weight_sum);
    add_tap(x0, y1, wx0 * wy1, &sum, &weight_sum);
    add_tap(x1, y1, wx1 * wy1, &sum, &weight_sum);
    add_tap(x2, y1, wx2 * wy1, &sum, &weight_sum);
    add_tap(x3, y1, wx3 * wy1, &sum, &weight_sum);
    add_tap(x0, y2, wx0 * wy2, &sum, &weight_sum);
    add_tap(x1, y2, wx1 * wy2, &sum, &weight_sum);
    add_tap(x2, y2, wx2 * wy2, &sum, &weight_sum);
    add_tap(x3, y2, wx3 * wy2, &sum, &weight_sum);
    add_tap(x0, y3, wx0 * wy3, &sum, &weight_sum);
    add_tap(x1, y3, wx1 * wy3, &sum, &weight_sum);
    add_tap(x2, y3, wx2 * wy3, &sum, &weight_sum);
    add_tap(x3, y3, wx3 * wy3, &sum, &weight_sum);
    if weight_sum != 0.0 {
        sum /= weight_sum;
    }
    return sum;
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
