// Paired with density_curve_interp.wgsl. Fuses film density curve lookup with
// DIR coupler matmul so log_raw feeds directly into buf_correction without
// writing or re-reading an intermediate density_cmy plane.
struct DirMatmulUniform {
    n_pixels: u32,
    positive: u32,
    _pad0: u32,
    _pad1: u32,
    density_max: vec4<f32>,
    m_row0: vec4<f32>,
    m_row1: vec4<f32>,
    m_row2: vec4<f32>,
}

@group(0) @binding(5) var<uniform> dir_params: DirMatmulUniform;

@compute @workgroup_size(256)
fn density_dir_matmul(@builtin(global_invocation_id) gid: vec3<u32>) {
    let idx = gid.x;
    if idx >= dir_params.n_pixels { return; }
    if idx >= min(arrayLength(&log_raw), arrayLength(&output)) / 3u { return; }
    let base = idx * 3u;
    density_dir_correction(base, vec3<f32>(log_raw[base], log_raw[base+1u], log_raw[base+2u]));
}

fn density_dir_correction(base: u32, exposure: vec3<f32>) {
    var silver = vec3<f32>(
        interp_channel(exposure.x, params.gamma_inv.x, 0u),
        interp_channel(exposure.y, params.gamma_inv.y, 1u),
        interp_channel(exposure.z, params.gamma_inv.z, 2u),
    );
    if dir_params.positive != 0u {
        silver = dir_params.density_max.xyz - silver;
    }
    output[base] = silver.x * dir_params.m_row0.x + silver.y * dir_params.m_row1.x + silver.z * dir_params.m_row2.x;
    output[base + 1u] = silver.x * dir_params.m_row0.y + silver.y * dir_params.m_row1.y + silver.z * dir_params.m_row2.y;
    output[base + 2u] = silver.x * dir_params.m_row0.z + silver.y * dir_params.m_row1.z + silver.z * dir_params.m_row2.z;
}
