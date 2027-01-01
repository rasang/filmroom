// Fused Hanatos2025 RGB → film raw exposure + CineStill highlight headroom.
// Used whenever `max_raw_override` is supplied on CPU and `headroom_ev != 0.0`,
// eliminating a full-tile read+write pass over `buf_b` with bit-exact math.

struct Params {
    width: u32,
    height: u32,
    lut_size: u32,
    mono: u32,
    rgb_to_xyz_adapted: mat3x3<f32>,
    boost_ev: f32,
    boost_range: f32,
    protect_ev: f32,
    headroom_ev: f32,
    headroom_from_ev: f32,
    headroom_to_ev: f32,
    original_max: f32,
    _pad: f32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> rgb_in: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> tc_lut: array<f32>;        // [size*size*3] or [size*size]
@group(0) @binding(3) var<storage, read_write> raw_out: array<f32>; // [H*W*3]

fn mitchell_inner(u: f32) -> f32 {
    return ((7.0 / 6.0) * u - 2.0) * (u * u) + (8.0 / 9.0);
}

fn mitchell_outer(u: f32) -> f32 {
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

fn apply_boost(xv: f32, raw_x0: f32, max_raw: f32, a: f32, boost_scale: f32) -> f32 {
    if xv <= raw_x0 { return xv; }
    let dx = (xv - raw_x0) / max_raw;
    return xv + boost_scale * (exp(a * dx) - a * dx - 1.0);
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let pixel_idx = gid.x;
    let total_pixels = params.width * params.height;
    if pixel_idx >= total_pixels {
        return;
    }

    let base = pixel_idx * 3u;
    let src_rgb = vec3<f32>(rgb_in[base], rgb_in[base + 1u], rgb_in[base + 2u]);
    let xyz = params.rgb_to_xyz_adapted * src_rgb;
    let b = xyz.x + xyz.y + xyz.z;

    if b <= 1e-10 {
        raw_out[base] = 0.0;
        raw_out[base + 1u] = 0.0;
        raw_out[base + 2u] = 0.0;
        return;
    }

    let xc = xyz.x / b;
    let yc = xyz.y / b;
    let omx = max(1.0 - xc, 1e-10);
    let tx = clamp((1.0 - xc) * (1.0 - xc), 0.0, 1.0);
    let ty = clamp(yc / omx, 0.0, 1.0);
    let scale = f32(params.lut_size - 1u);
    let lookup = sample_lut_bicubic(ty * scale, tx * scale);

    var rgb = vec3<f32>(lookup.x * b, lookup.y * b, lookup.z * b);
    let original_max = params.original_max;
    var frame_max = original_max;
    if params.boost_ev != 0.0 {
        if original_max == 0.0 {
            rgb = vec3<f32>(0.0);
            frame_max = 0.0;
        } else {
            let raw_x0 = clamp(0.184 * exp2(params.protect_ev), 0.0, original_max);
            if raw_x0 != original_max {
                let a = pow(28.0, 1.0 - params.boost_range);
                let span = 1.0 - raw_x0 / original_max;
                let denom = exp(a * span) - a * span - 1.0;
                if denom > 0.0 {
                    let k = (exp2(params.boost_ev) - 1.0) / denom;
                    let boost_scale = k * original_max;
                    rgb = vec3<f32>(
                        apply_boost(rgb.x, raw_x0, original_max, a, boost_scale),
                        apply_boost(rgb.y, raw_x0, original_max, a, boost_scale),
                        apply_boost(rgb.z, raw_x0, original_max, a, boost_scale),
                    );
                    frame_max = apply_boost(original_max, raw_x0, original_max, a, boost_scale);
                }
            }
        }
    }
    let pixel_max = max(rgb.x, max(rgb.y, rgb.z));
    var gain = 1.0;
    if pixel_max > 0.0 && frame_max > 0.0 {
        let relative_gate = smoothstep(-1.0, -0.25, log2(pixel_max / frame_max));
        let absolute_gate = smoothstep(params.headroom_from_ev, params.headroom_to_ev, log2(pixel_max / 0.184));
        gain = exp2(params.headroom_ev * relative_gate * absolute_gate);
    }
    raw_out[base] = rgb.x * gain;
    raw_out[base + 1u] = rgb.y * gain;
    raw_out[base + 2u] = rgb.z * gain;
}
