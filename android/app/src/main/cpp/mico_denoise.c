/* Mico: RNNoise on 16-bit little-endian PCM chunks, allocation-free after create. */
#include "mico_denoise.h"

#include <limits.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "rnnoise.h"

struct MicoDenoise {
    DenoiseState *st;
    /* The model and the copy of the blob it points into; both live until destroy. */
    RNNModel *model;
    void *blob;
    /* RNNoise works on floats in the int16 range. */
    float in[MICO_FRAME];
    float out[MICO_FRAME];
};

/* Every weight array starts at a multiple of WEIGHT_BLOCK_SIZE (64) inside the blob. */
#define MODEL_ALIGNMENT 64

MicoDenoise *mico_denoise_create_with_model(const uint8_t *model_bytes, size_t len) {
    if (model_bytes == NULL || len == 0 || len > (size_t)INT_MAX) return NULL;
    /* RNNoise keeps pointers into this buffer for the denoiser's lifetime. */
    void *blob = NULL;
    if (posix_memalign(&blob, MODEL_ALIGNMENT, len) != 0) return NULL;
    memcpy(blob, model_bytes, len);
    RNNModel *model = rnnoise_model_from_buffer(blob, (int)len);
    if (model == NULL) {
        free(blob);
        return NULL;
    }
    MicoDenoise *d = calloc(1, sizeof(*d));
    if (d == NULL) {
        rnnoise_model_free(model);
        free(blob);
        return NULL;
    }
    d->st = rnnoise_create(model); /* NULL when the blob's arrays do not match */
    if (d->st == NULL) {
        rnnoise_model_free(model);
        free(blob);
        free(d);
        return NULL;
    }
    d->model = model;
    d->blob = blob;
    return d;
}

void mico_denoise_destroy(MicoDenoise *d) {
    if (d == NULL) return;
    rnnoise_destroy(d->st);
    rnnoise_model_free(d->model); /* frees the model, not the blob it points into */
    free(d->blob);
    free(d);
}

void mico_denoise_process(MicoDenoise *d, uint8_t *pcm, int frames) {
    for (int f = 0; f < frames; f++) {
        uint8_t *p = pcm + (size_t)f * MICO_FRAME * 2;
        for (int i = 0; i < MICO_FRAME; i++) {
            d->in[i] = (float)(int16_t)(p[2 * i] | (p[2 * i + 1] << 8));
        }
        rnnoise_process_frame(d->st, d->out, d->in);
        for (int i = 0; i < MICO_FRAME; i++) {
            long v = lrintf(d->out[i]);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            p[2 * i] = (uint8_t)(v & 0xff);
            p[2 * i + 1] = (uint8_t)((v >> 8) & 0xff);
        }
    }
}
