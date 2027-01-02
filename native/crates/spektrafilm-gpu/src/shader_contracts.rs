//! Audited WGSL entry points eligible for the Adreno release fast path.
//!
//! A match is against the complete static shader source, including every
//! entry point. No external shader, caller-selected layout or generic
//! category (e.g. "all pointwise") may opt itself in. Host dimensions
//! determine the logical image, even for extended capture buffers. The
//! checks inside the shader use the *bound* length as an independent upper
//! bound before any dynamic storage access. Retain wgpu's loop protection.
use super::{
    DIR_DENSITY_MATMUL_WGSL, DIR_FINISH_WGSL, FILM_DENSITY_PACK_WGSL, ORIGINAL_FIR_ACCUMULATE,
    ORIGINAL_FIR_H, ORIGINAL_FIR_V, PACK_DENSITY, density_raw_source,
};

macro_rules! modules {
    ($($name:literal),+ $(,)?) => {
        &[$(($name, include_str!(concat!("../../spektrafilm-shaders/wgsl/", $name, ".wgsl")))),+]
    };
}

// i < len/3 proves 3*i + c is representable and in range for c in 0..3.
// Where the shader has only one scalar channel it checks i < len instead.
// Uniform vectors use literal lanes, loops limited to 3, or channel < 3.
// All reduction scalars have their own length guard, including index 0.
const POINT: &[(&str, &str)] = modules![
    "add_scaled", "add_scaled_per_channel", "cctf_decode_srgb", "cctf_encode_srgb",
    "colorspace_convert", "dir_matmul", "glare_apply", "glare_gen", "grain_clump_apply",
    "grain_clump_gen", "halation_accumulate", "halation_final_add", "halation_finish_log",
    "halation_headroom", "halation_renormalize", "highlight_boost", "linear_to_log10_outer",
    "log10_inplace", "log_to_linear_scaled", "mallett_rgb_to_raw", "neutral_grain_residual",
    "post_scan", "scatter_mix", "unsharp_combine",
];

// Both packed and original indices are checked *after* coordinate
// arithmetic, before RGB offsets. Gathers first check the offsets array,
// then check the loaded pixel independently. For area reductions both
// rectangles fit their bindings (division before product), and the inner
// loop endpoints are clipped to input width/height.
const REGION: &[(&str, &str)] = modules![
    "film_density_gather", "halation_finish_log_pack", "scatter_mix_pack",
    "downsample_area", "front_maximum",
];

// Each reflected LUT index is in 0..size. size <= 65535 proves size^2+3
// fits u32. At least ceil(size^2/4) mono or size^2 color vec4s are bound.
// Mono lanes are masked with 3. The 256-lane maximum reduction uses only
// lane + step for lane < step <= 128. Field samples check pixel indices at
// the cropped stride before multiplying by three.
const FRONT: &[(&str, &str)] = modules![
    "front_max_fused", "hanatos2025_rgb_to_raw", "hanatos_headroom_fused",
];

// For both FIRs width*height fits the input/output RGB lengths. Clamp
// every edge before addressing. With width,height <= u32::MAX/3 and
// radius <= 0x1fffffff signed offsets fit i32. The paired 128-lane FIR
// bounds radius by 256, verifies its N+3 interior window and accounts
// for the two optional accumulation weights beyond the last tap.
const BLUR: &[(&str, &str)] = modules!["gaussian_blur_h", "gaussian_blur_v"];

// PCHIP: 3 <= n <= 33, n^3 <= bound nodes. Each trilinear corner is at
// most (n-1,n-1,n-1); endpoints in slopes step twice inward. The bake
// reads only bands, never placeholder node bindings. Scan's two knots
// start at min(i,n-2). Every spectral loop is bounded by its own bands.
// Curve k fits axis.len and curves.len/3, thus lo+hi cannot overflow,
// and interpolation starts no later than k-2 with a prior k<2 branch.
// Gamut has two or more L rows, bounded hue bins and a checked product
// <= cmax.len (<= device.max_storage_buffer_binding_size / 4, so signed
// row/column indices fit i32). Unrecognized compositions stay checked.
const COLOR: &[(&str, &str)] = modules![
    "density_curve_interp", "fused_print_scan", "gamut_compress", "scan_mono1d",
    "spectral_lut", "spectral_slopes",
];

