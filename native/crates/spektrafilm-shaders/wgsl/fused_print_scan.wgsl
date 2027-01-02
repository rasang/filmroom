// Fused optical print + print density curve + scan spectral LUT (+ optional post-scan).
// Executes the exact same PCHIP 3D lookup, spectral out-of-domain fallback,
// density curve interpolation, B&W luminance remap, XYZ->RGB matrix, and optional
// clamp/sRGB encode in a single compute pass to avoid 2-3 full-tile DRAM roundtrips.
struct FusedParams {
    count: u32, p_n: u32, p_wl: u32, s_n: u32,
    s_wl: u32, k: u32, uniform_grid: u32, post_scan: u32,
    p_low: vec3<f32>, p_norm: f32,
    p_high: vec3<f32>, s_norm: f32,
    preflash: vec4<f32>,
    gamma_inv: vec4<f32>,
    s_low: vec4<f32>,
    s_high: vec4<f32>,
    xyz_to_rgb: mat3x3<f32>,
    bw: vec4<f32>,
}
struct Band { density: vec4<f32>, response: vec4<f32> }
struct Node { r: vec4<f32>, g: vec4<f32>, b: vec4<f32> }

@group(0) @binding(0) var<uniform> p: FusedParams;
@group(0) @binding(1) var<storage, read> source: array<f32>;
@group(0) @binding(2) var<storage, read> print_bands: array<Band>;
@group(0) @binding(3) var<storage, read> print_nodes: array<Node>;
@group(0) @binding(4) var<storage, read> print_log_exp: array<f32>;
@group(0) @binding(5) var<storage, read> print_curves: array<f32>;
@group(0) @binding(6) var<storage, read> scan_bands: array<Band>;
@group(0) @binding(7) var<storage, read> scan_nodes: array<Node>;
@group(0) @binding(8) var<storage, read_write> result: array<f32>;

const LOG2_10: f32 = 3.321928094887362;
const LOG10_2: f32 = 0.3010299956639812;

// Share the x and y Hermite coefficients across both z planes.
// Preserve every coefficient and the four products in their original order.
fn hermite(t: f32) -> vec4<f32> {
    let s = t * t;
    let u = s * t;
    return vec4<f32>(2.0*u - 3.0*s + 1.0, u - 2.0*s + t, 3.0*s - 2.0*u, u - s);
}
fn cubic(a: vec3<f32>, b: vec3<f32>, ma: vec3<f32>, mb: vec3<f32>, w: vec4<f32>) -> vec3<f32> {
    return w.x*a + w.y*ma + w.z*b + w.w*mb;
}

struct Plane { v: vec3<f32>, dz: vec3<f32>, lo: vec3<f32>, hi: vec3<f32> }

fn print_corner(i: u32) -> mat4x3<f32> {
    let v = print_nodes[i];
    return transpose(mat3x4<f32>(v.r, v.g, v.b));
}

fn print_plane(i: u32, x: f32, y: f32, wx: vec4<f32>, wy: vec4<f32>) -> Plane {
    let a = print_corner(i);
    let b = print_corner(i + p.p_n * p.p_n);
    let ab = cubic(a[0], b[0], a[1], b[1], wx);
    let dy_ab = mix(a[2], b[2], x);
    let dz_ab = mix(a[3], b[3], x);
    let lo_ab = min(a[0], b[0]);
    let hi_ab = max(a[0], b[0]);
    let c = print_corner(i + p.p_n);
    let d = print_corner(i + p.p_n * p.p_n + p.p_n);
    let cd = cubic(c[0], d[0], c[1], d[1], wx);
    let value = cubic(ab, cd, dy_ab, mix(c[2], d[2], x), wy);
    let dz = mix(dz_ab, mix(c[3], d[3], x), y);
    return Plane(value, dz, min(lo_ab, min(c[0], d[0])), max(hi_ab, max(c[0], d[0])));
}

fn eval_print(cmy: vec3<f32>) -> vec3<f32> {
    if all(cmy >= p.p_low) && all(cmy <= p.p_high) {
        let pos = (cmy - p.p_low) / (p.p_high - p.p_low) * f32(p.p_n - 1u);
        let cell = min(vec3<u32>(pos), vec3<u32>(p.p_n - 2u));
        let t = clamp(pos - vec3<f32>(cell), vec3<f32>(0.0), vec3<f32>(1.0));
        let i = (cell.x * p.p_n + cell.y) * p.p_n + cell.z;
        let wx = hermite(t.x);
        let wy = hermite(t.y);
        let a = print_plane(i, t.x, t.y, wx, wy);
        let b = print_plane(i + 1u, t.x, t.y, wx, wy);
        return clamp(cubic(a.v, b.v, a.dz, b.dz, hermite(t.z)), min(a.lo, b.lo), max(a.hi, b.hi));
    }
    var sum = vec3<f32>(0.0);
    for (var i = 0u; i < p.p_wl; i++) {
        let band = print_bands[i];
        let d = dot(cmy, band.density.xyz) + band.density.w;
        let light = exp2(-d * LOG2_10) * band.response.w;
        sum += light * band.response.xyz;
    }
    let raw = sum * p.p_norm + p.preflash.xyz;
    return log2(max(raw, vec3<f32>(0.0)) + vec3<f32>(1e-10)) * LOG10_2;
}

