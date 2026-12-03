#!/bin/sh
# Builds and runs the host denoiser check with the system C compiler (cc), in a temp dir.
# Usage: android/app/src/main/cpp/test/run.sh
set -eu
here=$(cd "$(dirname "$0")" && pwd)
cpp=$(dirname "$here")
rn="$cpp/rnnoise"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
${CC:-cc} -O2 -std=gnu99 -DDISABLE_DEBUG_FLOAT -w \
    -I"$cpp" -I"$rn/include" -I"$rn/src" \
    "$here/denoise_host_test.c" "$cpp/mico_denoise.c" \
    "$rn/src/denoise.c" "$rn/src/rnn.c" "$rn/src/pitch.c" "$rn/src/kiss_fft.c" \
    "$rn/src/celt_lpc.c" "$rn/src/nnet.c" "$rn/src/nnet_default.c" \
    "$rn/src/parse_lpcnet_weights.c" "$rn/src/rnnoise_tables.c" \
    "$rn/src/rnnoise_data_little.c" \
    -lm -o "$tmp/denoise_host_test"
"$tmp/denoise_host_test"
