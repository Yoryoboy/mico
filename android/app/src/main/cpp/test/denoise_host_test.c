/*
 * Host-side check of Mico's denoiser (mico_denoise.c + vendored RNNoise), built with the
 * system C compiler: see run.sh next to this file. The model is the APK's binary asset
 * (assets/rnnoise/little.rnn, path in argv[1]) loaded the same way the app loads it.
 * Signals are deterministic.
 *
 * 1. One second of white noise at -20 dBFS RMS: the output RMS must drop >= 10 dB.
 * 2. A voice-like tone plus the same noise must not be silenced. RNNoise keeps speech
 *    and removes steady sounds, so a bare 1 kHz sine comes out silent (printed for
 *    reference, not asserted). The tone is therefore a sung /a/: a pulse train at
 *    ~130 Hz (with vibrato) shaped by formants at 700/1220/2600 Hz, so most of its energy
 *    sits around 1 kHz, in 3 syllables per second. Over the steady part of the syllables
 *    (after the last half second of warm-up) the output, aligned for RNNoise's delay, must
 *    stay within 10 dB of the clean voice and correlate with it (>= 0.8); between
 *    syllables the noise must still drop >= 10 dB.
 * Exit code 0 on success, 1 on failure.
 */
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#include "mico_denoise.h"

#define RATE 48000
#define N RATE /* 1 s */
#define FRAMES (N / MICO_FRAME)
#define MAX_LAG 2000
#define LEN (N + MAX_LAG) /* room for RNNoise's delay */

static uint8_t pcm[LEN * 2];
static double input[LEN], voice[LEN], envelope[LEN];

static uint64_t rng;

/* Standard normal sample (xorshift64* + Box-Muller). */
static double gauss(void) {
    rng ^= rng >> 12; rng ^= rng << 25; rng ^= rng >> 27;
    double u1 = ((rng * 0x2545f4914f6cdd1dull) >> 11) * (1.0 / 9007199254740992.0);
    rng ^= rng >> 12; rng ^= rng << 25; rng ^= rng >> 27;
    double u2 = ((rng * 0x2545f4914f6cdd1dull) >> 11) * (1.0 / 9007199254740992.0);
    if (u1 < 1e-300) u1 = 1e-300;
    return sqrt(-2.0 * log(u1)) * cos(2.0 * M_PI * u2);
}

static double formants(double f) {
    static const double F[3] = {700, 1220, 2600}, B[3] = {130, 70, 160}, A[3] = {1, 0.5, 0.25};
    double a = 0;
    for (int k = 0; k < 3; k++) {
        double d = (f - F[k]) / B[k];
        a += A[k] / (1 + d * d);
    }
    return a;
}

/* kind 0: noise only; 1: noise + sung vowel at -20 dBFS RMS; 2: noise + 1 kHz sine at -12 dBFS. */
static void fill(int kind) {
    const double noise_rms = 32768.0 * pow(10.0, -20.0 / 20.0);
    double phase = 0, energy = 0;
    rng = 0x9e3779b97f4a7c15ull;
    for (int t = 0; t < LEN; t++) {
        double v = 0, e = 0;
        if (kind == 1) {
            double f0 = 130 + 15 * sin(2 * M_PI * 5 * t / RATE) + 10 * sin(2 * M_PI * 0.7 * t / RATE);
            phase += 2 * M_PI * f0 / RATE;
            e = sin(M_PI * fmod(t * 3.0 / RATE, 1.0));
            e = e > 0.3 ? (e - 0.3) / 0.7 : 0;
            for (int h = 1; h * f0 < 8000; h++) v += formants(h * f0) * sin(h * phase);
            v *= e;
        } else if (kind == 2) {
            v = sin(2 * M_PI * 1000.0 * t / RATE);
        }
        voice[t] = v;
        envelope[t] = e;
        if (t < N) energy += v * v;
    }
    double scale = kind == 1 ? 32768.0 * pow(10.0, -20.0 / 20.0) / sqrt(energy / N)
                 : kind == 2 ? 32768.0 * pow(10.0, -12.0 / 20.0) * sqrt(2.0) : 0;
    for (int t = 0; t < LEN; t++) {
        voice[t] *= scale;
        double v = voice[t] + noise_rms * gauss();
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        int16_t s = (int16_t)lrint(v);
        input[t] = s;
        pcm[2 * t] = (uint8_t)(s & 0xff);
        pcm[2 * t + 1] = (uint8_t)((s >> 8) & 0xff);
    }
}

static double out_at(int t) { return (int16_t)(pcm[2 * t] | (pcm[2 * t + 1] << 8)); }

static double db(double energy, int n) { return 10.0 * log10(energy / n / (32768.0 * 32768.0) + 1e-30); }

