// Bounded RGB Gaussian FIR. Each 128-thread workgroup covers 32x16
// outputs, including partial groups. Four adjacent results keep independent
// f32 sums in the same tap order as gaussian_blur_h/v. Shift *samples*, never
// weights or partial sums: N taps now need N + 3 RGB reads instead of 4N.
// Uses a branchless interior fast path (zero clamps/multiplies per tap, zero
// LDS or barrier overhead so Adreno 830 runs at full wave occupancy while
// broadcasting uniform kernel_buf[k] via L1/UCHE).
struct Params {
    width: u32,
    height: u32,
    radius: u32,
    origin_xy: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> input: array<f32>;
@group(0) @binding(2) var<storage, read> kernel_buf: array<f32>;
@group(0) @binding(3) var<storage, read_write> output: array<f32>;

fn load_rgb(base: u32, stride: u32, pos: i32, end: i32) -> vec3<f32> {
    let i = (base + stride * u32(clamp(pos, 0i, end))) * 3u;
    return vec3<f32>(input[i], input[i + 1u], input[i + 2u]);
}

fn store_rgb(pixel: u32, value: vec3<f32>) {
    let i = pixel * 3u;
    // The vertical reflection variant appends the unmodified bounce
    // weight and clear flag beyond the last FIR tap. The horizontal pass
    // never reads this suffix. Preserve multiply, then add, in bounce order.
    var out = value;
    if ACCUMULATE {
        let k = 2u * params.radius + 1u;
        out = kernel_buf[k] * value;
        if kernel_buf[k + 1u] == 0.0 {
            out = vec3<f32>(output[i], output[i + 1u], output[i + 2u]) + out;
        }
    }
    output[i] = out.x;
    output[i + 1u] = out.y;
    output[i + 2u] = out.z;
}

@compute @workgroup_size(WG_X, WG_Y)
fn main(@builtin(global_invocation_id) gid: vec3<u32>) {
    // Validate all three *bound ranges* once, before any indexed access.
    // The common dimensions fit 16 bits, so the product cannot wrap. Use
    // division only for panoramas. The two extra words belong exclusively
    // to the fused vertical variant. Keep these guards in sync with the
    // module allowlist and its safety proof in create_compute_shader.
    let w = params.width;
    let h = params.height;
    if w == 0u || h == 0u || params.radius > 256u { return; }
    let available = min(arrayLength(&input), arrayLength(&output)) / 3u;
    if (w | h) <= 65535u {
        if w * h > available { return; }
    } else {
        if w > available / h { return; }
    }
    let required = 2u * params.radius + 1u + select(0u, 2u, ACCUMULATE);
    if arrayLength(&kernel_buf) < required { return; }

    let left = params.origin_xy & 65535u;
    let top = params.origin_xy >> 16u;
    let x = left + gid.x * select(1u, 4u, HORIZONTAL);
    let y = top - select(0u, min(top, params.radius), HORIZONTAL)
          + gid.y * select(4u, 1u, HORIZONTAL);
    if x >= params.width || y >= params.height { return; }

    let base = select(x, y * params.width, HORIZONTAL);
    let stride = select(params.width, 1u, HORIZONTAL);
    let extent = select(params.height, params.width, HORIZONTAL);
    let index = select(y, x, HORIZONTAL);
    let kernel_size = 2u * params.radius + 1u;
    var s0 = vec3<f32>(0.0);
    var s1 = vec3<f32>(0.0);
    var s2 = vec3<f32>(0.0);
    var s3 = vec3<f32>(0.0);

    if index >= params.radius && index + 3u + params.radius < extent {
        let step = stride * 3u;
        var src_idx = (base + stride * (index - params.radius)) * 3u;
        var a = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
        var b = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
        var c = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
        var k = 0u;
        let taps4 = kernel_size & 0xfffffffcu;
        for (; k < taps4; k += 4u) {
            let w0 = kernel_buf[k];
            let w1 = kernel_buf[k + 1u];
            let w2 = kernel_buf[k + 2u];
            let w3 = kernel_buf[k + 3u];
            let d = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
            s0 += w0 * a; s1 += w0 * b; s2 += w0 * c; s3 += w0 * d;
            a = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
            s0 += w1 * b; s1 += w1 * c; s2 += w1 * d; s3 += w1 * a;
            b = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
            s0 += w2 * c; s1 += w2 * d; s2 += w2 * a; s3 += w2 * b;
            c = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]); src_idx += step;
            s0 += w3 * d; s1 += w3 * a; s2 += w3 * b; s3 += w3 * c;
        }
        for (; k < kernel_size; k++) {
            let d = vec3<f32>(input[src_idx], input[src_idx + 1u], input[src_idx + 2u]);
            src_idx += step;
            let w = kernel_buf[k];
            s0 += w * a;
            s1 += w * b;
            s2 += w * c;
            s3 += w * d;
            a = b;
            b = c;
            c = d;
        }
    } else {
        let start = i32(index) - i32(params.radius);
        let end = i32(extent) - 1i;
        var a = load_rgb(base, stride, start, end);
        var b = load_rgb(base, stride, start + 1i, end);
        var c = load_rgb(base, stride, start + 2i, end);
        for (var k = 0u; k < kernel_size; k++) {
            let d = load_rgb(base, stride, start + i32(k) + 3i, end);
            let w = kernel_buf[k];
            s0 += w * a;
            s1 += w * b;
            s2 += w * c;
            s3 += w * d;
            a = b;
            b = c;
            c = d;
        }
    }

    let pixel = y * params.width + x;
    store_rgb(pixel, s0);
    if index + 1u < extent { store_rgb(pixel + stride, s1); }
    if index + 2u < extent { store_rgb(pixel + 2u * stride, s2); }
    if index + 3u < extent { store_rgb(pixel + 3u * stride, s3); }
}
