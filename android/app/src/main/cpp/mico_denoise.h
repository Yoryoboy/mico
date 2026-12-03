/* Mico: RNNoise on 16-bit little-endian PCM chunks, allocation-free after create. */
#ifndef MICO_DENOISE_H
#define MICO_DENOISE_H

#include <stddef.h>
#include <stdint.h>

/* Samples per RNNoise frame: 10 ms at 48 kHz. */
#define MICO_FRAME 480

typedef struct MicoDenoise MicoDenoise;

/*
 * A fresh denoiser running `len` bytes of an RNNoise weights blob (assets/rnnoise/little.rnn,
 * see rnnoise/README.md), or NULL when the blob does not parse or memory runs out.
 *
 * The bytes are copied into native memory owned by the denoiser, because RNNoise keeps
 * pointers into the buffer until the model is freed. Alignment is 64 bytes: every weight
 * array sits at a multiple of WEIGHT_BLOCK_SIZE inside the blob.
 */
MicoDenoise *mico_denoise_create_with_model(const uint8_t *model, size_t len);

void mico_denoise_destroy(MicoDenoise *d);

/*
 * Denoises `frames` consecutive 480-sample frames of mono s16 little-endian PCM
 * in place. Uses only the buffers allocated by mico_denoise_create_with_model.
 */
void mico_denoise_process(MicoDenoise *d, uint8_t *pcm, int frames);

#endif
