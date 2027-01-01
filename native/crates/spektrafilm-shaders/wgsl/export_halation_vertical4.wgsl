// Four adjacent rows x four adjacent columns of the scalar physical FIR.
// Width, first and count are validated multiples of four; every lane keeps
// its original tap order. Used above the clamp-edge threshold.
// Interior lanes run a low-VGPR branchless rolling loop with zero LDS cost
// so Adreno 830 maintains full wave occupancy and L1/UCHE weight broadcast.
struct Params {
    width:u32, height:u32, radius:u32, horizontal:u32,
    reflect_edges:u32, offset:u32, out_width:u32, out_height:u32,
    first:u32, count:u32, _pad0:u32, _pad1:u32,
}
@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> src: array<vec4<f32>>;
@group(0) @binding(2) var<storage, read> weights: array<f32>;
@group(0) @binding(3) var<storage, read_write> dst: array<vec4<f32>>;

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let stride = p.width >> 2u;
    let first_vec = p.first >> 2u;
    let count_vec = p.count >> 2u;
    if count_vec == 0u || stride == 0u || p.height == 0u { return; }
    let end_vec = first_vec + count_vec;
    let first_row = first_vec / stride;
    let last_row = (end_vec - 1u) / stride;
    let row_groups = (last_row - first_row + 1u + 3u) >> 2u;
    let total_lanes = row_groups * stride;
    if gid.x >= total_lanes { return; }

    let col = gid.x % stride;
    let rg = gid.x / stride;
    let r0 = first_row + (rg << 2u);
    let pix0 = r0 * stride + col;
    let pix1 = pix0 + stride;
    let pix2 = pix1 + stride;
    let pix3 = pix2 + stride;
    let v0 = pix0 >= first_vec && pix0 < end_vec;
    let v1 = pix1 >= first_vec && pix1 < end_vec;
    let v2 = pix2 >= first_vec && pix2 < end_vec;
    let v3 = pix3 >= first_vec && pix3 < end_vec;
    if !(v0 || v1 || v2 || v3) { return; }

    let row0 = r0 + p.offset;
    let taps = 2u * p.radius + 1u;
    var sum0 = vec4<f32>(0.0);
    var sum1 = vec4<f32>(0.0);
    var sum2 = vec4<f32>(0.0);
    var sum3 = vec4<f32>(0.0);

    if row0 >= p.radius && row0 + 3u + p.radius < p.height {
        var idx = (row0 - p.radius) * stride + col;
        var w0 = src[idx]; idx += stride;
        var w1 = src[idx]; idx += stride;
        var w2 = src[idx]; idx += stride;
        var k = 0u;
        let taps4 = taps & 0xfffffffcu;
        for (; k < taps4; k += 4u) {
            let wt0 = weights[k];
            let wt1 = weights[k + 1u];
            let wt2 = weights[k + 2u];
            let wt3 = weights[k + 3u];
            let w3 = src[idx]; idx += stride;
            sum0 += wt0 * w0; sum1 += wt0 * w1; sum2 += wt0 * w2; sum3 += wt0 * w3;
            w0 = src[idx]; idx += stride;
            sum0 += wt1 * w1; sum1 += wt1 * w2; sum2 += wt1 * w3; sum3 += wt1 * w0;
            w1 = src[idx]; idx += stride;
            sum0 += wt2 * w2; sum1 += wt2 * w3; sum2 += wt2 * w0; sum3 += wt2 * w1;
            w2 = src[idx]; idx += stride;
            sum0 += wt3 * w3; sum1 += wt3 * w0; sum2 += wt3 * w1; sum3 += wt3 * w2;
        }
        for (; k < taps; k++) {
            let w3 = src[idx]; idx += stride;
            let wk = weights[k];
            sum0 += wk * w0;
            sum1 += wk * w1;
            sum2 += wk * w2;
            sum3 += wk * w3;
            w0 = w1;
            w1 = w2;
            w2 = w3;
        }
    } else {
        let base = i32(row0) - i32(p.radius);
        let last = i32(p.height) - 1i;
        var w0 = src[u32(clamp(base, 0i, last)) * stride + col];
        var w1 = src[u32(clamp(base + 1i, 0i, last)) * stride + col];
        var w2 = src[u32(clamp(base + 2i, 0i, last)) * stride + col];
        for (var k = 0u; k < taps; k++) {
            let y = u32(clamp(base + i32(k) + 3i, 0i, last));
            let w3 = src[y * stride + col];
            let wk = weights[k];
            sum0 += wk * w0;
            sum1 += wk * w1;
            sum2 += wk * w2;
            sum3 += wk * w3;
            w0 = w1;
            w1 = w2;
            w2 = w3;
        }
    }
    if v0 { dst[pix0] = sum0; }
    if v1 { dst[pix1] = sum1; }
    if v2 { dst[pix2] = sum2; }
    if v3 { dst[pix3] = sum3; }
}
