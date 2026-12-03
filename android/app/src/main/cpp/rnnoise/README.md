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

### Patch

`patches/0001-Fix-compilation-errors.patch` is upstream commit
`372f7b4b76cde4ca1ec4605353dd17898a99de38` ("Fix compilation errors", the commit right
after v0.2), applied unchanged. Without it v0.2 does not build for ARM: `vec_neon.h`
includes a non-existent `os_support.h`. It touches `src/common.h`, `src/vec.h`,
`src/vec_avx.h`, `src/vec_neon.h` and `src/x86/x86cpu.h`.

## Model

v0.2 keeps its weights outside Git; `download_model.sh` fetches them by the version in
`model_version` (`0b50c45`). The tarball was downloaded directly:

- URL: https://media.xiph.org/rnnoise/models/rnnoise_data-0b50c45.tar.gz
- SHA-256: `4ac81c5c0884ec4bd5907026aaae16209b7b76cd9d7f71af582094a2f98f4b43` (22270507 bytes)

The v0.2 repository carries no checksum for it (upstream added one only later, on
`main`), so the hash above is the one observed at download time, not a verified one.

From the tarball, Mico uses the **little** model:

| File | SHA-256 |
| --- | --- |
| `src/rnnoise_data_little.c` | `cf38e20a2c78e3e6080f848f3c045ea2c646abdea985e2097228e8ec3c803bef` |
| `src/rnnoise_data.h` (identical to `rnnoise_data_little.h`) | `09ff880bddd0fc74a2ae0e5ec6c8d65714031b08d0c3f672493acd9e189c5855` |

The little model has the same layers as the default one with sparser GRU weights
(58976 vs 147456 per matrix): about 0.84 MB of native library per ABI instead of
about 1.46 MB. Built with `DISABLE_DEBUG_FLOAT`, so the float copies of the int8
weights (debug only) are not compiled in.

## Build and test

`../CMakeLists.txt` builds `libmico_rnnoise.so` (RNNoise plus Mico's JNI wrapper)
through Gradle's `externalNativeBuild`. `../test/run.sh` builds and runs a host-side check
with the system `cc`.
