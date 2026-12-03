package dev.mico

import android.util.Log

/** Denoises 16-bit little-endian mono PCM in place, one or more whole frames at a time. */
interface Denoiser : AutoCloseable {
    /** Denoises the first [frames] frames ([RnNoise.FRAME_SAMPLES] samples each) of [pcm]. */
    fun process(pcm: ByteArray, frames: Int)
}

/**
 * RNNoise (xiph.org, BSD-3-Clause), built into the app as `libmico_rnnoise.so`: one
 * denoiser state per instance, created by [create] and freed by [close]. Not thread-safe;
 * [process] neither allocates nor copies (the array is pinned for the native call).
 */
class RnNoise private constructor(private var handle: Long) : Denoiser {

    companion object {
        /** 10 ms at 48 kHz: RNNoise's fixed frame. */
        const val FRAME_SAMPLES = 480
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val TAG = "Mico"

        /** Whether the native library loaded; without it noise suppression is unavailable. */
        val available: Boolean by lazy {
            try {
                System.loadLibrary("mico_rnnoise")
                true
            } catch (e: Throwable) { // UnsatisfiedLinkError, SecurityException
                Log.w(TAG, "RNNoise unavailable", e)
                false
            }
        }

        /** A new denoiser, or null when the library or the native state is unavailable. */
        fun create(): RnNoise? {
            if (!available) return null
            val h = nativeCreate()
            return if (h == 0L) null else RnNoise(h)
        }

        /**
         * Whole RNNoise frames in a chunk of [len] bytes, or 0 when the chunk is not an exact
         * multiple of [FRAME_BYTES] (such a chunk is sent without denoising).
         */
        fun frames(len: Int): Int = if (len > 0 && len % FRAME_BYTES == 0) len / FRAME_BYTES else 0

        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeProcess(handle: Long, pcm: ByteArray, frames: Int)
    }

    override fun process(pcm: ByteArray, frames: Int) {
        if (handle == 0L || frames <= 0 || frames * FRAME_BYTES > pcm.size) return
        nativeProcess(handle, pcm, frames)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }
}

/**
 * Noise suppression of one stream: holds a [Denoiser] only while ns is on, so the state
 * is created when ns turns on, freed when it turns off ([update]) or the stream ends
 * ([close]). Used by the capture thread only.
 */
class NoiseSuppression(private val create: () -> Denoiser?) : AutoCloseable {

    companion object {
        /** Denoise only when the user turned ns on (an effect never set stays off) and it is available. */
        fun wanted(s: MicSettings, explicit: Set<String>, available: Effects.Availability): Boolean =
            available.ns && s.ns && "ns" in explicit
    }

    private var denoiser: Denoiser? = null

    /** Whether a denoiser state is currently held. */
    val active: Boolean get() = denoiser != null

    /** Follows the switch: creates the state on [on] (retrying if creation failed), frees it on off. */
    fun update(on: Boolean) {
        if (on) {
            if (denoiser == null) denoiser = create()
        } else {
            denoiser?.close()
            denoiser = null
        }
    }

    /**
     * Denoises a captured chunk of [len] bytes in place. Returns false (chunk untouched)
     * when off or when [len] is not a whole number of frames.
     */
    fun process(buf: ByteArray, len: Int): Boolean {
        val d = denoiser ?: return false
        val frames = RnNoise.frames(len)
        if (frames == 0) return false
        d.process(buf, frames)
        return true
    }

    override fun close() = update(false)
}
