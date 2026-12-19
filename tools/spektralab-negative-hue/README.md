# SpektraLab Negative Hue scalar parity port

An **isolated candidate**, not wired into the Android renderer or proof of end-to-end image parity. The Rust module consumes original post-DIR, post-grain negative CMY together with optical print XYZ **under the scanner viewing illuminant**, before color reference, glare, chromatic adaptation/output matrix, and gamut. It does not load or generate session constants, change profiles, enable the effect, implement a GPU path, or infer the Android compositor's photo mask.

## Provenance

GPL-3.0-or-later. The implementation translates the shader `engine/src/shaders/vulkan/spk_negative_hue.comp` and follows the C++ double oracle `engine/tests/gpu_vulkan_negative_hue.cpp`, from [SpektraLab 8c8a8802ad4a09e55e679a3f1262ceec449f8ba2](https://github.com/JamesQiu2005/SpektraLab/tree/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2). `LICENSE`, `NOTICE.md`, and the original spektrafilm data notice accompany this code; the temporary real-table binaries remain under their respective original data terms and are not required for a production Rust module.

The scalar uses f64 with the same f32 table and packed uniform arithmetic as the pinned C++ oracle, including f32 subtraction of stored neighbors before f64 interpolation and f32 weight-floor denominator. Optical bypass returns the original XYZ directly and reports whether it did so. The caller can use that flag to preserve its original storage bits when its output is f32. Non-bypass math measures agreement with actual f32 Vulkan; it is not advertised as Vulkan bit-identical.

## Reproduce the independent source verification

1. Build the pinned upstream portable Vulkan shared library (and resources, including the SPIR-V compiled from the original shader) and install a working Vulkan ICD, hardware or lavapipe.
2. The two pinned extracts under `fixtures/` were captured at the actual upstream Vulkan dispatch,
   and the instrumented output was byte-identical to the pristine renderer. They retain the
   original applicable data terms. Their SHA-256 digests are in `FIXTURE_SHA256SUMS`.
3. Run:
   ```sh
   SPK_SOURCE=<pinned clone> SPK_BUILD=<build root> \
     SPK_VULKAN_HEADERS=<Vulkan-Headers/include> \
     ./verify.sh <existing temporary output directory>
   ```
   Optional `RUSTC` selects a rustc binary; `VK_DRIVER_FILES` and `LD_LIBRARY_PATH` can select a local ICD. No crates are needed.

`oracle.cpp` directly includes the untouched upstream C++ oracle, and dispatches the same fixtures to the upstream Vulkan shader with identical table buffers and inputs. `verify.rs` loads both separately reported outputs and checks 1e-12 max relative-or-absolute for C++ and records channels exceeding the upstream 2e-5 Vulkan nominal bound, with a separate 1e-4 stress ceiling. It checks bypass classification and bit-exact optical XYZ, including signed zero, not just visual closeness. Scenarios: 70,001 synthetic samples; double photo gate with nonzero band origin; zero exposure; two real profile-table pairs on deterministic stress inputs. The stress inputs are pre-gamut numerical fixtures, **not full-film export or a guarantee across default and edited Filmroom stocks**.

Before production, derive the exact constants per effective film/paper/params; preserve original grained CMY across all finish paths; verify a compositor-owned photo gate or leave this unsupported for pre-imaging; route active fallback explicitly; and repeat with full CPU preview, CPU streamed/diffusion, tiled GPU, and decoded-image A/B.


## Observed result

Rust 1.88.0, C++ compiled with contraction disabled, llvmpipe LLVM 19.1.7. 92,179 test pixels; 26,159 bypasses retain optical XYZ to the bit. Max relative-or-absolute Rust vs independent f64 C++ `8.5012e-15`.

| Fixture | Pixels | Bypass | Rust vs Vulkan |
|---|---:|---:|---:|
| Synthetic | 70,001 | 10,001 | 2.2633e-5 |
| Double photo gate, row origin 11 | 2,048 | 1,472 | 3.2769e-6 |
| Zero effective exposure | 128 | 128 | 0 |
| Kodak Portra 400NC, actual tables | 10,001 | 6,735 | 2.6559e-6 |
| Fujifilm Eterna 250D, actual tables | 10,001 | 7,823 | 1.8035e-6 |

One synthetic channel (case 32056 Z) exceeds nominal 2e-5 in upstream C++ vs upstream Vulkan itself: 1.2347143194908876 (C++) vs 1.2346863746643066 (Vulkan). Rust matches the double oracle. No real-table channel exceeds the nominal bound. This is reported explicitly; it is **not** a claim of strict 2e-5 in all conditions.
