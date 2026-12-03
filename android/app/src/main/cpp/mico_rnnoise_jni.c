/* JNI for dev.mico.RnNoise: one native denoiser per handle. */
#include <jni.h>
#include <stdint.h>

#include "mico_denoise.h"

/*
 * Builds a denoiser from `model`, the weights blob read from assets/rnnoise/little.rnn. The
 * bytes are copied into native memory owned by the handle (see mico_denoise_create_with_model)
 * and freed by nativeDestroy, so the Java array may be released right away.
 */
JNIEXPORT jlong JNICALL
Java_dev_mico_RnNoise_nativeCreateWithModel(JNIEnv *env, jclass cls, jbyteArray model) {
    (void)cls;
    if (model == NULL) return 0;
    jsize len = (*env)->GetArrayLength(env, model);
    if (len <= 0) return 0;
    jbyte *p = (*env)->GetByteArrayElements(env, model, NULL);
    if (p == NULL) return 0;
    MicoDenoise *d = mico_denoise_create_with_model((const uint8_t *)p, (size_t)len);
    /* JNI_ABORT: the model is read-only, so the array needs no copy back. */
    (*env)->ReleaseByteArrayElements(env, model, p, JNI_ABORT);
    return (jlong)(intptr_t)d;
}

JNIEXPORT void JNICALL
Java_dev_mico_RnNoise_nativeDestroy(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    mico_denoise_destroy((MicoDenoise *)(intptr_t)handle);
}

/*
 * Denoises `frames` 480-sample s16 LE frames at the start of `pcm`, in place. The caller
 * checks the bounds; the array is pinned (no copy, no allocation) for the duration.
 */
JNIEXPORT void JNICALL
Java_dev_mico_RnNoise_nativeProcess(JNIEnv *env, jclass cls, jlong handle, jbyteArray pcm, jint frames) {
    (void)cls;
    if (handle == 0 || frames <= 0) return;
    if ((*env)->GetArrayLength(env, pcm) < (jsize)frames * MICO_FRAME * 2) return;
    uint8_t *p = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (p == NULL) return;
    mico_denoise_process((MicoDenoise *)(intptr_t)handle, p, frames);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, p, 0);
}
