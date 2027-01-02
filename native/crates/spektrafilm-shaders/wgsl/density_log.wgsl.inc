// The logarithm remains a sequence of independent f32 scalar operations.
// DIR needs the log plane later, so also write each thread's own RGB to B.
struct HaloLog {
    n_pixels: u32,
    renormalize: u32,
    _pad0: u32,
    _pad1: u32,
    scale: vec4<f32>,
    inv_factor: vec4<f32>,
}
@group(0) @binding(6) var<uniform> halo_log: HaloLog;
@group(0) @binding(7) var<storage, read> halo_sum: array<f32>;

fn log_density_raw(base: u32, halo: bool) -> vec3<f32> {
    var r = log_raw[base];
    var g = log_raw[base + 1u];
    var b = log_raw[base + 2u];
    if halo {
        let s = halo_log.scale.xyz;
        r = r + s.x * halo_sum[base];
        g = g + s.y * halo_sum[base + 1u];
        b = b + s.z * halo_sum[base + 2u];
        if halo_log.renormalize != 0u {
            r = r * halo_log.inv_factor.x;
            g = g * halo_log.inv_factor.y;
            b = b * halo_log.inv_factor.z;
        }
    }
    let log10_inv = 1.0 / log(10.0);
    return vec3<f32>(log(max(r, 1e-10)) * log10_inv,
                     log(max(g, 1e-10)) * log10_inv,
                     log(max(b, 1e-10)) * log10_inv);
}

@compute @workgroup_size(256)
fn halo_density_dir(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= dir_params.n_pixels { return; }
    if idx >= min(arrayLength(&log_raw), arrayLength(&output)) / 3u || idx >= arrayLength(&halo_sum) / 3u { return; }
    let base = idx * 3u;
    let exposure = log_density_raw(base, true);
    log_raw[base] = exposure.x;
    log_raw[base + 1u] = exposure.y;
    log_raw[base + 2u] = exposure.z;
    density_dir_correction(base, exposure);
}

@compute @workgroup_size(256)
fn raw_density_dir(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= dir_params.n_pixels { return; }
    if idx >= min(arrayLength(&log_raw), arrayLength(&output)) / 3u { return; }
    let base = idx * 3u;
    let log10_inv = 1.0 / log(10.0);
    let exposure = vec3<f32>(log(max(log_raw[base], 1e-10)) * log10_inv,
        log(max(log_raw[base + 1u], 1e-10)) * log10_inv,
        log(max(log_raw[base + 2u], 1e-10)) * log10_inv);
    log_raw[base] = exposure.x;
    log_raw[base + 1u] = exposure.y;
    log_raw[base + 2u] = exposure.z;
    density_dir_correction(base, exposure);
}

@compute @workgroup_size(256)
fn halo_density(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= halo_log.n_pixels { return; }
    if idx >= min(arrayLength(&log_raw), arrayLength(&output)) / 3u || idx >= arrayLength(&halo_sum) / 3u { return; }
    let base = idx * 3u;
    let exposure = log_density_raw(base, true);
    output[base] = interp_channel(exposure.x, params.gamma_inv.x, 0u);
    output[base + 1u] = interp_channel(exposure.y, params.gamma_inv.y, 1u);
    output[base + 2u] = interp_channel(exposure.z, params.gamma_inv.z, 2u);
}

@compute @workgroup_size(256)
fn raw_density(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= params.width * params.height { return; }
    if idx >= min(arrayLength(&log_raw), arrayLength(&output)) / 3u { return; }
    let base = idx * 3u;
    let log10_inv = 1.0 / log(10.0);
    let x = log(max(log_raw[base], 1e-10)) * log10_inv;
    let y = log(max(log_raw[base + 1u], 1e-10)) * log10_inv;
    let z = log(max(log_raw[base + 2u], 1e-10)) * log10_inv;
    output[base] = interp_channel(x, params.gamma_inv.x, 0u);
    output[base + 1u] = interp_channel(y, params.gamma_inv.y, 1u);
    output[base + 2u] = interp_channel(z, params.gamma_inv.z, 2u);
}
