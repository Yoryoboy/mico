# RNNoise (vendored)

Noise suppression for Mico's "Supresión de ruido" switch. RNNoise is by Jean-Marc Valin
and the Xiph.Org Foundation (see `AUTHORS`), under the BSD-3-Clause license in `COPYING`.

## Source

- Repository: https://github.com/xiph/rnnoise
- Tag: `v0.2` (annotated tag object `c9137adac37fe21ede831f8a0aa31c17560c01e7`)
- Commit: `904a876dce1f9ab8860c0a5000ed151f9f6eef58`

Only the files the library needs are copied: `include/rnnoise.h`, the C sources and
headers under `src/` (no training code, scripts or x86 SIMD sources; `src/x86/` holds only
the two headers that `vec.h` and `vec_avx.h` include), `COPYING` and `AUTHORS`.

The weight arrays that upstream generates into `src/rnnoise_data_little.c` are **not**
vendored: they ship as the binary asset `android/app/src/main/assets/rnnoise/little.rnn`
(see [Model](#model)), and that 14.9 MB source file was deleted from `src/`.

### Patches

`patches/0001-Fix-compilation-errors.patch` is upstream commit
`372f7b4b76cde4ca1ec4605353dd17898a99de38` ("Fix compilation errors", the commit right
after v0.2), applied unchanged. Without it v0.2 does not build for ARM: `vec_neon.h`
includes a non-existent `os_support.h`. It touches `src/common.h`, `src/vec.h`,
`src/vec_avx.h`, `src/vec_neon.h` and `src/x86/x86cpu.h`.

`patches/0002-Initialize-the-file-field-of-a-buffer-model.patch` is Mico's own one-line
fix (no upstream commit): `rnnoise_model_from_buffer()` leaves `RNNModel.file`
uninitialized, so `rnnoise_model_free()` calls `fclose()` on a garbage pointer and freeing
an in-memory model crashes. Mico loads its model that way, so the field is initialized.

## Model

v0.2 keeps its weights outside Git; `download_model.sh` fetches them by the version in
`model_version` (`0b50c45`). The tarball was downloaded directly:

- URL: https://media.xiph.org/rnnoise/models/rnnoise_data-0b50c45.tar.gz
- SHA-256: `4ac81c5c0884ec4bd5907026aaae16209b7b76cd9d7f71af582094a2f98f4b43` (22270507 bytes)

The v0.2 repository carries no checksum for it (upstream added one only later, on
`main`), so the hash above is the one observed at download time, not a verified one.

Mico uses the **little** model. It has the same layers as the default one with sparser GRU
weights (58976 vs 147456 per matrix).

### From C arrays to the binary asset

| | |
| --- | --- |
| Upstream source | `src/rnnoise_data_little.c` from that tarball (SHA-256 `cf38e20a2c78e3e6080f848f3c045ea2c646abdea985e2097228e8ec3c803bef`) |
| Converted by | `android/app/src/main/cpp/test/dump_model.sh` (host `cc`, no NDK) |
| Asset | `android/app/src/main/assets/rnnoise/little.rnn` |
| Size | 804864 bytes (43 arrays, 801548 bytes of weights, 64-byte header each) |
| SHA-256 | `363d6451f525333d0ba3c704830e63be8c3bd1a688e0b723216e37e0730dc2d9` |
| Loaded by | `rnnoise_model_from_buffer()` in `mico_denoise_create_with_model()` |

`dump_model.sh` compiles `test/rnnoise_dump_weights.c`, which `#include`s the upstream
data file unmodified and serializes its `rnnoise_arrays` list: for every array, a 64-byte
`WeightHead` (magic `RNNV`, version, type, byte size, block size padded to 64, name)
followed by the array data, zero-padded to the block size. That is exactly the layout
`src/parse_lpcnet_weights.c` reads, and it is what `rnnoise_model_from_buffer()` wraps. The
arrays are compiled with `DISABLE_DEBUG_FLOAT`, as the library is, so the debug-only float
copies of the int8 weights stay out of both. Values are little-endian, so the asset is
byte-identical on any little-endian build host (`sha256sum` after regenerating).

The `.rnn` is stored uncompressed in the APK (`androidResources { noCompress += "rnn" }`),
so `AssetManager.openFd` works and the file is read with a plain stream (a normal
`AssetManager.open` fallback exists for a compressed build). The app copies the bytes into
a 64-byte aligned native buffer when it builds a denoiser, because RNNoise keeps pointers
into the buffer until the model is freed; that copy is released on `close()`. The library
is built with `USE_WEIGHTS_FILE`, so no default model is compiled in: without the asset
there is no denoiser at all, `has_ns` is 0 and the switch shows "No disponible"
(`RnNoise.available` is false), and the audio stream keeps running.

`test/denoise_host_test.c` loads the same asset (`test/run.sh` passes its path) and checks
white-noise removal and the sung-vowel checks documented at the top of that file.

## Build and test

`../CMakeLists.txt` builds `libmico_rnnoise.so` (RNNoise plus Mico's JNI wrapper)
through Gradle's `externalNativeBuild`. `mico_rnnoise_model.c` holds `init_rnnoise()`, the
layer description that upstream's weights source defines outside its
`#ifndef USE_WEIGHTS_FILE` guards: the blob is bound to the same network the compiled-in
weights described. `../test/run.sh` builds and runs a host-side check with the system `cc`.
