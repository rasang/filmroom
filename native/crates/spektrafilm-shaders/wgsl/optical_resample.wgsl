// Resample one spatial component on a grid anchored to the whole image.
// An expanded tile may intersect partial cells at its outer edges. Its
// output core reads full cells except at the actual image boundary.
struct Params {
    width: u32,
    height: u32,
    small_width: u32,
    small_height: u32,
    phase_x: u32,
    phase_y: u32,
    factor: u32,
    channel: u32, // 3 selects all three channels
    expand: u32,
    offset_x: u32,
    offset_y: u32,
    _p2: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read_write> dst: array<f32>;

@compute @workgroup_size(16, 16)
fn main(@builtin(global_invocation_id) id: vec3<u32>) {
    let x = id.x + params.offset_x;
    let y = id.y + params.offset_y;
    let first_channel = select(params.channel, 0u, params.channel == 3u);
    let last_channel = min(params.channel + 1u, 3u);
    if params.expand != 0u {
        if x >= params.width || y >= params.height { return; }
        let d = f32(params.factor);
        let fx = clamp((f32(x + params.phase_x) + 0.5) / d - 0.5,
                       0.0, f32(params.small_width - 1u));
        let fy = clamp((f32(y + params.phase_y) + 0.5) / d - 0.5,
                       0.0, f32(params.small_height - 1u));
        let x0 = u32(floor(fx));
        let y0 = u32(floor(fy));
        let x1 = min(x0 + 1u, params.small_width - 1u);
        let y1 = min(y0 + 1u, params.small_height - 1u);
        let wx = fx - f32(x0);
        let wy = fy - f32(y0);
        for (var c = first_channel; c < last_channel; c++) {
            let top = src[(y0 * params.small_width + x0) * 3u + c] * (1.0 - wx)
                    + src[(y0 * params.small_width + x1) * 3u + c] * wx;
            let bottom = src[(y1 * params.small_width + x0) * 3u + c] * (1.0 - wx)
                       + src[(y1 * params.small_width + x1) * 3u + c] * wx;
            dst[(y * params.width + x) * 3u + c] = top * (1.0 - wy) + bottom * wy;
        }
        return;
    }

    if x >= params.small_width || y >= params.small_height { return; }
    let d = params.factor;
    let x0 = max(x * d, params.phase_x) - params.phase_x;
    let y0 = max(y * d, params.phase_y) - params.phase_y;
    let x1 = min((x + 1u) * d, params.width + params.phase_x) - params.phase_x;
    let y1 = min((y + 1u) * d, params.height + params.phase_y) - params.phase_y;
    let scale = 1.0 / f32((x1 - x0) * (y1 - y0));
    for (var c = first_channel; c < last_channel; c++) {
        var sum = 0.0;
        for (var row = y0; row < y1; row++) {
            for (var col = x0; col < x1; col++) {
                sum += src[(row * params.width + col) * 3u + c];
            }
        }
        dst[(y * params.small_width + x) * 3u + c] = sum * scale;
    }
}
