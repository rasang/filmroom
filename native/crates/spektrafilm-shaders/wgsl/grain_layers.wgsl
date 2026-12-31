// Exact CPU sublayer grain model (`apply_grain_layers`) on density CMY.
//
// CPU equivalent: `spektrafilm_model::grain::apply_grain_layers` →
// `layer_particle_model` per (channel, sublayer), sampling via numpy's exact
// `rk_poisson` / `rk_binomial`. This GPU port reproduces the per-sublayer
// curve interpolation and particle model exactly (same Poisson/Binomial
// distributions as `grain.wgsl`), which is what the CPU export/preview uses
// by default (`grain.sublayers_active == true`).
//
// Dye-cloud spread is approximated by the combined post-blur. Active
// microstructure is applied by separate coordinate-stable field passes.
// This is an f32/statistical model, not a pixel-identical NumPy port.

struct Params {
    n_pixels: u32,
    base_seed: u32,
    // 1 = B&W monochrome grain: all lanes share the channel-0 RNG stream.
    monochrome: u32,
    n_points: u32,
    // +1.0 for negative film, -1.0 for positive (reversal) film.
    sign: f32,
    fast_sampling: u32,
    _pad1: f32,
    _pad2: f32,
    density_min: vec4<f32>,            // .xyz used
    grain_uniformity: vec4<f32>,       // .xyz used
    // Global pixel index of the first pixel of this dispatch's buffer.
    // Banded (tiled) export processes the image in horizontal bands whose
    // `idx` is band-LOCAL; seeds must use the GLOBAL index so the noise
    // field is continuous across bands. 0 for whole-frame dispatches.
    pixel_offset: u32,
    tile_width: u32,
    full_width: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
// Per curve point, xyz = channel: `sign * normalized_density_curve[ch]`.
@group(0) @binding(1) var<storage, read> axis: array<vec4<f32>>;
// Per curve point & sublayer, xyz = channel: `layers[point*3+sl][ch]`.
@group(0) @binding(2) var<storage, read> layers: array<vec4<f32>>;
// Per (channel*3+sublayer): (dmax, od_particle, particles, dmin).
@group(0) @binding(3) var<storage, read> sl_params: array<vec4<f32>>;
@group(0) @binding(4) var<storage, read_write> density_cmy: array<f32>;

// Packed 3-channel workgroup cache (3072 + 9216 + 144 + 36 = 12468 bytes < 16 KiB)
// for standard <=256-point profiles. Eliminates 24+ global binary-search reads,
// 18 layer loads, 9 sl_params loads, and 9 constant splitmix32 hashes per pixel.
var<workgroup> sh_axis: array<f32, 768>;
var<workgroup> sh_layers: array<f32, 2304>;
var<workgroup> sh_sl: array<vec4<f32>, 9>;
var<workgroup> sh_seed: array<u32, 9>;

// PCG XSH-RR style 32-bit hash. Cheap to evaluate, well-distributed.
fn pcg(state: u32) -> u32 {
    var s: u32 = state * 747796405u + 2891336453u;
    let word: u32 = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (word >> 22u) ^ word;
}

fn unit_f32(x: u32) -> f32 {
    // 1 / 2^32 → maps u32 uniformly into [0, 1).
    return f32(x) * (1.0 / 4294967296.0);
}

// SplitMix64 finalizer truncated to u32. Used to derive a per-pixel,
// per-channel, per-sublayer seed from the user `base_seed`.
fn splitmix32(x: u32) -> u32 {
    var z: u32 = x;
    z = (z ^ (z >> 16u)) * 0x85ebca6bu;
    z = (z ^ (z >> 13u)) * 0xc2b2ae35u;
    return z ^ (z >> 16u);
}

fn next_u32(state: ptr<function, u32>) -> u32 {
    let s = pcg(*state);
    *state = s;
    return s;
}

// Draw a uniform in [0, 1) from the per-pixel stream.
fn next_unit(state: ptr<function, u32>) -> f32 {
    return unit_f32(next_u32(state));
}

// Box-Muller standard normal. log(0) guarded with a small epsilon.
fn standard_normal(state: ptr<function, u32>) -> f32 {
    let u1 = next_unit(state);
    let u2 = next_unit(state);
    let r = sqrt(-2.0 * log(max(u1, 1e-7)));
    return r * cos(6.28318530717958647 * u2);
}

// Exact Poisson(λ) for small λ via multiplication of uniforms — the same
// algorithm numpy's `rk_poisson_mult` uses for λ < 10. λ ≥ 30 falls back to
// the normal approximation (Poisson(30+) is within ~0.18 skew of Gaussian).
fn poisson_mult(state: ptr<function, u32>, lam: f32) -> u32 {
    if lam <= 0.0 { return 0u; }
    let enlam = exp(-lam);
    var x = 0u;
    var prod = 1.0;
    loop {
        prod = prod * next_unit(state);
        if prod > enlam {
            x = x + 1u;
        } else {
            break;
        }
        // Defensive cap — λ < 30 keeps the expected count ≈ λ, so this is
        // never reached in practice.
        if x >= 4096u { break; }
    }
    return x;
}

fn poisson_sample(state: ptr<function, u32>, lam: f32) -> u32 {
    if lam < 30.0 {
        return poisson_mult(state, lam);
    }
    let z = standard_normal(state);
    return u32(max(0.0, round(lam + sqrt(lam) * z)));
}

// Poisson thinning collapses the two draws to one. For low counts use one
// uniform with a short inverse-CDF walk. Large counts use the existing normal
// approximation. This mode changes the draw sequence for a given seed.
fn poisson_single(state: ptr<function, u32>, lam: f32) -> u32 {
    if lam <= 0.0 {
        return 0u;
    }
    if lam >= 30.0 {
        return poisson_sample(state, lam);
    }
    var remaining = next_unit(state);
    var mass = exp(-lam);
    var count = 0u;
    while remaining > mass && count < 100u {
        remaining -= mass;
        count += 1u;
        mass *= lam / f32(count);
    }
    if count == 100u {
        // A rounded cumulative probability can miss the final interval.
        return poisson_mult(state, lam);
    }
    return count;
}

// Exact Binomial(n, p) for small n·p via inverse-CDF inversion — the same
// algorithm numpy's `rk_binomial_inversion` uses. Only invoked when
// n·min(p,1−p) ≤ 30, so the PMF walk is short and `qn = (1−p)^n` stays
// representable in f32.
fn binomial_inversion(state: ptr<function, u32>, n: u32, p: f32) -> u32 {
    let q = 1.0 - p;
    let nf = f32(n);
    let qn = exp(nf * log(q));
    let np = nf * p;
    let bound = u32(min(nf, np + 10.0 * sqrt(np * q + 1.0)));
    var x = 0u;
    var px = qn;
    var u = next_unit(state);
    var guard = 0u;
    loop {
        if u <= px { break; }
        x = x + 1u;
        if x > bound {
            // Rare tail miss (floating-point PMF sum < u): restart.
            x = 0u;
            px = qn;
            u = next_unit(state);
        } else {
            u = u - px;
            px = (f32(n - x + 1u) * p * px) / (f32(x) * q);
        }
        guard = guard + 1u;
        if guard >= 8192u { break; }  // defensive
    }
    return x;
}

// Normal-approximation Binomial for large n·p: N(np, √(np(1−p))), rounded and
// clamped to [0, n].
fn binomial_normal(state: ptr<function, u32>, n: u32, p: f32) -> u32 {
    let nf = f32(n);
    let mean = nf * p;
    let variance = nf * p * (1.0 - p);
    if variance <= 0.0 {
        return u32(clamp(round(mean), 0.0, nf));
    }
    let z = standard_normal(state);
    let v = round(mean + sqrt(variance) * z);
    return u32(clamp(v, 0.0, nf));
}

fn binomial_sample(state: ptr<function, u32>, n: u32, p: f32) -> u32 {
    let nf = f32(n);
    if p <= 0.5 {
        if nf * p <= 30.0 {
            return binomial_inversion(state, n, p);
        }
        return binomial_normal(state, n, p);
    }
    // p > 0.5: CPU symmetry — sample the (1−p) tail and reflect, so the
    // highlight-side discrete shape stays exact.
    let q = 1.0 - p;
    if nf * q <= 30.0 {
        return n - binomial_inversion(state, n, q);
    }
    return binomial_normal(state, n, p);
}

struct LayerInterval {
    lo: u32,
    hi: u32,
    fraction: f32,
}

fn read_axis(pt: u32, ch: u32, use_shared: bool) -> f32 {
    if use_shared {
        return sh_axis[ch * 256u + pt];
    }
    return axis[pt][ch];
}

fn read_layer(pt: u32, ch: u32, sl: u32, use_shared: bool) -> f32 {
    if use_shared {
        return sh_layers[ch * 768u + pt * 3u + sl];
    }
    return layers[pt * 3u + sl][ch];
}

// All three layers of a channel share one density axis.
fn layer_interval(q: f32, ch: u32, use_shared: bool) -> LayerInterval {
    let np = params.n_points;
    let a_first = read_axis(0u, ch, use_shared);
    let a_last = read_axis(np - 1u, ch, use_shared);
    if q <= a_first {
        return LayerInterval(0u, 0u, 0.0);
    }
    if q >= a_last {
        return LayerInterval(np - 1u, np - 1u, 0.0);
    }
    // hi = partition_point(axis <= q), clamped to np-1; lo = hi-1.
    var lo = 0u;
    var hi = np;
    while lo < hi {
        let mid = (lo + hi) >> 1u;
        if read_axis(mid, ch, use_shared) <= q {
            lo = mid + 1u;
        } else {
            hi = mid;
        }
    }
    let h = min(lo, np - 1u);
    let l = h - 1u;
    let ax_lo = read_axis(l, ch, use_shared);
    let ax_hi = read_axis(h, ch, use_shared);
    let dx = ax_hi - ax_lo;
    var t = 0.0;
    if dx != 0.0 {
        t = (q - ax_lo) / dx;
    }
    return LayerInterval(l, h, t);
}

fn interp_layer(interval: LayerInterval, ch: u32, sl: u32, use_shared: bool) -> f32 {
    let v_lo = read_layer(interval.lo, ch, sl, use_shared);
    if interval.lo == interval.hi {
        return v_lo;
    }
    let v_hi = read_layer(interval.hi, ch, sl, use_shared);
    return v_lo + interval.fraction * (v_hi - v_lo);
}

fn grain_channel(d_in: f32, ch: u32, pix_hash: u32, use_shared: bool) -> f32 {
    let interval = layer_interval(params.sign * d_in, ch, use_shared);
    let gu = params.grain_uniformity[ch];
    var sum = 0.0;
    for (var sl = 0u; sl < 3u; sl = sl + 1u) {
        let idx = ch * 3u + sl;
        let sp = sh_sl[idx];
        let dmax = sp.x;
        let od_particle = sp.y;
        let particles = sp.z;
        let dmin_sl = sp.w;
        let value = interp_layer(interval, ch, sl, use_shared) + dmin_sl;
        let p = clamp(value / dmax, 1e-6, 1.0 - 1e-6);
        let saturation = 1.0 - p * gu * (1.0 - 1e-6);
        let lambda = particles / saturation;
        var rng = sh_seed[idx] ^ pix_hash;
        var developed: u32;
        if params.fast_sampling == 1u {
            developed = poisson_single(&rng, lambda * p);
        } else {
            let n_seeds = poisson_sample(&rng, lambda);
            developed = binomial_sample(&rng, n_seeds, p);
        }
        sum = sum + f32(developed) * od_particle * saturation;
    }
    return sum - params.density_min[ch];
}

@compute @workgroup_size(256)
fn main(
    @builtin(global_invocation_id) gid: vec3<u32>,
    @builtin(local_invocation_id) lid: vec3<u32>,
) {
    if lid.x < 9u {
        sh_sl[lid.x] = sl_params[lid.x];
        let ch = lid.x / 3u;
        let sl = lid.x % 3u;
        let seed_ch = select(ch, 0u, params.monochrome != 0u);
        sh_seed[lid.x] = splitmix32(seed_ch + sl * 10u + params.base_seed);
    }
    let use_shared = params.n_points <= 256u;
    if use_shared {
        if lid.x < params.n_points {
            let a = axis[lid.x];
            sh_axis[lid.x] = a.x;
            sh_axis[256u + lid.x] = a.y;
            sh_axis[512u + lid.x] = a.z;
            let src = lid.x * 3u;
            let l0 = layers[src];
            let l1 = layers[src + 1u];
            let l2 = layers[src + 2u];
            sh_layers[src] = l0.x;
            sh_layers[src + 1u] = l1.x;
            sh_layers[src + 2u] = l2.x;
            sh_layers[768u + src] = l0.y;
            sh_layers[768u + src + 1u] = l1.y;
            sh_layers[768u + src + 2u] = l2.y;
            sh_layers[1536u + src] = l0.z;
            sh_layers[1536u + src + 1u] = l1.z;
            sh_layers[1536u + src + 2u] = l2.z;
        }
    }
    workgroupBarrier();
    let idx = gid.x;
    if idx >= params.n_pixels {
        return;
    }
    let base = idx * 3u;
    // Seed from the GLOBAL pixel index (band-local idx + band offset) so
    // banded exports reproduce the whole-frame noise field exactly;
    // buffer addressing above stays band-local.
    let seed_idx = params.pixel_offset + (idx / params.tile_width) * params.full_width + idx % params.tile_width;
    let pix_hash = splitmix32(seed_idx);
    let d0 = density_cmy[base];
    let d1 = density_cmy[base + 1u];
    let d2 = density_cmy[base + 2u];
    if params.monochrome == 2u && d0 == d1 && d1 == d2 {
        let out0 = grain_channel(d0, 0u, pix_hash, use_shared);
        density_cmy[base] = out0;
        density_cmy[base + 1u] = out0;
        density_cmy[base + 2u] = out0;
        return;
    }
    density_cmy[base] = grain_channel(d0, 0u, pix_hash, use_shared);
    density_cmy[base + 1u] = grain_channel(d1, 1u, pix_hash, use_shared);
    density_cmy[base + 2u] = grain_channel(d2, 2u, pix_hash, use_shared);
}
