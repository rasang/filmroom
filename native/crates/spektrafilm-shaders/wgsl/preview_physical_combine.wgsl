// Fused physical back-reflection upsample, weighted accumulation, linear
// blend with ScatteredRaw, optional renormalization, and log10 transform for
// batched wide preview blocks. Matches wide_preview::Interpolation + log10_inplace.
struct TermDesc {
    out_offset: u32,
    target_x: u32,
    target_y: u32,
    target_w: u32,
    grid_w: u32,
    grid_h: u32,
    d: u32,
    channel: u32,
    weight: f32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
}

struct CombineParams {
    cell_x: u32,
    cell_y: u32,
    cell_w: u32,
    cell_h: u32,
    raw_offset: u32,
    n_terms: u32,
    normalize: u32,
    linear_output: u32,
    scale: vec4<f32>,
    norm: vec4<f32>,
    // Optional per-channel (in_offset, stride_w, crop_x, crop_y) when raw_offset == 0xffffffffu.
    raw_planes: array<vec4<u32>, 3>,
}

@group(0) @binding(0) var<uniform> cp: CombineParams;
@group(0) @binding(1) var<storage, read> in_buf: array<f32>;
@group(0) @binding(2) var<storage, read> terms_out: array<f32>;
@group(0) @binding(3) var<storage, read> descs: array<TermDesc>;
@group(0) @binding(4) var<storage, read_write> final_buf: array<f32>;

fn is_nonfinite(x: f32) -> bool {
    return (bitcast<u32>(x) & 0x7f800000u) == 0x7f800000u;
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    let total = cp.cell_w * cp.cell_h;
    if idx >= total {
        return;
    }
    let lx = idx % cp.cell_w;
    let ly = idx / cp.cell_w;
    let gx = cp.cell_x + lx;
    let gy = cp.cell_y + ly;

    let gx_half = f32(gx) + 0.5;
    let gy_half = f32(gy) + 0.5;
    var s0: f32 = 0.0;
    var s1: f32 = 0.0;
    var s2: f32 = 0.0;
    var bad: bool = false;
    var prev_d = 0u;
    var prev_gw = 0u;
    var prev_gh = 0u;
    var prev_tx = 0u;
    var prev_ty = 0u;
    var lx0 = 0u;
    var lx1 = 0u;
    var ly0 = 0u;
    var ly1 = 0u;
    var wx = 0.0;
    var wy = 0.0;
    var owx = 1.0;
    var owy = 1.0;

    for (var t = 0u; t < cp.n_terms; t = t + 1u) {
        let td = descs[t];
        var val: f32;
        if td.d == 1u {
            val = terms_out[td.out_offset + ly * td.target_w + lx];
        } else {
            if td.d != prev_d || td.grid_w != prev_gw || td.grid_h != prev_gh
                || td.target_x != prev_tx || td.target_y != prev_ty
            {
                let df = f32(td.d);
                let max_x = f32(td.grid_w - 1u);
                let max_y = f32(td.grid_h - 1u);
                let px = clamp(gx_half / df - 0.5, 0.0, max_x);
                let ix = min(u32(px), td.grid_w - 1u);
                lx0 = ix - td.target_x;
                lx1 = min(ix + 1u, td.grid_w - 1u) - td.target_x;
                wx = px - f32(ix);
                owx = 1.0 - wx;

                let py = clamp(gy_half / df - 0.5, 0.0, max_y);
                let iy = min(u32(py), td.grid_h - 1u);
                ly0 = iy - td.target_y;
                ly1 = min(iy + 1u, td.grid_h - 1u) - td.target_y;
                wy = py - f32(iy);
                owy = 1.0 - wy;

                prev_d = td.d;
                prev_gw = td.grid_w;
                prev_gh = td.grid_h;
                prev_tx = td.target_x;
                prev_ty = td.target_y;
            }

            let r0 = td.out_offset + ly0 * td.target_w;
            let r1 = td.out_offset + ly1 * td.target_w;
            let a = terms_out[r0 + lx0] * owx + terms_out[r0 + lx1] * wx;
            let b = terms_out[r1 + lx0] * owx + terms_out[r1 + lx1] * wx;
            val = a * owy + b * wy;
        }
        if is_nonfinite(val) {
            bad = true;
        }
        let contrib = td.weight * val;
        if td.channel == 0u {
            s0 = s0 + contrib;
        } else if td.channel == 1u {
            s1 = s1 + contrib;
        } else {
            s2 = s2 + contrib;
        }
    }

    if is_nonfinite(s0) || is_nonfinite(s1) || is_nonfinite(s2) {
        bad = true;
    }
    let c0 = max(s0, 0.0);
    let c1 = max(s1, 0.0);
    let c2 = max(s2, 0.0);

    let base = idx * 3u;
    var r0: f32;
    var r1: f32;
    var r2: f32;
    if cp.raw_offset == 0xffffffffu {
        let p0 = cp.raw_planes[0];
        let p1 = cp.raw_planes[1];
        let p2 = cp.raw_planes[2];
        r0 = in_buf[p0.x + (p0.w + ly) * p0.y + (p0.z + lx)];
        r1 = in_buf[p1.x + (p1.w + ly) * p1.y + (p1.z + lx)];
        r2 = in_buf[p2.x + (p2.w + ly) * p2.y + (p2.z + lx)];
    } else {
        let rbase = cp.raw_offset + base;
        r0 = in_buf[rbase];
        r1 = in_buf[rbase + 1u];
        r2 = in_buf[rbase + 2u];
    }
    var v0 = r0 + cp.scale.x * c0;
    var v1 = r1 + cp.scale.y * c1;
    var v2 = r2 + cp.scale.z * c2;
    if cp.normalize != 0u {
        v0 = v0 * cp.norm.x;
        v1 = v1 * cp.norm.y;
        v2 = v2 * cp.norm.z;
    }
    if is_nonfinite(r0) || is_nonfinite(r1) || is_nonfinite(r2)
        || is_nonfinite(v0) || is_nonfinite(v1) || is_nonfinite(v2) {
        bad = true;
    }

    let qnan = bitcast<f32>(0x7fc00000u);
    if cp.linear_output != 0u {
        final_buf[base] = select(v0, qnan, bad);
        final_buf[base + 1u] = select(v1, qnan, bad);
        final_buf[base + 2u] = select(v2, qnan, bad);
        return;
    }
    let log10_inv = 1.0 / log(10.0);
    let e0 = max(v0, 1e-10);
    let e1 = max(v1, 1e-10);
    let e2 = max(v2, 1e-10);
    final_buf[base] = select(log(e0) * log10_inv, qnan, bad);
    final_buf[base + 1u] = select(log(e1) * log10_inv, qnan, bad);
    final_buf[base + 2u] = select(log(e2) * log10_inv, qnan, bad);
}
