// Same kernel and boundary rules as halation_axis.wgsl. All taps read
// the padded plane, but only the requested axis interval is dispatched.
struct Params {
    width:u32, height:u32, radius:u32, horizontal:u32,
    reflect_edges:u32, offset:u32, out_width:u32, out_height:u32,
    first:u32, count:u32, _pad0:u32, _pad1:u32,
}
@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read> weights: array<f32>;
@group(0) @binding(3) var<storage, read_write> dst: array<f32>;

fn boundary(i:i32, n:i32)->u32 {
    if p.reflect_edges == 0u { return u32(clamp(i,0i,n-1i)); }
    var folded=i % (2i*n);
    if folded<0i { folded += 2i*n; }
    if folded>=n { folded=2i*n-1i-folded; }
    return u32(folded);
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid:vec3<u32>) {
    if gid.x >= p.count { return; }
    let pixel = p.first + gid.x;
    if pixel >= p.out_width * p.out_height { return; }
    let horizontal = p.horizontal != 0u;
    let x = pixel % p.out_width + select(0u, p.offset, horizontal);
    let y = pixel / p.out_width + select(p.offset, 0u, horizontal);
    let axis = select(y, x, horizontal);
    let extent = select(p.height, p.width, horizontal);
    let stride = select(p.width, 1u, horizontal);
    let taps = 2u * p.radius + 1u;
    var sum = 0.0;
    if axis >= p.radius && axis + p.radius < extent {
        // Almost all consumed outputs have full support. The only indexing
        // inside the loop is a stride increment. Keep the original tap order.
        var index = y * p.width + x - p.radius * stride;
        for (var k = 0u; k < taps; k++) {
            sum += weights[k] * src[index];
            index += stride;
        }
    } else {
        let base = select(x, y * p.width, horizontal);
        for (var k = 0u; k < taps; k++) {
            let d = i32(k) - i32(p.radius);
            let index = base + boundary(i32(axis) + d, i32(extent)) * stride;
            sum += weights[k] * src[index];
        }
    }
    dst[pixel] = sum;
}
