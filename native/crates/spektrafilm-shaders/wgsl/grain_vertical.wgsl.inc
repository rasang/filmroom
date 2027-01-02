// Vertical grain FIR inside the first optical lookup. All 128 lanes load
// their 16x8 region and halo before any may exit, including cropped edges.
// The largest admitted support is 7 px on each side (5.5 KiB per group).
struct GrainVertical {
    width: u32, height: u32, radius: u32, _pad: u32,
    rect: vec4<u32>,
    weights: array<vec4<f32>, 4>,
}
@group(0) @binding(GRAIN_SLOT) var<uniform> grain_v: GrainVertical;
var<workgroup> strip: array<vec3<f32>, 352>;

fn vertical_density(gid: vec3<u32>) -> vec3<f32> {
    let x = gid.x & 15u;
    let y = gid.y & 7u;
    let radius = grain_v.radius;
    let col = min(grain_v.rect.x + gid.x, grain_v.width - 1u);
    let row0 = grain_v.rect.y + gid.y - y;
    let row_max = i32(grain_v.height) - 1;
    for (var r = y; r < 8u + 2u * radius; r += 8u) {
        let row = u32(clamp(i32(row0 + r) - i32(radius), 0, row_max));
        let a = (row * grain_v.width + col) * 3u;
        strip[r * 16u + x] = vec3<f32>(source[a], source[a+1u], source[a+2u]);
    }
    workgroupBarrier();
    var sum = vec3<f32>(0.0);
    for (var k = 0u; k <= 2u * radius; k++) {
        sum += grain_v.weights[k / 4u][k & 3u] * strip[(y + k) * 16u + x];
    }
    return sum;
}
