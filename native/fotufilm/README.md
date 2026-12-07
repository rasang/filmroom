# Fotufilm backend

The Android still editor builds the Fotufilm v1.16 color and monochrome WGSL
kernels. That version matches the 18,281-float calibration ABI in the pinned
SpektraLab-Android v1.7.4t data. The C++ host prepares the parameters, and Filmroom's
resident wgpu device runs the frame kernels. Only the small curve lookup tables
are generated on the host using the same Halide expressions as the frame graph.
Filmroom decodes the image and owns the linear sRGB export spool. See
[NOTICE.txt](NOTICE.txt) for the source revisions and licenses.

Build on an x86-64 Linux host with Android NDK r27c, CMake 3.28 or newer, Ninja,
LLVM/Clang/LLD 21 and their development packages.

```sh
export ANDROID_NDK_HOME=/path/to/android/ndk/27.2.12479018
bash native/build-native.sh arm64-v8a
bash native/fotufilm/build-android.sh
cp native/artifacts/jniLibs/arm64-v8a/libfilm_engine.so app/src/main/jniLibs/arm64-v8a/
./gradlew :app:assembleRelease -PfilmroomAbi=arm64-v8a
```

The build writes the library under `app/src/main/jniLibs/arm64-v8a` and the assets
under `app/build/generated/fotufilmAssets`. The build script verifies all source
and calibration archives against pinned SHA-256 checksums. `LLVM_ROOT` can point
to another installation of LLVM 21. `HALIDE_ROOT` can point to an installed copy
of the pinned Halide compiler with the Fotufilm and Filmroom WGSL patches applied.

On an authorized ARM64 Android device, import a photo and tap the engine button
to the left of recipes. Change exposure, switch back and forth, then export.
Logcat's `FilmroomFotufilm` tag records successful wgpu previews and exports.
A render or device initialization failure returns an explicit error to the editor.
