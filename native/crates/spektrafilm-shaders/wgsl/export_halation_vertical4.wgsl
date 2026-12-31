// Four adjacent columns of the scalar physical FIR. Width, first and count
// are validated multiples of four; every lane keeps its original tap order.
// This specialization is used only above the clamp-edge threshold.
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
fn main(@builtin(global_invocation_id) gid:vec3<u32>) {
    if gid.x >= (p.count >> 2u) { return; }
    let pixel = (p.first >> 2u) + gid.x;
    let stride = p.width >> 2u;
    let row = pixel / stride + p.offset;
    let taps = 2u * p.radius + 1u;
    var sum = vec4<f32>(0.0);
    if row >= p.radius && row + p.radius < p.height {
        var index = pixel + p.offset * stride - p.radius * stride;
        for (var k = 0u; k < taps; k++) {
            sum += weights[k] * src[index];
            index += stride;
        }
    } else {
        let x = pixel % stride;
        let base = i32(row) - i32(p.radius);
        for (var k = 0u; k < taps; k++) {
            let y = u32(clamp(base + i32(k), 0i, i32(p.height) - 1i));
            sum += weights[k] * src[y * stride + x];
        }
    }
    dst[pixel] = sum;
}