pub(super) fn guarded(source: &str) -> bool {
    [POINT, REGION, FRONT, BLUR, COLOR].into_iter().flatten().any(|&(_, wgsl)| source == wgsl)
        || matches!(source, ORIGINAL_FIR_H | ORIGINAL_FIR_V | ORIGINAL_FIR_ACCUMULATE |
            DIR_DENSITY_MATMUL_WGSL | DIR_FINISH_WGSL | FILM_DENSITY_PACK_WGSL | PACK_DENSITY)
        || source == density_raw_source()
}

#[cfg(test)]
mod tests {
    use super::*;
    use wgpu::naga;

    #[test]
    fn reviewed_modules_check_every_storage_binding() {
        let mut count = 0;
        for (name, src) in [POINT, REGION, FRONT, BLUR, COLOR].into_iter().flatten().copied()
            .chain([("dir matmul", DIR_DENSITY_MATMUL_WGSL), ("dir finish", DIR_FINISH_WGSL),
                ("film density", FILM_DENSITY_PACK_WGSL), ("word pack", PACK_DENSITY),
                ("log density", density_raw_source()), ("horizontal", ORIGINAL_FIR_H),
                ("vertical", ORIGINAL_FIR_V), ("vertical add", ORIGINAL_FIR_ACCUMULATE)])
        {
            assert!(guarded(src), "{name}");
            let module = naga::front::wgsl::parse_str(src)
                .unwrap_or_else(|e| panic!("{name}: {}", e.emit_to_string(src)));
            naga::valid::Validator::new(naga::valid::ValidationFlags::all(), naga::valid::Capabilities::all())
                .validate(&module).unwrap();
            for (_, var) in module.global_variables.iter() {
                if matches!(var.space, naga::AddressSpace::Storage { .. }) {
                    let binding = var.name.as_ref().unwrap();
                    assert!(src.contains(&format!("arrayLength(&{binding})")), "{name}: missing bound for {binding}");
                }
            }
            count += 1;
        }
        assert_eq!(count, 48);
        assert!(!guarded("@compute @workgroup_size(256) fn main() {}"));
        assert!(!guarded(include_str!("../../spektrafilm-shaders/wgsl/grain_layers.wgsl")));
    }

    #[test]
    fn physical_bounds_cannot_expand_the_logical_image_or_capture_tail() {
        use super::super::{GpuBuffer, WgpuBackend};
        use bytemuck::{bytes_of, cast_slice};
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let input = [1.0f32, 2., 3., 4., 5., 6., 7., 8., 9.];
        let original = [42.0f32; 9];
        let rw = || GpuBuffer::storage_rw(cast_slice(&original));
        let ro = |v: &[f32]| GpuBuffer::storage_ro(cast_slice(v));
        let params = |n: u32| GpuBuffer::uniform(bytes_of(&[n, 1.0f32.to_bits(), 1, 0, 0, 0, 0, 0]));
        // Overdispatch two full groups. Only the one declared pixel may
        // change, even though the backing storage has three RGB triplets.
        let result = gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
            &[params(1), ro(&input), rw()], 512, 2);
        assert_eq!(&result[..3], &input[..3]);
        assert_eq!(&result[3..], &original[3..]);
        // An impossible logical count and a short source must stop work
        // before the missing B component, not clamp to the previous word.
        let result = gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
            &[params(u32::MAX), ro(&input[..5]), rw()], 512, 2);
        assert_eq!(&result[..3], &input[..3]);
        assert_eq!(&result[3..], &original[3..]);

        let result = gpu.dispatch_compute(PACK_DENSITY, &[
            GpuBuffer::uniform(bytes_of(&[1u32, 3, 1, 1])), ro(&input), rw(),
        ], 512, 2);
        assert_eq!(&result[..3], &input[3..6]);
        assert_eq!(&result[3..], &original[3..]);
        let result = gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/film_density_gather.wgsl"),
            &[params(3), ro(&input), GpuBuffer::storage_ro(bytes_of(&[1u32, u32::MAX])), rw()],
            512, 3);
        assert_eq!(&result[..3], &input[3..6]);
        assert_eq!(&result[3..], &original[3..]);
        let mut halo = [0u32; 8];
        halo[0] = 3;
        halo[2] = u32::MAX;
        let result = gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/halation_accumulate.wgsl"),
            &[GpuBuffer::uniform(bytes_of(&halo)), ro(&input), rw()], 512, 2);
        assert_eq!(result, original);
    }
}
