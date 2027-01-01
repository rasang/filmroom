// Adjacent outputs share a rolling four-sample window. Each lane visits
// the same scalar weights in order, without combining symmetric taps.
// Supports both full-width and cropped aligned horizontal windows.
// Interior lanes run a low-VGPR branchless rolling loop with zero LDS cost
// so Adreno 830 maintains full wave occupancy and L1/UCHE weight broadcast.
struct Params {
    width:u32, height:u32, radius:u32, horizontal:u32,
    reflect_edges:u32, offset:u32, out_width:u32, out_height:u32,
    first:u32, count:u32, _pad0:u32, _pad1:u32,
}
@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read> weights: array<f32>;
@group(0) @binding(3) var<storage, read_write> dst: array<vec4<f32>>;

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid:vec3<u32>) {
    if gid.x >= (p.count >> 2u) { return; }
    let pixel = p.first + 4u * gid.x;
    let out_row = pixel / p.out_width;
    let out_x = pixel % p.out_width;
    let x = out_x + p.offset;
    let src_row = out_row * p.width;
    let taps = 2u * p.radius + 1u;
    var sum = vec4<f32>(0.0);
    if x >= p.radius && x + 3u + p.radius < p.width {
        let base = src_row + x - p.radius;
        var s0 = src[base];
        var s1 = src[base + 1u];
        var s2 = src[base + 2u];
        var k = 0u;
        let taps4 = taps & 0xfffffffcu;
        for (; k < taps4; k += 4u) {
            let s3 = src[base + k + 3u];
            let s4 = src[base + k + 4u];
            let s5 = src[base + k + 5u];
            let s6 = src[base + k + 6u];
            let w0 = weights[k];
            let w1 = weights[k + 1u];
            let w2 = weights[k + 2u];
            let w3 = weights[k + 3u];
            sum += w0 * vec4<f32>(s0, s1, s2, s3);
            sum += w1 * vec4<f32>(s1, s2, s3, s4);
            sum += w2 * vec4<f32>(s2, s3, s4, s5);
            sum += w3 * vec4<f32>(s3, s4, s5, s6);
            s0 = s4;
            s1 = s5;
            s2 = s6;
        }
        for (; k < taps; k++) {
            let s3 = src[base + k + 3u];
            sum += weights[k] * vec4<f32>(s0, s1, s2, s3);
            s0 = s1;
            s1 = s2;
            s2 = s3;
        }
    } else {
        // Clamp every source coordinate, even when the kernel spans both
        // edges. Only the signed offset may be negative.
        let base = i32(x) - i32(p.radius);
        let last = i32(p.width) - 1i;
        var window = vec3<f32>(
            src[src_row + u32(clamp(base, 0i, last))],
            src[src_row + u32(clamp(base + 1i, 0i, last))],
            src[src_row + u32(clamp(base + 2i, 0i, last))]);
        for (var k = 0u; k < taps; k++) {
            let v = vec4<f32>(window, src[src_row + u32(clamp(base + i32(k) + 3i, 0i, last))]);
            sum += weights[k] * v;
            window = v.yzw;
        }
    }
    dst[pixel >> 2u] = sum;
}
