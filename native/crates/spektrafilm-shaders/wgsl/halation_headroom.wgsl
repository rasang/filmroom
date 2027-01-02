// CineStill highlight headroom: legacy user boost first, then an RGB-shared
// gain gated by both scene-relative and middle-gray-relative exposure.
// One invocation owns a whole pixel, avoiding cross-channel read/write races.
struct Params {
    n_values: u32,
    boost_ev: f32,
    boost_range: f32,
    protect_ev: f32,
    headroom_ev: f32,
    headroom_from_ev: f32,
    headroom_to_ev: f32,
    _pad: f32,
}
@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> max_raw_buf: array<f32>;
@group(0) @binding(2) var<storage, read_write> data: array<f32>;

fn apply_boost(xv: f32, raw_x0: f32, max_raw: f32, a: f32, boost_scale: f32) -> f32 {
    if xv <= raw_x0 { return xv; }
    let dx = (xv - raw_x0) / max_raw;
    return xv + boost_scale * (exp(a * dx) - a * dx - 1.0);
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    if gid.x >= params.n_values / 3u { return; }
    if gid.x >= arrayLength(&data) / 3u || arrayLength(&max_raw_buf) == 0u { return; }
    let base = gid.x * 3u;
    let original_max = max_raw_buf[0];
    var rgb = vec3<f32>(data[base], data[base + 1u], data[base + 2u]);
    var frame_max = original_max;
    if params.boost_ev != 0.0 {
        if original_max <= 0.0 {
            rgb = vec3<f32>(0.0);
            frame_max = 0.0;
        } else {
            let raw_x0 = clamp(0.184 * exp2(params.protect_ev), 0.0, original_max);
            if raw_x0 != original_max {
                let a = pow(28.0, 1.0 - params.boost_range);
                let span = 1.0 - raw_x0 / original_max;
                let denom = exp(a * span) - a * span - 1.0;
                if denom > 0.0 {
                    let k = (exp2(params.boost_ev) - 1.0) / denom;
                    let boost_scale = k * original_max;
                    rgb = vec3<f32>(
                        apply_boost(rgb.x, raw_x0, original_max, a, boost_scale),
                        apply_boost(rgb.y, raw_x0, original_max, a, boost_scale),
                        apply_boost(rgb.z, raw_x0, original_max, a, boost_scale),
                    );
                    frame_max = apply_boost(original_max, raw_x0, original_max, a, boost_scale);
                }
            }
        }
    }
    let pixel_max = max(rgb.x, max(rgb.y, rgb.z));
    var gain = 1.0;
    if pixel_max > 0.0 && frame_max > 0.0 {
        let relative_gate = smoothstep(-1.0, -0.25, log2(pixel_max / frame_max));
        let absolute_gate = smoothstep(params.headroom_from_ev, params.headroom_to_ev, log2(pixel_max / 0.184));
        gain = exp2(params.headroom_ev * relative_gate * absolute_gate);
    }
    data[base] = rgb.x * gain;
    data[base + 1u] = rgb.y * gain;
    data[base + 2u] = rgb.z * gain;
}
