/*
 * Converts the vendored RNNoise "little" model from C arrays into the binary weights blob
 * the app loads from assets/rnnoise/little.rnn at runtime (rnnoise_model_from_buffer).
 * Run it with dump_model.sh next to this file; it needs only the system C compiler.
 *
 * The blob is the file format rnnoise/src/parse_lpcnet_weights.c parses: for every entry
 * of rnnoise_arrays, one WeightHead (64 bytes: magic "RNNV", version, type, byte size,
 * padded block size, NUL-terminated name) followed by the array data, zero-padded up to
 * block_size. Values are little-endian, like the C arrays.
 *
 * The array source is #included, not compiled: rnnoise/src/rnnoise_data_little.c stays the
 * upstream file and is not edited. Build with -DDISABLE_DEBUG_FLOAT, like the native
 * library, so the debug-only float copies of the int8 weights stay out of the blob, and
 * with -DDUMP_BINARY_WEIGHTS, upstream's guard that leaves out init_rnnoise() (the arrays
 * are all this program needs; see dump_model.sh).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "rnnoise/src/rnnoise_data_little.c"

#define MAGIC "RNNV"

/* Data bytes are padded up to the next multiple of WEIGHT_BLOCK_SIZE (64). */
static int padded(int size) { return (size + WEIGHT_BLOCK_SIZE - 1) & ~(WEIGHT_BLOCK_SIZE - 1); }

int main(int argc, char **argv) {
    const char *path = argc > 1 ? argv[1] : "little.rnn";
    FILE *f = fopen(path, "wb");
    if (f == NULL) {
        perror(path);
        return 1;
    }
    long total = 0, data = 0;
    int count = 0;
    for (const WeightArray *a = rnnoise_arrays; a->name != NULL; a++) {
        WeightHead h;
        int block = padded(a->size);
        memset(&h, 0, sizeof(h));
        memcpy(h.head, MAGIC, 4);
        h.version = WEIGHT_BLOB_VERSION;
        h.type = a->type;
        h.size = a->size;
        h.block_size = block;
        snprintf(h.name, sizeof(h.name), "%s", a->name);
        if (fwrite(&h, sizeof(h), 1, f) != 1 || fwrite(a->data, 1, (size_t)a->size, f) != (size_t)a->size) {
            perror(path);
            fclose(f);
            return 1;
        }
        for (int i = a->size; i < block; i++) fputc(0, f);
        total += (long)sizeof(h) + block;
        data += a->size;
        count++;
        fprintf(stderr, "%-32s type %d, %6d bytes -> block %6d\n", a->name, a->type, a->size, block);
    }
    if (fclose(f) != 0) {
        perror(path);
        return 1;
    }
    fprintf(stderr, "wrote %s: %d arrays, %ld bytes of weights, %ld bytes with headers\n",
            path, count, data, total);
    return 0;
}
