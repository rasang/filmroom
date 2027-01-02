// Spectral LUT for the optical print and scan stages. The bake and the
// out-of-domain path share the wavelength integral. Density outside the
// sampled box (grain, wide highlights, etc.) keeps its original response.
struct Params {
    count: u32, n: u32, wavelengths: u32, scan: u32,
    low: vec3<f32>, norm: f32,
    high: vec3<f32>, bake: u32,
    preflash: vec4<f32>,
    xyz_to_rgb: mat3x3<f32>,
    bw: vec4<f32>,
}
struct Band { density: vec4<f32>, response: vec4<f32> }
struct Node { r: vec4<f32>, g: vec4<f32>, b: vec4<f32> }
@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> source: array<f32>;
@group(0) @binding(2) var<storage, read> bands: array<Band>;
@group(0) @binding(3) var<storage, read> nodes: array<Node>;
@group(0) @binding(4) var<storage, read_write> result: array<f32>;

const LOG2_10: f32 = 3.321928094887362;
const LOG10_2: f32 = 0.3010299956639812;

fn spectral(cmy: vec3<f32>) -> vec3<f32> {
    var sum = vec3<f32>(0.0);
    for (var i = 0u; i < p.wavelengths; i++) {
        let band = bands[i];
        let d = dot(cmy, band.density.xyz) + band.density.w;
        let light = exp2(-d * LOG2_10) * band.response.w;
        sum += light * band.response.xyz;
    }
    if p.scan != 0u { return sum / p.norm; }
    return sum * p.norm + p.preflash.xyz;
}

fn log_sample(cmy: vec3<f32>) -> vec3<f32> {
    return log2(max(spectral(cmy), vec3<f32>(0.0)) + vec3<f32>(1e-10)) * LOG10_2;
}

// Columns are sample, x-slope, y-slope, z-slope respectively.
fn corner(i: u32) -> mat4x3<f32> {
    let v = nodes[i];
    return transpose(mat3x4<f32>(v.r, v.g, v.b));
}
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
fn plane(i: u32, x: f32, y: f32, wx: vec4<f32>, wy: vec4<f32>) -> Plane {
    let a = corner(i);
    let b = corner(i + p.n * p.n);
    // Consume the first two corners before loading the second pair.
    let ab = cubic(a[0], b[0], a[1], b[1], wx);
    let dy_ab = mix(a[2], b[2], x);
    let dz_ab = mix(a[3], b[3], x);
    let lo_ab = min(a[0], b[0]);
    let hi_ab = max(a[0], b[0]);
    let c = corner(i + p.n);
    let d = corner(i + p.n * p.n + p.n);
    let cd = cubic(c[0], d[0], c[1], d[1], wx);
    let value = cubic(ab, cd, dy_ab, mix(c[2], d[2], x), wy);
    let dz = mix(dz_ab, mix(c[3], d[3], x), y);
    return Plane(value, dz, min(lo_ab, min(c[0], d[0])), max(hi_ab, max(c[0], d[0])));
}
fn interpolate(cmy: vec3<f32>) -> vec3<f32> {
    let pos = (cmy - p.low) / (p.high - p.low) * f32(p.n - 1u);
    let cell = min(vec3<u32>(pos), vec3<u32>(p.n - 2u));
    let t = clamp(pos - vec3<f32>(cell), vec3<f32>(0.0), vec3<f32>(1.0));
    let i = (cell.x * p.n + cell.y) * p.n + cell.z;
    let wx = hermite(t.x);
    let wy = hermite(t.y);
    let a = plane(i, t.x, t.y, wx, wy);
    let b = plane(i + 1u, t.x, t.y, wx, wy);
    return clamp(cubic(a.v, b.v, a.dz, b.dz, hermite(t.z)), min(a.lo,b.lo), max(a.hi,b.hi));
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
    if i >= arrayLength(&result) / 3u || p.wavelengths > arrayLength(&bands) { return; }
    if p.n < 3u || p.n > 33u { return; }
    if p.bake == 0u {
        if i >= arrayLength(&source) / 3u || p.n * p.n * p.n > arrayLength(&nodes) { return; }
    }
    let j = i * 3u;
    var v: vec3<f32>;
    if p.bake != 0u {
        let ijk = vec3<u32>(i / (p.n * p.n), (i / p.n) % p.n, i % p.n);
        let f = vec3<f32>(ijk) / f32(p.n - 1u);
        v = log_sample(mix(p.low, p.high, f));
    } else {
        let cmy = vec3<f32>(source[j], source[j+1u], source[j+2u]);
        if all(cmy >= p.low) && all(cmy <= p.high) {
            v = interpolate(cmy);
            if p.scan != 0u { v = exp2(v * LOG2_10); }
        } else if p.scan != 0u {
            v = spectral(cmy);
        } else {
            v = log_sample(cmy);
        }
        if p.scan != 0u {
            if p.bw.z != 0.0 {
                v *= clamp(p.bw.x * v.y + p.bw.y, 0.0, 1.0) / (v.y + 1e-10);
            }
            // Leave linear RGB unclipped for glare, gamut compression and HDR,
            // or apply fused post-scan clamp / sRGB when scan==2 / scan==3.
            v = p.xyz_to_rgb * v;
            if p.scan == 2u {
                v = clamp(v, vec3<f32>(0.0), vec3<f32>(1.0));
            } else if p.scan == 3u {
                v = vec3<f32>(
                    srgb_encode_scalar(v.x),
                    srgb_encode_scalar(v.y),
                    srgb_encode_scalar(v.z),
                );
            }
        }
    }
    result[j] = v.x;
    result[j+1u] = v.y;
    result[j+2u] = v.z;
}
