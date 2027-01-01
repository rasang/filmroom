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
    tent: u32,
    mode: u32, // 0 reconstruct, 1 start a mixture, 2 add to it
    scale: f32,
    input_offset: u32, // reduced source retained across taps of the same mixture
    pad1: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read_write> dst: array<f32>;

// Extra cells on the tent grid replicate the raw first/last sample, so
// the following Gaussian clamp cannot extend the mixed edge cell.
fn tent_start(i: u32, n: u32, extent: u32, phase: u32, d: u32) -> i32 {
    if i == 0u { return -2 * i32(d); }
    if i + 1u == n { return i32(extent); }
    return i32((i - 1u) * d) - i32(phase) - i32(d / 2u);
}

@compute @workgroup_size(16, 16)
fn main(@builtin(global_invocation_id) id: vec3<u32>) {
    let x = id.x + params.offset_x;
    let y = id.y + params.offset_y;
    let first_channel = select(params.channel, 0u, params.channel == 3u);
    let last_channel = min(params.channel + 1u, 3u);
    if params.expand != 0u {
        if x >= params.width || y >= params.height { return; }
        let d = f32(params.factor);
        let fx = clamp((f32(x + params.phase_x) + 0.5) / d - 0.5 + f32(params.tent),
                       0.0, f32(params.small_width - 1u));
        let fy = clamp((f32(y + params.phase_y) + 0.5) / d - 0.5 + f32(params.tent),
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
            let i = (y * params.width + x) * 3u + c;
            let value = top * (1.0 - wy) + bottom * wy;
            if params.mode == 2u {
                dst[i] += params.scale * value;
            } else if params.mode == 1u {
                dst[i] = params.scale * value;
            } else {
                dst[i] = value;
            }
        }
        return;
    }

    if x >= params.small_width || y >= params.small_height { return; }
    let d = params.factor;
    if params.tent != 0u {
        let sx = tent_start(x, params.small_width, params.width, params.phase_x, d);
        let sy = tent_start(y, params.small_height, params.height, params.phase_y, d);
        var weighted = vec3<f32>(0.0);
        for (var j = 0u; j < 2u * d; j++) {
            let py = u32(clamp(sy + i32(j), 0, i32(params.height) - 1));
            let wy = f32(min(j, 2u * d - 1u - j)) + 0.5;
            var row_sum = vec3<f32>(0.0);
            for (var i = 0u; i < 2u * d; i++) {
                let px = u32(clamp(sx + i32(i), 0, i32(params.width) - 1));
                let k = (py * params.width + px) * 3u;
                let wx = f32(min(i, 2u * d - 1u - i)) + 0.5;
                row_sum += vec3<f32>(src[k], src[k+1u], src[k+2u]) * wx;
            }
            weighted += row_sum * wy;
        }
        let idx = params.input_offset + (y * params.small_width + x) * 3u;
        let out_rgb = weighted / f32(d * d * d * d);
        dst[idx] = out_rgb.x;
        dst[idx + 1u] = out_rgb.y;
        dst[idx + 2u] = out_rgb.z;
        return;
    }
    let x0 = max(x * d, params.phase_x) - params.phase_x;
    let y0 = max(y * d, params.phase_y) - params.phase_y;
    let x1 = min((x + 1u) * d, params.width + params.phase_x) - params.phase_x;
    let y1 = min((y + 1u) * d, params.height + params.phase_y) - params.phase_y;
    let scale = 1.0 / f32((x1 - x0) * (y1 - y0));
    if params.channel == 3u {
        // Use one row walk with three independent sums. Float addition
        // retains its row-major order for each channel.
        var rgb = vec3<f32>(0.0);
        for (var row = y0; row < y1; row++) {
            var k = (row * params.width + x0) * 3u;
            for (var col = x0; col < x1; col++) {
                rgb += vec3<f32>(src[k], src[k + 1u], src[k + 2u]);
                k += 3u;
            }
        }
        let base = params.input_offset + (y * params.small_width + x) * 3u;
        dst[base] = rgb.x * scale;
        dst[base + 1u] = rgb.y * scale;
        dst[base + 2u] = rgb.z * scale;
        return;
    }
    for (var c = first_channel; c < last_channel; c++) {
        var sum = 0.0;
        for (var row = y0; row < y1; row++) {
            for (var col = x0; col < x1; col++) {
                sum += src[(row * params.width + col) * 3u + c];
            }
        }
        dst[params.input_offset + (y * params.small_width + x) * 3u + c] = sum * scale;
    }
}
