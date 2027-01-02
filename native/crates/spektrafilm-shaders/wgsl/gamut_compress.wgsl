// Output gamut compression — GPU port of
// `spektrafilm-core/src/gamut_compression.rs` (`OutputGamutCompress::compress`).
//
// Runs in-place on the scan output RGB (linear, UNCLAMPED — scan_spectral
// must skip its clamp when this pass is active, since compression needs the
// out-of-gamut values). Mode selects the algorithm; the perceptual modes
// share the baked `C_max(L, h)` table uploaded by the CPU:
//   0 = aces_rgc   (per-channel Reinhard knee, no table)
//   1 = oklch      (OkLab chroma reduction)
//   2 = oklrab     (OkLab coords, table indexed by Ottosson Lr lightness)
//   3 = cam16ucs   (full CIECAM16 + Luo 2006 UCS)
//
// f32 throughout — preview-only path; exports run the CPU f64 compressor.

struct Params {
    n_pixels: u32,
    mode: u32,
    n_l: u32,
    n_h: u32,
    // x=threshold, y=limit, z=power (Reinhard knee on normalized chroma).
    knee: vec4<f32>,
    // x=threshold, y=limit, z=power, w=enable. One-sided lightness
    // compression applied before the C_max lookup.
    lightness: vec4<f32>,
    // x=l_white (perceptual white), y=l_min, z=l_max (table L-axis bounds).
    lspace: vec4<f32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> cmax: array<f32>;       // [n_l*n_h]

const PI: f32 = 3.141592653589793;

// sRGB linear RGB ↔ XYZ (colour-science's rounded sRGB matrices, D65).
const RGB2XYZ_R0 = vec3<f32>(0.4124, 0.3576, 0.1805);
const RGB2XYZ_R1 = vec3<f32>(0.2126, 0.7152, 0.0722);
const RGB2XYZ_R2 = vec3<f32>(0.0193, 0.1192, 0.9505);
const XYZ2RGB_R0 = vec3<f32>(3.2406, -1.5372, -0.4986);
const XYZ2RGB_R1 = vec3<f32>(-0.9689, 1.8758, 0.0415);
const XYZ2RGB_R2 = vec3<f32>(0.0557, -0.204, 1.057);

// OkLab (Ottosson) matrices.
const M1_R0 = vec3<f32>(0.8189330101, 0.3618667424, -0.1288597137);
const M1_R1 = vec3<f32>(0.0329845436, 0.9293118715, 0.0361456387);
const M1_R2 = vec3<f32>(0.0482003018, 0.2643662691, 0.633851707);
const M1I_R0 = vec3<f32>(1.2270138511, -0.5577999807, 0.2812561490);
const M1I_R1 = vec3<f32>(-0.0405801784, 1.1122568696, -0.0716766787);
const M1I_R2 = vec3<f32>(-0.0763812845, -0.4214819784, 1.5861632204);
const M2_R0 = vec3<f32>(0.2104542553, 0.793617785, -0.0040720468);
const M2_R1 = vec3<f32>(1.9779984951, -2.428592205, 0.4505937099);
const M2_R2 = vec3<f32>(0.0259040371, 0.7827717662, -0.808675766);
const M2I_R0 = vec3<f32>(1.0, 0.3963377922, 0.2158037581);
const M2I_R1 = vec3<f32>(1.0, -0.1055613423, -0.0638541748);
const M2I_R2 = vec3<f32>(1.0, -0.0894841821, -1.2914855379);

// CAM16 viewing-condition constants (L_A = 64 cd/m², Y_b = 20, Average).
const CAM16_M16_R0 = vec3<f32>(0.401288, 0.650173, -0.051461);
const CAM16_M16_R1 = vec3<f32>(-0.250268, 1.204414, 0.045854);
const CAM16_M16_R2 = vec3<f32>(-0.002079, 0.048952, 0.953127);
const CAM16_M16I_R0 = vec3<f32>(1.8620678551, -1.0112546305, 0.1491867754);
const CAM16_M16I_R1 = vec3<f32>(0.3875265432, 0.6214474419, -0.0089739852);
const CAM16_M16I_R2 = vec3<f32>(-0.0158414988, -0.0341229380, 1.0499644369);
const CAM16_D_RGB = vec3<f32>(1.0228770275, 0.9852074783, 0.9285450587);
const CAM16_F_L: f32 = 0.6839903846;
const CAM16_N_BB: f32 = 1.0003040046;
const CAM16_CZ: f32 = 0.69 * 1.9272135955; // c * z
const CAM16_A_W: f32 = 37.1690753022;
// (50000/13) * N_c * N_cb with N_c = 1, N_cb = N_BB.
const CAM16_ECC: f32 = 3846.1538461538 * 1.0003040046;
// (1.64 - 0.29^n)^0.73 and F_L^0.25 — const-folded at shader compile.
const CAM16_CC_F: f32 = pow(1.64 - pow(0.29, 0.2), 0.73);
const CAM16_F_L_4: f32 = pow(0.6839903846, 0.25);
const UCS_C1: f32 = 0.007;
const UCS_C2: f32 = 0.0228;

// Ottosson Lr lightness rebase (oklrab table index).
const OKLRAB_K1: f32 = 0.206;
const OKLRAB_K2: f32 = 0.03;
const OKLRAB_K3: f32 = (1.0 + 0.206) / (1.0 + 0.03);

fn mv(r0: vec3<f32>, r1: vec3<f32>, r2: vec3<f32>, v: vec3<f32>) -> vec3<f32> {
    return vec3<f32>(dot(r0, v), dot(r1, v), dot(r2, v));
}

fn cbrt(x: f32) -> f32 {
    return sign(x) * pow(abs(x), 1.0 / 3.0);
}

// Smooth Reinhard knee: identity below threshold, asymptotic at limit.
fn reinhard_knee(d: f32, threshold: f32, limit: f32, power: f32) -> f32 {
    if d <= threshold {
        return d;
    }
    let scale = limit - threshold;
    if !(scale > 0.0) || !(power > 0.0) { return d; }
    let x = (d - threshold) / scale;
    if x >= 1e5 {
        return limit;
    }
    var y: f32;
    if power == 6.0 {
        let x2 = x * x;
        let x6 = x2 * x2 * x2;
        y = x / pow(1.0 + x6, 1.0 / 6.0);
    } else if power == 2.0 {
        y = x * inverseSqrt(1.0 + x * x);
    } else if x > 1.0 && power > 7.0 && power * log2(x) > 120.0 {
        // The asymptote is already within one f32 ulp. Avoid overflowing x^power.
        y = 1.0;
    } else {
        y = x / pow(1.0 + pow(x, power), 1.0 / power);
    }
    return threshold + scale * y;
}

fn xyz_to_oklab(xyz: vec3<f32>) -> vec3<f32> {
    let lms = mv(M1_R0, M1_R1, M1_R2, xyz);
    let lms_ = vec3<f32>(cbrt(lms.x), cbrt(lms.y), cbrt(lms.z));
    return mv(M2_R0, M2_R1, M2_R2, lms_);
}

fn oklab_to_xyz(lab: vec3<f32>) -> vec3<f32> {
    let lms_ = mv(M2I_R0, M2I_R1, M2I_R2, lab);
    let lms = lms_ * lms_ * lms_;
    return mv(M1I_R0, M1I_R1, M1I_R2, lms);
}

fn oklab_l_to_lr(l: f32) -> f32 {
    let t = OKLRAB_K3 * l - OKLRAB_K1;
    return 0.5 * (t + sqrt(t * t + 4.0 * OKLRAB_K2 * OKLRAB_K3 * l));
}

fn cam16_padc_forward(rgb: vec3<f32>) -> vec3<f32> {
    let flr = pow(CAM16_F_L * abs(rgb) / 100.0, vec3<f32>(0.42));
    return 400.0 * sign(rgb) * flr / (27.13 + flr) + 0.1;
}

fn cam16_padc_inverse(rgb: vec3<f32>) -> vec3<f32> {
    let d = rgb - 0.1;
    // Outside the inverse response domain, stay inside the last finite bin.
    let magnitude = min(abs(d), vec3<f32>(399.99997));
    let base = (27.13 * magnitude) / (400.0 - magnitude);
    return sign(d) * 100.0 / CAM16_F_L * pow(base, vec3<f32>(1.0 / 0.42));
}

// Bilinear C_max(L, h) lookup — L clamped to the table bounds, h wraps.
fn c_max_lookup(l_in: f32, h: f32) -> f32 {
    let l_min = params.lspace.y;
    let l_max = params.lspace.z;
    if params.n_l < 2u || params.n_h < 1u || params.n_h > 0x3fffffffu { return 0.0; }
    if params.n_l > arrayLength(&cmax) / params.n_h { return 0.0; }
    let n_l = i32(params.n_l);
    let n_h = i32(params.n_h);
    let l = clamp(l_in, l_min, l_max);

    let h_step = 2.0 * PI / f32(n_h);
    let h_idx = (h + PI) / h_step;
    let h_floor = floor(h_idx);
    // atan2 is bounded by ±pi. Include either side of that seam and
    // retain negative rounding at -pi without any integer remainders.
    let bin = i32(h_floor);
    let wrapped = select(bin, bin + n_h, bin < 0);
    let h_lo = select(wrapped, wrapped - n_h, wrapped >= n_h);
    if h_lo < 0 || h_lo >= n_h { return 0.0; }
    let h_hi = select(h_lo + 1, 0, h_lo + 1 == n_h);
    let h_frac = h_idx - h_floor;

    let l_idx = (l - l_min) / (l_max - l_min) * f32(n_l - 1);
    let l_lo = clamp(i32(floor(l_idx)), 0, n_l - 2);
    let l_hi = l_lo + 1;
    let l_frac = l_idx - f32(l_lo);

    let v00 = cmax[l_lo * n_h + h_lo];
    let v01 = cmax[l_lo * n_h + h_hi];
    let v10 = cmax[l_hi * n_h + h_lo];
    let v11 = cmax[l_hi * n_h + h_hi];
    return v00 * (1.0 - l_frac) * (1.0 - h_frac)
        + v01 * (1.0 - l_frac) * h_frac
        + v10 * l_frac * (1.0 - h_frac)
        + v11 * l_frac * h_frac;
}

// ACES RGC v1.3: per-channel Reinhard knee on achromatic distance.
fn compress_aces_rgc(rgb: vec3<f32>) -> vec3<f32> {
    let ach = max(rgb.x, max(rgb.y, rgb.z));
    if ach <= 1e-12 {
        return rgb;
    }
    let d = (ach - rgb) / ach;
    let dc = vec3<f32>(
        reinhard_knee(d.x, params.knee.x, params.knee.y, params.knee.z),
        reinhard_knee(d.y, params.knee.x, params.knee.y, params.knee.z),
        reinhard_knee(d.z, params.knee.x, params.knee.y, params.knee.z),
    );
    return ach * (1.0 - dc);
}

// Polar-native CAM16-UCS compression: keeps (ch, sh, e_t, jj, sqrt_jj, a_resp)
// from forward through inverse, avoiding redundant trig/pow calls and skipping
// the entire inverse transform for in-gamut pixels.
const COS_2: f32 = -0.4161468365471424;
const SIN_2: f32 = 0.9092974268256817;

fn compress_cam16ucs(rgb: vec3<f32>) -> vec3<f32> {
    let xyz = mv(RGB2XYZ_R0, RGB2XYZ_R1, RGB2XYZ_R2, rgb);
    let cam_rgb = mv(CAM16_M16_R0, CAM16_M16_R1, CAM16_M16_R2, xyz * 100.0);
    let p = cam16_padc_forward(cam_rgb * CAM16_D_RGB);
    let a0 = p.x - 12.0 * p.y / 11.0 + p.z / 11.0;
    let b0 = (p.x + p.y - 2.0 * p.z) / 9.0;
    let ab_len = sqrt(a0 * a0 + b0 * b0);
    var ch = 1.0;
    var sh = 0.0;
    var hr = 0.0;
    if ab_len > 0.0 {
        let inv_ab = 1.0 / ab_len;
        ch = a0 * inv_ab;
        sh = b0 * inv_ab;
        hr = atan2(b0, a0);
    }
    let e_t = 0.25 * ((COS_2 * ch - SIN_2 * sh) + 3.8);
    let a_resp0 = (2.0 * p.x + p.y + p.z / 20.0 - 0.305) * CAM16_N_BB;
    let jj0 = 100.0 * pow(max(a_resp0 / CAM16_A_W, 0.0), CAM16_CZ);
    let sqrt_jj0 = sqrt(jj0 / 100.0);
    let denom = p.x + p.y + 21.0 * p.z / 20.0;
    var t0 = 0.0;
    if denom != 0.0 {
        t0 = CAM16_ECC * (e_t * ab_len) / denom;
    }
    let cc0 = pow(max(t0, 0.0), 0.9) * sqrt_jj0 * CAM16_CC_F;
    let m0 = cc0 * CAM16_F_L_4;
    let jp = (1.0 + 100.0 * UCS_C1) * jj0 / (1.0 + UCS_C1 * jj0);
    let mp = (1.0 / UCS_C2) * log(1.0 + UCS_C2 * m0);

    let l_white = params.lspace.x;
    let l_norm = jp / l_white;
    let l_unchanged = params.lightness.w == 0.0 || l_norm <= params.lightness.x;
    var l = jp;
    if !l_unchanged {
        l = reinhard_knee(l_norm, params.lightness.x, params.lightness.y, params.lightness.z) * l_white;
    }

    let h = select(0.0, hr, mp > 0.0);
    let safe = max(c_max_lookup(l, h), 1e-9);
    let d_in = mp / safe;
    let c_unchanged = d_in <= params.knee.x;
    if l_unchanged && c_unchanged && all(rgb >= vec3<f32>(0.0)) && a_resp0 >= 0.0 {
        return rgb;
    }
    let c_new = select(reinhard_knee(d_in, params.knee.x, params.knee.y, params.knee.z) * safe, mp, c_unchanged);

    // Inverse directly from polar (l, c_new, ch, sh, e_t).
    var jj = jj0;
    var sqrt_j_prime = sqrt(max(jj0, 1.1920929e-7) / 100.0);
    var a_resp = a_resp0;
    if !l_unchanged {
        jj = max(0.0, l) / max((1.0 + 100.0 * UCS_C1) - UCS_C1 * l, 1.1920929e-7);
        sqrt_j_prime = sqrt(max(jj, 1.1920929e-7) / 100.0);
        a_resp = CAM16_A_W * pow(jj / 100.0, 1.0 / CAM16_CZ);
    }
    let m = (exp(UCS_C2 * c_new) - 1.0) / UCS_C2;
    let cc = m / CAM16_F_L_4;
    let t = pow(max(cc, 0.0) / (sqrt_j_prime * CAM16_CC_F), 1.0 / 0.9);
    let p2 = a_resp / CAM16_N_BB + 0.305;
    var a = 0.0;
    var b = 0.0;
    if t != 0.0 {
        // When mp == 0 and c_new == 0, t == 0, so a = b = 0 regardless of hue.
        // For mp > 0, (ch, sh, e_t) already match hue h.
        let p1 = CAM16_ECC * e_t / t;
        let nn = p2 * (2.0 + 21.0 / 20.0) * (460.0 / 1403.0);
        if abs(sh) >= abs(ch) {
            let p4 = select(0.0, p1 / sh, sh != 0.0);
            let r = ch / sh;
            b = nn
                / (p4 + (2.0 + 21.0 / 20.0) * (220.0 / 1403.0) * r - (27.0 / 1403.0)
                    + (21.0 / 20.0) * (6300.0 / 1403.0));
            a = b * r;
        } else {
            let p5 = select(0.0, p1 / ch, ch != 0.0);
            let r = sh / ch;
            a = nn
                / (p5 + (2.0 + 21.0 / 20.0) * (220.0 / 1403.0)
                    - ((27.0 / 1403.0) - (21.0 / 20.0) * (6300.0 / 1403.0)) * r);
            b = a * r;
        }
    }
    let ra = (460.0 * p2 + 451.0 * a + 288.0 * b) / 1403.0;
    let ga = (460.0 * p2 - 891.0 * a - 261.0 * b) / 1403.0;
    let ba = (460.0 * p2 - 220.0 * a - 6300.0 * b) / 1403.0;
    let rgb_inv = cam16_padc_inverse(vec3<f32>(ra, ga, ba)) / CAM16_D_RGB;
    let xyz_new = mv(CAM16_M16I_R0, CAM16_M16I_R1, CAM16_M16I_R2, rgb_inv) / 100.0;
    return mv(XYZ2RGB_R0, XYZ2RGB_R1, XYZ2RGB_R2, xyz_new);
}

fn compress_perceptual(rgb: vec3<f32>) -> vec3<f32> {
    if params.knee.w > 0.0 && rgb.x == rgb.y && rgb.y == rgb.z && rgb.x >= 0.0 && rgb.x <= params.knee.w {
        return rgb;
    }
    if params.mode == 3u {
        return compress_cam16ucs(rgb);
    }
    let xyz = mv(RGB2XYZ_R0, RGB2XYZ_R1, RGB2XYZ_R2, rgb);
    let lab = xyz_to_oklab(xyz);
    // One-sided lightness compression first (so C_max is looked up at the
    // corrected L), normalized by the perceptual white.
    let l_white = params.lspace.x;
    let l_norm = lab.x / l_white;
    let l_unchanged = params.lightness.w == 0.0 || l_norm <= params.lightness.x;
    var l = lab.x;
    if !l_unchanged {
        l = reinhard_knee(l_norm, params.lightness.x, params.lightness.y, params.lightness.z)
            * l_white;
    }
    let c = length(lab.yz);
    // Guard h at c == 0: atan2(0, 0) is indeterminate in WGSL and would
    // propagate NaN through cos/sin (Rust's f64 atan2(0,0) returns 0).
    var h = 0.0;
    if c > 0.0 {
        h = atan2(lab.z, lab.y);
    }
    // oklrab indexes the table by Ottosson's rebased Lr lightness.
    var lookup_l = l;
    if params.mode == 2u {
        lookup_l = oklab_l_to_lr(l);
    }
    let safe = max(c_max_lookup(lookup_l, h), 1e-9);
    let d_in = c / safe;
    if l_unchanged && d_in <= params.knee.x && all(rgb >= vec3<f32>(0.0)) {
        return rgb;
    }
    let d_comp = reinhard_knee(d_in, params.knee.x, params.knee.y, params.knee.z);
    let c_new = d_comp * safe;
    let scale_c = select(0.0, c_new / c, c > 0.0);
    let lab_new = vec3<f32>(l, lab.y * scale_c, lab.z * scale_c);
    let xyz_new = oklab_to_xyz(lab_new);
    return mv(XYZ2RGB_R0, XYZ2RGB_R1, XYZ2RGB_R2, xyz_new);
}

fn srgb_encode_channel(x_in: f32) -> f32 {
    let x = clamp(x_in, 0.0, 1.0);
    if x <= 0.0031308 {
        return 12.92 * x;
    }
    return 1.055 * pow(x, 1.0 / 2.4) - 0.055;
}

fn gamut_map(rgb: vec3<f32>) -> vec3<f32> {
    var out: vec3<f32>;
    if params.mode == 0u {
        out = compress_aces_rgc(rgb);
    } else {
        out = compress_perceptual(rgb);
    }
    let post_mode = params.lspace.w;
    if post_mode >= 1.5 {
        out = vec3<f32>(
            srgb_encode_channel(out.x),
            srgb_encode_channel(out.y),
            srgb_encode_channel(out.z),
        );
    } else if post_mode >= 0.5 {
        out = clamp(out, vec3<f32>(0.0), vec3<f32>(1.0));
    }
    return out;
}

@group(0) @binding(2) var<storage, read_write> img: array<f32>;  // [H*W*3]
@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let pixel_idx = gid.x;
    if pixel_idx >= params.n_pixels {
        return;
    }
    if pixel_idx >= arrayLength(&img) / 3u { return; }
    let base = pixel_idx * 3u;
    let rgb = vec3<f32>(img[base], img[base + 1u], img[base + 2u]);
    let out = gamut_map(rgb);
    img[base] = out.x;
    img[base + 1u] = out.y;
    img[base + 2u] = out.z;
}