/* The model asset, read once in main; every denoiser of the run is built from it. */
static uint8_t *model_blob;
static size_t model_len;

static void run(void) {
    MicoDenoise *d = mico_denoise_create_with_model(model_blob, model_len);
    if (d == NULL) { fprintf(stderr, "create failed\n"); exit(1); }
    /* Same shapes as the app: 10 ms (PCM) chunks, then 20 ms (Opus) chunks. */
    int f = 0, total = LEN / MICO_FRAME;
    for (; f < total / 2; f++) mico_denoise_process(d, pcm + (size_t)f * MICO_FRAME * 2, 1);
    for (; f + 1 < total; f += 2) mico_denoise_process(d, pcm + (size_t)f * MICO_FRAME * 2, 2);
    mico_denoise_destroy(d);
}

/* Reads a weights blob; NULL when it cannot be read. */
static uint8_t *read_model(const char *path, long *len) {
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    if (fseek(f, 0, SEEK_END) != 0 || (*len = ftell(f)) <= 0 || fseek(f, 0, SEEK_SET) != 0) {
        fclose(f);
        return NULL;
    }
    uint8_t *buf = malloc((size_t)*len);
    if (buf == NULL || fread(buf, 1, (size_t)*len, f) != (size_t)*len) {
        free(buf);
        fclose(f);
        return NULL;
    }
    fclose(f);
    return buf;
}

/* The output lag (samples) that best matches the clean voice. */
static int delay(void) {
    int best = 0;
    double best_c = -1e300;
    for (int lag = 0; lag < MAX_LAG; lag++) {
        double c = 0;
        for (int t = N / 2; t < N; t++) c += voice[t] * out_at(t + lag);
        if (c > best_c) { best_c = c; best = lag; }
    }
    return best;
}

int main(int argc, char **argv) {
    int ok = 1;

    const char *path = argc > 1 ? argv[1] : "../assets/rnnoise/little.rnn";
    long len = 0;
    model_blob = read_model(path, &len);
    if (model_blob == NULL) {
        fprintf(stderr, "cannot read the model: %s\n", path);
        return 1;
    }
    model_len = (size_t)len;
    MicoDenoise *probe = mico_denoise_create_with_model(model_blob, model_len);
    if (probe == NULL) {
        fprintf(stderr, "cannot load the model: %s\n", path);
        free(model_blob);
        return 1;
    }
    mico_denoise_destroy(probe);
    printf("model: %s, %ld bytes\n", path, len);

    fill(0);
    double in_e = 0, out_e = 0;
    for (int t = 0; t < N; t++) in_e += input[t] * input[t];
    run();
    for (int t = 0; t < N; t++) out_e += out_at(t) * out_at(t);
    double drop = db(in_e, N) - db(out_e, N);
    printf("white noise: in %.1f dBFS, out %.1f dBFS, drop %.1f dB (need >= 10)\n", db(in_e, N), db(out_e, N), drop);
    if (!(drop >= 10.0)) ok = 0;

    fill(1);
    run();
    int lag = delay();
    double ve = 0, oe = 0, vo = 0, ge = 0, gi = 0;
    int nv = 0, ng = 0;
    for (int t = N / 2; t < N; t++) {
        double o = out_at(t + lag);
        if (envelope[t] > 0.7) { ve += voice[t] * voice[t]; oe += o * o; vo += voice[t] * o; nv++; }
        else if (envelope[t] == 0) { gi += input[t] * input[t]; ge += o * o; ng++; }
    }
    double loss = db(ve, nv) - db(oe, nv), corr = vo / sqrt(ve * oe + 1e-30), gap_drop = db(gi, ng) - db(ge, ng);
    printf("voice + noise (delay %d samples): voice %.1f dBFS, out %.1f dBFS (loss %.1f dB, need <= 10), "
           "correlation %.2f (need >= 0.8); between syllables in %.1f, out %.1f dBFS (drop %.1f dB, need >= 10)\n",
           lag, db(ve, nv), db(oe, nv), loss, corr, db(gi, ng), db(ge, ng), gap_drop);
    if (!(loss <= 10.0 && corr >= 0.8 && gap_drop >= 10.0)) ok = 0;

    fill(2);
    in_e = out_e = 0;
    for (int t = N / 2; t < N; t++) in_e += input[t] * input[t];
    run();
    for (int t = N / 2; t < N; t++) out_e += out_at(t) * out_at(t);
    printf("bare 1 kHz sine + noise (reference, not asserted): in %.1f dBFS, out %.1f dBFS\n",
           db(in_e, N / 2), db(out_e, N / 2));

    printf(ok ? "PASS\n" : "FAIL\n");
    free(model_blob);
    return ok ? 0 : 1;
}
