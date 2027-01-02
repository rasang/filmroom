// Reduce a flat f32 buffer to per-workgroup maxima.
// Each workgroup covers 2048 input values: 256 threads x 8 values/thread.

struct Params {
    n_values: u32,
    _pad: vec3<u32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> input: array<f32>;
@group(0) @binding(2) var<storage, read_write> output: array<f32>;

var<workgroup> partial: array<f32, 256>;

// max() may discard a NaN operand. Preserve invalid input across reduction passes.
fn checked_max(a: f32, b: f32) -> f32 {
    let invalid = (bitcast<u32>(a) & 0x7f800000u) == 0x7f800000u ||
                  (bitcast<u32>(b) & 0x7f800000u) == 0x7f800000u;
    return select(max(a, b), bitcast<f32>(0x7fc00000u), invalid);
}

@compute @workgroup_size(256)
fn main(
    @builtin(workgroup_id) wid: vec3<u32>,
    @builtin(local_invocation_id) lid: vec3<u32>
) {
    let local = lid.x;
    let start = wid.x * 2048u;
    let end = min(start + 2048u, params.n_values);
    var m = -3.402823466e38;
    for (var idx = start + local; idx < end; idx += 256u) {
        m = checked_max(m, input[idx]);
    }
    partial[local] = m;
    workgroupBarrier();

    var stride = 128u;
    loop {
        if local < stride {
            partial[local] = checked_max(partial[local], partial[local + stride]);
        }
        workgroupBarrier();
        if stride == 1u {
            break;
        }
        stride = stride / 2u;
    }

    if local == 0u {
        output[wid.x] = partial[0];
    }
}
