// Paired with density_curve_interp.wgsl. Evaluates film density curve only
// across a compact rectangular window [ox, oy, cw, ch], eliminating full-tile
// copy + full-tile interp + PACK_DENSITY on no-DIR FilmLog exports.
@group(0) @binding(5) var<uniform> pack_region: vec4<u32>; // start, src_w, out_w, count

@compute @workgroup_size(256)
fn density_curve_pack(@builtin(global_invocation_id) gid: vec3<u32>) {
    let i = gid.x;
    if i >= pack_region.w { return; }
    let j = pack_region.x + (i / pack_region.z) * pack_region.y + (i % pack_region.z);
    let src_base = j * 3u;
    let dst_base = i * 3u;
    output[dst_base] = interp_channel(log_raw[src_base], params.gamma_inv.x, 0u);
    output[dst_base + 1u] = interp_channel(log_raw[src_base + 1u], params.gamma_inv.y, 1u);
    output[dst_base + 2u] = interp_channel(log_raw[src_base + 2u], params.gamma_inv.z, 2u);
}
