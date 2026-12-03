/* Mico: RNNoise on 16-bit little-endian PCM chunks, allocation-free after create. */
#ifndef MICO_DENOISE_H
#define MICO_DENOISE_H

#include <stdint.h>

/* Samples per RNNoise frame: 10 ms at 48 kHz. */
#define MICO_FRAME 480

typedef struct MicoDenoise MicoDenoise;

/* A fresh denoiser with the built-in model, or NULL when out of memory. */
MicoDenoise *mico_denoise_create(void);

void mico_denoise_destroy(MicoDenoise *d);

/*
 * Denoises `frames` consecutive 480-sample frames of mono s16 little-endian PCM
 * in place. Uses only the buffers allocated by mico_denoise_create.
 */
void mico_denoise_process(MicoDenoise *d, uint8_t *pcm, int frames);

#endif
