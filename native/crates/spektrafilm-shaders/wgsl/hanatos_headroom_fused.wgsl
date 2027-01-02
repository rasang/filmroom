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
@group(0) @binding(2) var<storage, read> tc_lut: array<vec4<f32>>; // RGB0, or four consecutive mono values
@group(0) @binding(3) var<storage, read_write> raw_out: array<f32>; // [H*W*3]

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

fn apply_boost(xv: f32, raw_x0: f32, max_raw: f32, a: f32, boost_scale: f32) -> f32 {
    if xv <= raw_x0 { return xv; }
    let dx = (xv - raw_x0) / max_raw;
    return xv + boost_scale * (exp(a * dx) - a * dx - 1.0);
}

// raw_x0, a, boost_scale and the frame maximum are constant over
// the dispatch. A negative threshold denotes a disabled boost.
var<workgroup> constants: vec4<f32>;

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>, @builtin(local_invocation_index) lane: u32) {
    if lane == 0u {
        let m = params.original_max;
        constants = vec4<f32>(-1.0, 0.0, 0.0, m);
        if params.boost_ev != 0.0 && m > 0.0 {
            let x0 = clamp(0.184 * exp2(params.protect_ev), 0.0, m);
            if x0 != m {
                let a = pow(28.0, 1.0 - params.boost_range);
                let span = 1.0 - x0 / m;
                let denom = exp(a * span) - a * span - 1.0;
                if denom > 0.0 {
                    let k = (exp2(params.boost_ev) - 1.0) / denom;
                    let scale = k * m;
                    constants = vec4<f32>(x0, a, scale, apply_boost(m, x0, m, a, scale));
                }
            }
        }
    }
    workgroupBarrier();
    let pixel_idx = gid.x;
    let total_pixels = params.width * params.height;
    if pixel_idx >= total_pixels {
        return;
    }

    if pixel_idx >= min(arrayLength(&rgb_in), arrayLength(&raw_out)) / 3u { return; }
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
    let frame_max = constants.w;
    if params.boost_ev != 0.0 && original_max <= 0.0 {
        rgb = vec3<f32>(0.0);
    } else if constants.x >= 0.0 {
        rgb = vec3<f32>(
            apply_boost(rgb.x, constants.x, original_max, constants.y, constants.z),
            apply_boost(rgb.y, constants.x, original_max, constants.y, constants.z),
            apply_boost(rgb.z, constants.x, original_max, constants.y, constants.z),
        );
    }
    let pixel_max = max(rgb.x, max(rgb.y, rgb.z));
    var gain = 1.0;
    // smoothstep(-1, ...) is exactly zero one stop below the maximum or darker.
    if frame_max > 0.0 && pixel_max > 0.5 * frame_max {
        let relative_gate = smoothstep(-1.0, -0.25, log2(pixel_max / frame_max));
        let absolute_gate = smoothstep(params.headroom_from_ev, params.headroom_to_ev, log2(pixel_max / 0.184));
        gain = exp2(params.headroom_ev * relative_gate * absolute_gate);
    }
    raw_out[base] = rgb.x * gain;
    raw_out[base + 1u] = rgb.y * gain;
    raw_out[base + 2u] = rgb.z * gain;
}
