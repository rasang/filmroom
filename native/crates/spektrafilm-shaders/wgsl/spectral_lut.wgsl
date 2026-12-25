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

fn integrate(cmy: vec3<f32>) -> vec3<f32> {
    var sum = vec3<f32>(0.0);
    for (var i = 0u; i < p.wavelengths; i++) {
        let band = bands[i];
        let d = dot(cmy, band.density.xyz) + band.density.w;
        let light = pow(10.0, -d) * band.response.w;
        sum += light * band.response.xyz;
    }
    return sum;
}

fn spectral(cmy: vec3<f32>) -> vec3<f32> {
    let sum = integrate(cmy);
    if p.scan != 0u { return sum / p.norm; }
    return sum * p.norm + p.preflash.xyz;
}

fn log_sample(cmy: vec3<f32>) -> vec3<f32> {
    return log(max(spectral(cmy), vec3<f32>(0.0)) + vec3<f32>(1e-10)) / log(10.0);
}

// Columns are sample, x-slope, y-slope, z-slope respectively.
fn corner(i: u32) -> mat4x3<f32> {
    let v = nodes[i];
    return transpose(mat3x4<f32>(v.r, v.g, v.b));
}
fn cubic(a: vec3<f32>, b: vec3<f32>, ma: vec3<f32>, mb: vec3<f32>, t: f32) -> vec3<f32> {
    let s = t * t;
    let u = s * t;
    return (2.0*u - 3.0*s + 1.0)*a + (u - 2.0*s + t)*ma + (3.0*s - 2.0*u)*b + (u - s)*mb;
}
struct Plane { v: vec3<f32>, dz: vec3<f32>, lo: vec3<f32>, hi: vec3<f32> }
fn plane(i: u32, x: f32, y: f32) -> Plane {
    let a = corner(i);
    let b = corner(i + p.n * p.n);
    let c = corner(i + p.n);
    let d = corner(i + p.n * p.n + p.n);
    let ab = cubic(a[0], b[0], a[1], b[1], x);
    let cd = cubic(c[0], d[0], c[1], d[1], x);
    let value = cubic(ab, cd, mix(a[2], b[2], x), mix(c[2], d[2], x), y);
    let dz = mix(mix(a[3], b[3], x), mix(c[3], d[3], x), y);
    return Plane(value, dz, min(min(a[0], b[0]), min(c[0], d[0])),
                 max(max(a[0], b[0]), max(c[0], d[0])));
}
fn interpolate(cmy: vec3<f32>) -> vec3<f32> {
    let pos = (cmy - p.low) / (p.high - p.low) * f32(p.n - 1u);
    let cell = min(vec3<u32>(pos), vec3<u32>(p.n - 2u));
    let t = clamp(pos - vec3<f32>(cell), vec3<f32>(0.0), vec3<f32>(1.0));
    let i = (cell.x * p.n + cell.y) * p.n + cell.z;
    let a = plane(i, t.x, t.y);
    let b = plane(i + 1u, t.x, t.y);
    return clamp(cubic(a.v, b.v, a.dz, b.dz, t.z), min(a.lo,b.lo), max(a.hi,b.hi));
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= p.count { return; }
    let j = i * 3u;
    var v: vec3<f32>;
    if p.bake == 3u {
        // Re-expose the linear print integral BEFORE taking logs. Preserve
        // preflash, the log floor and the nonlinear PCHIP slope calculation.
        let raw = vec3<f32>(source[j], source[j+1u], source[j+2u]);
        let value = raw * p.norm + p.preflash.xyz;
        v = log(max(value, vec3<f32>(0.0)) + vec3<f32>(1e-10)) / log(10.0);
    } else if p.bake != 0u {
        let ijk = vec3<u32>(i / (p.n * p.n), (i / p.n) % p.n, i % p.n);
        let f = vec3<f32>(ijk) / f32(p.n - 1u);
        let cmy = mix(p.low, p.high, f);
        if p.bake == 2u {
            v = integrate(cmy);
        } else {
            v = log_sample(cmy);
        }
    } else {
        let cmy = vec3<f32>(source[j], source[j+1u], source[j+2u]);
        if all(cmy >= p.low) && all(cmy <= p.high) {
            v = interpolate(cmy);
            if p.scan != 0u { v = pow(vec3<f32>(10.0), v); }
        } else if p.scan != 0u {
            v = spectral(cmy);
        } else {
            v = log_sample(cmy);
        }
        if p.scan != 0u {
            if p.bw.z != 0.0 {
                v *= clamp(p.bw.x * v.y + p.bw.y, 0.0, 1.0) / (v.y + 1e-10);
            }
            // Leave linear RGB unclipped for glare, gamut compression and HDR.
            v = p.xyz_to_rgb * v;
        }
    }
    result[j] = v.x;
    result[j+1u] = v.y;
    result[j+2u] = v.z;
}
