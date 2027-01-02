// 1D monotone PCHIP LUT along the neutral density diagonal (d, d, d) for B&W
// direct-scan stocks. Uses 1024 knots (32 KiB, L1-resident) with exact spectral
// fallback for any non-neutral or out-of-domain pixel.
struct MonoScanParams {
    count: u32,
    n: u32,
    wavelengths: u32,
    post_scan: u32,
    low: f32,
    high: f32,
    norm: f32,
    channel_mode: u32, // 0 = neutral only, 1 = equal-row mean, 2 = x-only
    xyz_to_rgb: mat3x3<f32>,
    bw: vec4<f32>,
}
struct Band { density: vec4<f32>, response: vec4<f32> }
struct Knot { val: vec4<f32>, slope: vec4<f32> }

@group(0) @binding(0) var<uniform> p: MonoScanParams;
@group(0) @binding(1) var<storage, read> source: array<f32>;
@group(0) @binding(2) var<storage, read> bands: array<Band>;
@group(0) @binding(3) var<storage, read> knots: array<Knot>;
@group(0) @binding(4) var<storage, read_write> result: array<f32>;

const LOG2_10: f32 = 3.321928094887362;

fn spectral(cmy: vec3<f32>) -> vec3<f32> {
    var sum = vec3<f32>(0.0);
    for (var i = 0u; i < p.wavelengths; i++) {
        let band = bands[i];
        let d = dot(cmy, band.density.xyz) + band.density.w;
        let light = exp2(-d * LOG2_10) * band.response.w;
        sum += light * band.response.xyz;
    }
    return sum / p.norm;
}

fn srgb_encode_scalar(x_in: f32) -> f32 {
    let x = clamp(x_in, 0.0, 1.0);
    if x <= 0.0031308 {
        return 12.92 * x;
    }
    return 1.055 * pow(x, 1.0 / 2.4) - 0.055;
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= p.count { return; }
    if i >= min(arrayLength(&source), arrayLength(&result)) / 3u { return; }
    if p.n < 2u || p.n > arrayLength(&knots) || p.wavelengths > arrayLength(&bands) { return; }
    let j = i * 3u;
    let cmy = vec3<f32>(source[j], source[j + 1u], source[j + 2u]);
    var d_eff: f32;
    var use_lut: bool;
    if p.channel_mode == 1u {
        d_eff = (cmy.x + cmy.y + cmy.z) * (1.0 / 3.0);
        use_lut = d_eff >= p.low && d_eff <= p.high;
    } else if p.channel_mode == 2u {
        d_eff = cmy.x;
        use_lut = d_eff >= p.low && d_eff <= p.high;
    } else {
        d_eff = cmy.x;
        use_lut = cmy.x == cmy.y && cmy.y == cmy.z && d_eff >= p.low && d_eff <= p.high;
    }
    var v: vec3<f32>;
    if use_lut {
        let pos = (d_eff - p.low) / (p.high - p.low) * f32(p.n - 1u);
        let idx = min(u32(pos), p.n - 2u);
        let t = clamp(pos - f32(idx), 0.0, 1.0);
        let k0 = knots[idx];
        let k1 = knots[idx + 1u];
        let a = k0.val.xyz;
        let b = k1.val.xyz;
        let ma = k0.slope.xyz;
        let mb = k1.slope.xyz;
        let s = t * t;
        let u = s * t;
        let log_xyz = clamp(
            (2.0 * u - 3.0 * s + 1.0) * a + (u - 2.0 * s + t) * ma
            + (3.0 * s - 2.0 * u) * b + (u - s) * mb,
            min(a, b), max(a, b),
        );
        v = exp2(log_xyz * LOG2_10);
    } else {
        v = spectral(cmy);
    }
    if p.bw.z != 0.0 {
        v *= clamp(p.bw.x * v.y + p.bw.y, 0.0, 1.0) / (v.y + 1e-10);
    }
    var rgb = p.xyz_to_rgb * v;
    if p.post_scan == 1u {
        rgb = clamp(rgb, vec3<f32>(0.0), vec3<f32>(1.0));
    } else if p.post_scan == 2u {
        rgb = vec3<f32>(
            srgb_encode_scalar(rgb.x),
            srgb_encode_scalar(rgb.y),
            srgb_encode_scalar(rgb.z),
        );
    }
    result[j] = rgb.x;
    result[j + 1u] = rgb.y;
    result[j + 2u] = rgb.z;
}
