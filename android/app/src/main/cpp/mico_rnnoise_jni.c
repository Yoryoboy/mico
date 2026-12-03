/* JNI for dev.mico.RnNoise: one native denoiser per handle. */
#include <jni.h>
#include <stdint.h>

#include "mico_denoise.h"

JNIEXPORT jlong JNICALL
Java_dev_mico_RnNoise_nativeCreate(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)(intptr_t)mico_denoise_create();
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
