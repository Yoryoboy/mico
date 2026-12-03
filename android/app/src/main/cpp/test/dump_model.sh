#!/bin/sh
# Regenerates the app's RNNoise model asset from the vendored C arrays. Run once, then
# commit the .rnn: the C array source is deleted from the vendored tree afterwards.
# Usage: android/app/src/main/cpp/test/dump_model.sh [output.rnn]
set -eu
here=$(cd "$(dirname "$0")" && pwd)
cpp=$(dirname "$here")
out=${1:-$cpp/../assets/rnnoise/little.rnn}
mkdir -p "$(dirname "$out")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
${CC:-cc} -O1 -w -std=gnu99 -DDISABLE_DEBUG_FLOAT -DDUMP_BINARY_WEIGHTS -I"$cpp" \
    "$here/rnnoise_dump_weights.c" -o "$tmp/dump_weights"
"$tmp/dump_weights" "$out"
wc -c "$out"
sha256sum "$out"