fn interp_print_curve(xq: f32, gamma_inv_c: f32, channel: u32) -> f32 {
    let k = p.k;
    if k == 0u { return 0.0; }
    let xa0 = print_log_exp[0u] * gamma_inv_c;
    let xa_last = print_log_exp[k - 1u] * gamma_inv_c;
    if k < 2u || !(xq > xa0) { return print_curves[channel]; }
    if xq >= xa_last { return print_curves[(k - 1u) * 3u + channel]; }
    if p.uniform_grid != 0u {
        let step = (xa_last - xa0) / f32(k - 1u);
        let t = (xq - xa0) / step;
        let i = min(u32(max(floor(t), 0.0)), k - 2u);
        let frac = t - f32(i);
        let y0 = print_curves[i * 3u + channel];
        let y1 = print_curves[(i + 1u) * 3u + channel];
        return y0 + frac * (y1 - y0);
    }
    var lo = 0u;
    var hi = k;
    loop {
        if lo + 1u >= hi { break; }
        let mid = (lo + hi) >> 1u;
        let xa_mid = print_log_exp[mid] * gamma_inv_c;
        if xa_mid <= xq { lo = mid; } else { hi = mid; }
    }
    lo = min(lo, k - 2u);
    let xa_lo = print_log_exp[lo] * gamma_inv_c;
    let xa_hi = print_log_exp[lo + 1u] * gamma_inv_c;
    let dx = xa_hi - xa_lo;
    let frac = select(0.0, (xq - xa_lo) / dx, dx != 0.0);
    let y0 = print_curves[lo * 3u + channel];
    let y1 = print_curves[(lo + 1u) * 3u + channel];
    return y0 + frac * (y1 - y0);
}

fn scan_corner(i: u32) -> mat4x3<f32> {
    let v = scan_nodes[i];
    return transpose(mat3x4<f32>(v.r, v.g, v.b));
}

fn scan_plane(i: u32, x: f32, y: f32, wx: vec4<f32>, wy: vec4<f32>) -> Plane {
    let a = scan_corner(i);
    let b = scan_corner(i + p.s_n * p.s_n);
    let ab = cubic(a[0], b[0], a[1], b[1], wx);
    let dy_ab = mix(a[2], b[2], x);
    let dz_ab = mix(a[3], b[3], x);
    let lo_ab = min(a[0], b[0]);
    let hi_ab = max(a[0], b[0]);
    let c = scan_corner(i + p.s_n);
    let d = scan_corner(i + p.s_n * p.s_n + p.s_n);
    let cd = cubic(c[0], d[0], c[1], d[1], wx);
    let value = cubic(ab, cd, dy_ab, mix(c[2], d[2], x), wy);
    let dz = mix(dz_ab, mix(c[3], d[3], x), y);
    return Plane(value, dz, min(lo_ab, min(c[0], d[0])), max(hi_ab, max(c[0], d[0])));
}

fn eval_scan(cmy: vec3<f32>) -> vec3<f32> {
    let s_low = p.s_low.xyz;
    let s_high = p.s_high.xyz;
    var v: vec3<f32>;
    if all(cmy >= s_low) && all(cmy <= s_high) {
        let pos = (cmy - s_low) / (s_high - s_low) * f32(p.s_n - 1u);
        let cell = min(vec3<u32>(pos), vec3<u32>(p.s_n - 2u));
        let t = clamp(pos - vec3<f32>(cell), vec3<f32>(0.0), vec3<f32>(1.0));
        let i = (cell.x * p.s_n + cell.y) * p.s_n + cell.z;
        let wx = hermite(t.x);
        let wy = hermite(t.y);
        let a = scan_plane(i, t.x, t.y, wx, wy);
        let b = scan_plane(i + 1u, t.x, t.y, wx, wy);
        let log_xyz = clamp(cubic(a.v, b.v, a.dz, b.dz, hermite(t.z)), min(a.lo, b.lo), max(a.hi, b.hi));
        v = exp2(log_xyz * LOG2_10);
    } else {
        var sum = vec3<f32>(0.0);
        for (var i = 0u; i < p.s_wl; i++) {
            let band = scan_bands[i];
            let d = dot(cmy, band.density.xyz) + band.density.w;
            let light = exp2(-d * LOG2_10) * band.response.w;
            sum += light * band.response.xyz;
        }
        v = sum / p.s_norm;
    }
    if p.bw.z != 0.0 {
        v *= clamp(p.bw.x * v.y + p.bw.y, 0.0, 1.0) / (v.y + 1e-10);
    }
    return p.xyz_to_rgb * v;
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
    if p.p_n < 3u || p.p_n > 33u || p.s_n < 3u || p.s_n > 33u { return; }
    if p.p_n * p.p_n * p.p_n > arrayLength(&print_nodes) { return; }
    if p.s_n * p.s_n * p.s_n > arrayLength(&scan_nodes) { return; }
    if p.p_wl > arrayLength(&print_bands) || p.s_wl > arrayLength(&scan_bands) { return; }
    if p.k > arrayLength(&print_log_exp) || p.k > arrayLength(&print_curves) / 3u { return; }
    let j = i * 3u;
    let film_cmy = vec3<f32>(source[j], source[j + 1u], source[j + 2u]);
    let log_print = eval_print(film_cmy);
    let print_cmy = vec3<f32>(
        interp_print_curve(log_print.x, p.gamma_inv.x, 0u),
        interp_print_curve(log_print.y, p.gamma_inv.y, 1u),
        interp_print_curve(log_print.z, p.gamma_inv.z, 2u),
    );
    var rgb = eval_scan(print_cmy);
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
