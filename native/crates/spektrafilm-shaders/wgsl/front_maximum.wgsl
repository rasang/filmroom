// Maximum exposure in each box, never its average. Keep the RGB layout
// of the existing front readback. A non-finite sample invalidates the
// whole pass, even if a later max could otherwise conceal it.
struct Params {
    in_w: u32,
    in_h: u32,
    out_w: u32,
    out_h: u32,
    factor: u32,
    _p0: u32,
    _p1: u32,
    _p2: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> input: array<f32>;
@group(0) @binding(2) var<storage, read_write> output: array<f32>;

@compute @workgroup_size(16, 16)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    if params.in_h == 0u || params.out_h == 0u { return; }
    if params.in_w > (arrayLength(&input) / 3u) / params.in_h { return; }
    if params.out_w > (arrayLength(&output) / 3u) / params.out_h { return; }
    let sx = gid.x;
    let sy = gid.y;
    if sx >= params.out_w || sy >= params.out_h {
        return;
    }
    let x0 = sx * params.factor;
    let y0 = sy * params.factor;
    let x1 = min(x0 + params.factor, params.in_w);
    let y1 = min(y0 + params.factor, params.in_h);

    var acc = vec3<f32>(0.0, 0.0, 0.0);
    for (var yy = y0; yy < y1; yy++) {
        for (var xx = x0; xx < x1; xx++) {
            let i = (yy * params.in_w + xx) * 3u;
            let v = vec3<f32>(input[i], input[i + 1u], input[i + 2u]);
            if any((bitcast<vec3<u32>>(v) & vec3<u32>(0x7f800000u)) == vec3<u32>(0x7f800000u)) {
                let o = (sy * params.out_w + sx) * 3u;
                // A valid maximum starts at zero. Use a finite sentinel even
                // on devices that canonicalize or flush non-finite writes.
                output[o] = -1.0;
                output[o + 1u] = 0.0;
                output[o + 2u] = 0.0;
                return;
            }
            acc = max(acc, v);
        }
    }
    let offset = (sy * params.out_w + sx) * 3u;
    output[offset] = acc.x;
    output[offset + 1u] = acc.y;
    output[offset + 2u] = acc.z;
}
