/* Mico: RNNoise on 16-bit little-endian PCM chunks, allocation-free after create. */
#include "mico_denoise.h"

#include <math.h>
#include <stdlib.h>

#include "rnnoise.h"

struct MicoDenoise {
    DenoiseState *st;
    /* RNNoise works on floats in the int16 range. */
    float in[MICO_FRAME];
    float out[MICO_FRAME];
};

MicoDenoise *mico_denoise_create(void) {
    MicoDenoise *d = calloc(1, sizeof(*d));
    if (d == NULL) return NULL;
    d->st = rnnoise_create(NULL); /* NULL: the model compiled into the library */
    if (d->st == NULL) {
        free(d);
        return NULL;
    }
    return d;
}

void mico_denoise_destroy(MicoDenoise *d) {
    if (d == NULL) return;
    rnnoise_destroy(d->st);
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
