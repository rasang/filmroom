// The same monotone slopes as spektrafilm_math::pchip3d. A separate pass
// reads the finished log samples, so no invocation races a neighbour.
// Each channel packs (value, dx, dy, dz) into one aligned load.
struct Grid { n: u32, count: u32, pad0: u32, pad1: u32 }
struct Node { r: vec4<f32>, g: vec4<f32>, b: vec4<f32> }
@group(0) @binding(0) var<uniform> grid: Grid;
@group(0) @binding(1) var<storage, read> samples: array<f32>;
@group(0) @binding(2) var<storage, read_write> nodes: array<Node>;

fn read_value(i: u32) -> vec3<f32> {
    let j = i * 3u;
    return vec3<f32>(samples[j], samples[j + 1u], samples[j + 2u]);
}

fn endpoint(a: vec3<f32>, b: vec3<f32>) -> vec3<f32> {
    let slope = 0.5 * (3.0 * a - b);
    let limited = select(slope, 3.0 * a, (a * b < vec3<f32>(0.0)) & (abs(slope) > abs(3.0 * a)));
    return select(vec3<f32>(0.0), limited, slope * a > vec3<f32>(0.0));
}

fn slope(i: u32, stride: u32, v: vec3<f32>) -> vec3<f32> {
    let t = (i / stride) % grid.n;
    if t == 0u {
        let next = read_value(i + stride);
        return endpoint(next - v, read_value(i + 2u * stride) - next);
    }
    if t == grid.n - 1u {
        let prev = read_value(i - stride);
        return endpoint(v - prev, prev - read_value(i - 2u * stride));
    }
    let a = v - read_value(i - stride);
    let b = read_value(i + stride) - v;
    let ok = a * b > vec3<f32>(0.0);
    let safe = select(vec3<f32>(1.0), a + b, ok);
    return select(vec3<f32>(0.0), 2.0 * a * b / safe, ok);
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= grid.count { return; }
    if grid.n < 3u || grid.n > 33u || grid.n * grid.n * grid.n != grid.count { return; }
    if grid.count > arrayLength(&samples) / 3u || i >= arrayLength(&nodes) { return; }
    let v = read_value(i);
    let mx = slope(i, grid.n * grid.n, v);
    let my = slope(i, grid.n, v);
    let mz = slope(i, 1u, v);
    let rows = transpose(mat4x3<f32>(v, mx, my, mz));
    nodes[i] = Node(rows[0], rows[1], rows[2]);
}
